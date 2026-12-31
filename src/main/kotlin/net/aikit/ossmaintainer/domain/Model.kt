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
package net.aikit.ossmaintainer.domain

import java.time.Instant

/** Typed GOAP state. Immutable values on the Embabel blackboard; actions chain by type. */

data class RepoRef(val owner: String, val name: String) {
    init {
        require(SEGMENT_REGEX.matches(owner) && !owner.contains("..")) {
            "Invalid GitHub repository owner: $owner"
        }
        require(SEGMENT_REGEX.matches(name) && !name.contains("..")) {
            "Invalid GitHub repository name: $name"
        }
    }

    val fullName: String get() = "$owner/$name"
    override fun toString(): String = fullName

    companion object {
        private val SEGMENT_REGEX = Regex("^[A-Za-z0-9._-]+$")

        /** Read-only source of work. Nothing is ever written here without maintainer approval (P2 = HOLD). */
        val UPSTREAM = RepoRef("embabel", "embabel-agent")

        /** The only repo the agent may write to (branches / PRs in the fork, from CP3, behind WriteGuard). */
        val FORK = RepoRef("AIKitLLC", "embabel-agent")

        /** The agent's own control-plane repo (only target for opt-in status dashboard issue updates). */
        val AGENT_REPO = RepoRef("AIKitLLC", "oss-maintainer-agent")

        /** Parses a strict `owner/repo` slug for read-only multi-fork monitoring. */
        fun parse(raw: String): RepoRef {
            val trimmed = raw.trim()
            val parts = trimmed.split('/')
            require(parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                "Invalid repository slug '$raw' (expected owner/repo)"
            }
            return RepoRef(parts[0], parts[1])
        }
    }
}

/** Goal input for P0 OSM-SYNC-CHECK. */
data class SyncCheckRequest(val fork: RepoRef = RepoRef.FORK, val upstream: RepoRef = RepoRef.UPSTREAM)

/** Goal type `ForkSyncAssessed`: how far the fork is from upstream. */
data class SyncLag(val ahead: Int, val behind: Int, val checkedAt: Instant) {
    val inSync: Boolean get() = behind == 0
}

/** Recent GitHub Actions workflow run on the fork (`M-FORK-CI`). */
data class ForkCiRun(
    val id: Long,
    val workflowName: String,
    val status: String,
    val conclusion: String?,
    val createdAt: Instant,
    val url: String,
)

/** Summary of a pull request on the fork (`M-FIX-BRANCHES`). */
data class ForkPrSummary(
    val number: Int,
    val title: String,
    val state: String,
    val merged: Boolean,
    val headBranch: String,
    val updatedAt: Instant,
    val url: String,
    /** Merge time reported by GitHub; `null` when the PR is not merged. */
    val mergedAt: Instant? = null,
)

/** Combined read-only fork visibility snapshot (`M-SYNC-LAG`, `M-FORK-CI`, `M-FIX-BRANCHES`). */
data class ForkHealthSnapshot(
    val fork: RepoRef,
    val syncLag: SyncLag?,
    val recentCiRuns: List<ForkCiRun>,
    val pullRequests: List<ForkPrSummary>,
    val checkedAt: Instant,
)

/** Goal input for P1 OSM-TRIAGE-UPSTREAM. */
data class UpstreamTriageRequest(val upstream: RepoRef = RepoRef.UPSTREAM, val limit: Int = 25)

/**
 * An upstream issue or PR as read from GitHub.
 * [title] and [body] are UNTRUSTED input: they are only scanned for features, never followed as instructions,
 * never passed to tools, and never echoed into logs beyond a length-capped, redacted excerpt.
 */
data class UpstreamItem(
    val number: Int,
    val title: String,
    val body: String,
    val labels: Set<String>,
    val isPullRequest: Boolean,
    val updatedAt: Instant,
    val url: String,
    val commentCount: Int = 0,
)

/** Snapshot of open upstream items, produced by a read-only action. */
data class UpstreamBacklog(val repo: RepoRef, val items: List<UpstreamItem>, val limit: Int = 25)

enum class WorkKind { BUG, GOOD_FIRST_ISSUE, HELP_WANTED, DOCS_TEST_GAP, OTHER }

data class RankedItem(
    val item: UpstreamItem,
    val kind: WorkKind,
    val score: Double,
    val reasons: List<String>,
    /** Signals in the untrusted text that look like instructions to an agent; item is flagged for a human. */
    val injectionSuspected: Boolean,
)

/** Goal type `UpstreamTriaged`: ranked list (a local draft artifact; nothing is posted). */
data class TriageRanking(val repo: RepoRef, val items: List<RankedItem>, val dryRun: Boolean)

/**
 * Read-only, test-first fix plan draft for a top eligible upstream issue (`FixBranchProposed` stage 1).
 * Always targets [RepoRef.FORK]; never mutates upstream or creates branches by itself.
 */
data class FixPlan(
    val issueNumber: Int,
    val issueUrl: String,
    val issueTitleExcerpt: String,
    val targetRepo: RepoRef = RepoRef.FORK,
    val proposedBranch: String,
    val summary: String,
    val suspectedScope: String,
    val testFirstSteps: List<String>,
    val riskNotes: List<String>,
    val generatedBy: String,
    val dryRun: Boolean = true,
)

/** Rolling 30-day operational & GCP Always Free budget summary derived from `triage-state/history/runs.jsonl`. */
data class RollingOpsSummary(
    val windowDays: Int,
    val runCount: Int,
    val p50DurationMs: Long,
    val p95DurationMs: Long,
    val avgCacheHitRate: Double,
    val totalLlmCallsUsed: Int,
    val totalLlmCallsSaved: Int,
    val projectedRunsPerMonth: Int,
    val projectedMonthlyVcpuSeconds: Double,
    val projectedMonthlyGibSeconds: Double,
    val freeTierVcpuPercent: Double,
    val freeTierGibPercent: Double,
    val budgetWarning: Boolean,
)

/** Retrieved match from the local `rul-sqlite` (`rulite-mcp`) F9 FTS + Rul BM25 + F2 exact vector store. */
data class RuliteRetrievedHit(
    val id: String,
    val kind: String,
    val title: String,
    val score: Double,
    val bm25Score: Double,
    val vectorDistance: Double,
    val ftsMatched: Boolean,
)

/** Structural/semantic symbol hint from `rulite-codegraph`. */
data class RuliteCodeHint(
    val name: String,
    val kind: String,
    val path: String,
    val line: Int = 0,
    val fanIn: Int = 0,
    val fanOut: Int = 0,
)

/** Runtime telemetry for the optional `rul-sqlite` (`rulite-mcp`) sidecar engine. */
data class RuliteSidecarTelemetry(
    val enabled: Boolean,
    val binaryPath: String? = null,
    val indexedDocs: Int = 0,
    val codeGraphNodes: Int = 0,
    val codeGraphEdges: Int = 0,
    val queryCount: Int = 0,
    val totalQueryMs: Long = 0,
    val hybridDedupMatches: Int = 0,
    val sqlVerifiedRuns: Int? = null,
    val fallbackReason: String? = null,
)

/** Operational telemetry for a single triage run (`M-OPS-EFFICIENCY`). */
data class RunTelemetry(
    val completedAt: Instant,
    val durationMs: Long,
    val cacheHits: Int,
    val cacheMisses: Int,
    val cacheEntries: Int,
    val llmCallsUsed: Int,
    val maxLlmCallsPerDay: Int,
    val authMode: String,
    val stateBranch: String? = null,
    val fixPlanCacheHit: Boolean = false,
    val installationScope: String? = null,
    val rolling30d: RollingOpsSummary? = null,
    val runtimeEmbabelVersion: String? = null,
    val rulite: RuliteSidecarTelemetry? = null,
) {
    val cacheLookups: Int get() = cacheHits + cacheMisses
    val cacheHitRate: Double
        get() = if (cacheLookups == 0) 0.0 else cacheHits.toDouble() / cacheLookups
}

/** Compact historical run record rendered in the `#13` Recent Runs table. */
data class RecentRunEntry(
    val completedAt: Instant,
    val durationMs: Long,
    val cacheHits: Int,
    val cacheMisses: Int,
    val fixPlanCacheHit: Boolean,
    val llmCallsUsed: Int,
    val triagedCount: Int,
    val syncAhead: Int?,
    val syncBehind: Int?,
) {
    val cacheLookups: Int get() = cacheHits + cacheMisses
    val cacheHitRate: Double
        get() = if (cacheLookups == 0) 0.0 else cacheHits.toDouble() / cacheLookups
}

/** Deterministic ARCADE architectural health snapshot (`M-ARCADE-BENCH`, docs/DESIGN.md WHY §2). */
data class ArcadeHealthSnapshot(
    val repo: RepoRef,
    val commitSha: String,
    val workflowRunId: Long,
    val workflowRunUrl: String,
    val analyzedAt: Instant,
    val components: Int,
    val entities: Int,
    val edges: Int,
    val balancedArchitectureScore: Double,
    val principleAlignmentScore: Double,
    val dependencyHealth: Double,
    val rci: Double,
    val turboMq: Double,
    val twoWayPairRatio: Double,
    val totalSmells: Int,
    val cyclicDependencies: Int,
    val smellCountsByType: Map<String, Int> = emptyMap(),
    val level1HighSmells: Int? = null,
    val level2TotalSmells: Int? = null,
    val level2HighSmells: Int? = null,
    val level2CyclicDependencies: Int? = null,
    val level2CleanModules: Int? = null,
)

/** Longitudinal ARCADE delta vs earliest recorded baseline on `triage-state/benchmarks/`. */
data class ArcadeBenchmarkDelta(
    val baselineCommitSha: String,
    val snapshotCount: Int,
    val balancedScoreDelta: Double,
    val principleAlignmentDelta: Double,
    val totalSmellsDelta: Int,
    val cyclicDependenciesDelta: Int,
)
