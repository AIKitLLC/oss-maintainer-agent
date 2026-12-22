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
package net.aikit.ossmaintainer.learning

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Canonical constants, identifiers, and registered pair metadata shared across the
 * cross-framework learning engine, vital gate evaluator, and bidirectional xref validator.
 */
object LearningConstants {
    const val SCHEMA_VERSION = "1.0"
    const val UPSTREAM_OWNER = "tuannx"

    const val GUILD_JVM_CROSS = "OSS/Agent-Harness Guild (JVM+Cross)"
    const val GUILD_TS_PY_CROSS = "OSS/Agent-Harness Guild (TS+Py+Cross)"
    val VALID_GUILD_CHANNELS: Set<String> = sortedSetOf(GUILD_JVM_CROSS, GUILD_TS_PY_CROSS)

    const val GATE_BUILD_TEST = "GATE-BUILD-TEST"
    const val GATE_LINT_FORMAT = "GATE-LINT-FORMAT"
    const val GATE_ARCADE_L1_L2 = "GATE-ARCADE-L1-L2"
    const val GATE_ARCADE_ATTEST = "GATE-ARCADE-ATTEST"
    const val GATE_REDTEAM_DOCTRINE = "GATE-REDTEAM-DOCTRINE"
    const val GATE_DEFECT_PERSISTENCE_SYMMETRY = "GATE-DEFECT-PERSISTENCE-SYMMETRY"
    const val GATE_DEFECT_MULTIPASS_GUARD = "GATE-DEFECT-MULTIPASS-GUARD"
    const val GATE_DEFECT_EXCEPTION_CONTRACT = "GATE-DEFECT-EXCEPTION-CONTRACT"
    const val GATE_DEFECT_OBSERVABILITY_TRAJECTORY = "GATE-DEFECT-OBSERVABILITY-TRAJECTORY"
    const val GATE_RUL_CODEGRAPH = "GATE-RUL-CODEGRAPH"
    const val GATE_DOGFOOD_SELFHOST = "GATE-DOGFOOD-SELFHOST"
    const val GATE_SELF_REBUILD_RERUN = "GATE-SELF-REBUILD-RERUN"
    const val GATE_PUBLIC_API_COMPAT = "GATE-PUBLIC-API-COMPAT"
    const val GATE_SUPPLYCHAIN_HYGIENE = "GATE-SUPPLYCHAIN-HYGIENE"

    val ALL_CANONICAL_GATES: List<String> = listOf(
        GATE_BUILD_TEST,
        GATE_LINT_FORMAT,
        GATE_ARCADE_L1_L2,
        GATE_ARCADE_ATTEST,
        GATE_REDTEAM_DOCTRINE,
        GATE_DEFECT_PERSISTENCE_SYMMETRY,
        GATE_DEFECT_MULTIPASS_GUARD,
        GATE_DEFECT_EXCEPTION_CONTRACT,
        GATE_DEFECT_OBSERVABILITY_TRAJECTORY,
        GATE_RUL_CODEGRAPH,
        GATE_DOGFOOD_SELFHOST,
        GATE_SELF_REBUILD_RERUN,
    )

    val EXTENDED_BLOCKING_GATES: List<String> = listOf(
        GATE_PUBLIC_API_COMPAT,
        GATE_SUPPLYCHAIN_HYGIENE,
    )

    val LESSON_ID_REGEX = Regex("^LESSON-[A-Z0-9-]+$")
    val PROBLEM_ID_REGEX = Regex("^PROB-(JVM|TS|PY|ALL)-[A-Z0-9-]+$")
    val GATE_ID_REGEX = Regex("^GATE-[A-Z0-9-]+$")
    val CUSTOM_GATE_ID_REGEX = Regex("^GATE-CUSTOM-[A-Z0-9-]+$")
    val XREF_ID_REGEX = Regex("^XREF-[A-Z0-9-]+$")
    val ISSUE_REF_REGEX = Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+#[0-9]+$")
    val AUTO_MERGE_BRANCH_REGEX = Regex("^auto/(arcade|fix)-[A-Za-z0-9._/-]+$")

    val VALID_LANGUAGE_FAMILIES: Set<String> = sortedSetOf("JVM", "TS", "PY")
    val VALID_LANGUAGES: Set<String> = sortedSetOf("jvm-kotlin", "jvm-java", "typescript", "python")
    val VALID_SCOPES: Set<String> = sortedSetOf("project", "lang", "cross-framework")
    val VALID_ISSUE_STATES: Set<String> = sortedSetOf("open", "closed", "n/a")
    val VALID_XREF_STATUSES: Set<String> = sortedSetOf(
        "tracked",
        "repro-ready",
        "fork-pr-open",
        "fork-merged",
        "awaiting-tuannx-upstream-approval",
        "historical",
    )
    val ACTIVE_OPEN_XREF_STATUSES: Set<String> = sortedSetOf(
        "tracked",
        "repro-ready",
        "fork-pr-open",
        "awaiting-tuannx-upstream-approval",
    )
    val VALID_METRICS_MODES: Set<String> = sortedSetOf(
        "baseline",
        "sync-fork",
        "arcade-improve",
        "bug-fix-scaffold",
        "cross-compare",
        "dogfood-selfcheck",
        "self-rebuild-rerun",
    )
    val VALID_ATTEST_VERDICTS: Set<String> = sortedSetOf("pass", "warn", "block")

    /** Known closed upstream issues that must never be tracked as active open targets. */
    val KNOWN_CLOSED_ISSUES: Set<String> = sortedSetOf(
        "spring-projects/spring-ai#7510",
    )

    val REGISTERED_PAIRS: List<PairMetadata> = listOf(
        PairMetadata(
            project = "adk-java",
            language = "jvm-java",
            languageFamily = "JVM",
            upstreamRepo = "google/adk-java",
            forkRepo = "AIKitLLC/adk-java",
            guildChannel = GUILD_JVM_CROSS,
        ),
        PairMetadata(
            project = "agent-spec",
            language = "python",
            languageFamily = "PY",
            upstreamRepo = "oracle/agent-spec",
            forkRepo = "AIKitLLC/agent-spec",
            guildChannel = GUILD_TS_PY_CROSS,
        ),
        PairMetadata(
            project = "cloudflare-agents",
            language = "typescript",
            languageFamily = "TS",
            upstreamRepo = "cloudflare/agents",
            forkRepo = "AIKitLLC/agents",
            guildChannel = GUILD_TS_PY_CROSS,
        ),
        PairMetadata(
            project = "embabel-agent",
            language = "jvm-kotlin",
            languageFamily = "JVM",
            upstreamRepo = "embabel/embabel-agent",
            forkRepo = "AIKitLLC/embabel-agent",
            guildChannel = GUILD_JVM_CROSS,
        ),
        PairMetadata(
            project = "openbot",
            language = "typescript",
            languageFamily = "TS",
            upstreamRepo = "openbot-hub/openbot",
            forkRepo = "AIKitLLC/openbot",
            guildChannel = GUILD_TS_PY_CROSS,
        ),
        PairMetadata(
            project = "spring-ai",
            language = "jvm-java",
            languageFamily = "JVM",
            upstreamRepo = "spring-projects/spring-ai",
            forkRepo = "AIKitLLC/spring-ai",
            guildChannel = GUILD_JVM_CROSS,
        ),
        PairMetadata(
            project = "wayflow",
            language = "python",
            languageFamily = "PY",
            upstreamRepo = "oracle/wayflow",
            forkRepo = "AIKitLLC/wayflow",
            guildChannel = GUILD_TS_PY_CROSS,
        ),
    )

    val PAIRS_BY_ID: Map<String, PairMetadata> = REGISTERED_PAIRS
        .associateBy { it.project }
        .toSortedMap()

    val ALL_PROJECT_IDS: List<String> = PAIRS_BY_ID.keys.toList()

    val JVM_PROJECTS: Set<String> = PAIRS_BY_ID.values
        .filter { it.languageFamily == "JVM" }
        .map { it.project }
        .toSortedSet()

    val TS_PY_PROJECTS: Set<String> = PAIRS_BY_ID.values
        .filter { it.languageFamily == "TS" || it.languageFamily == "PY" }
        .map { it.project }
        .toSortedSet()

    fun round6(value: Double): Double {
        if (!value.isFinite()) return 0.0
        val rounded = BigDecimal.valueOf(value)
            .setScale(6, RoundingMode.HALF_UP)
            .stripTrailingZeros()
            .toDouble()
        return if (rounded == 0.0) 0.0 else rounded
    }
}

data class PairMetadata(
    val project: String,
    val language: String,
    val languageFamily: String,
    val upstreamRepo: String,
    val forkRepo: String,
    val guildChannel: String,
)

data class SyncLagMetric(
    val mSyncLagCommits: Int,
    val mSyncLagHours: Double,
    val upstreamHeadSha: String,
    val forkHeadSha: String,
)

data class SimpleVitalGate(
    val before: String = "",
    val after: String = "",
    val delta: String = "",
    val passed: Boolean,
)

data class ArcadeL1L2Metrics(
    val l1SpecViolations: Int = 0,
    val l2Cycles: Int = 0,
    val highSmells: Int = 0,
    val balancedArchitectureScore: Double = 0.0,
)

data class ArcadeL1L2Gate(
    val before: ArcadeL1L2Metrics?,
    val after: ArcadeL1L2Metrics,
    val passed: Boolean,
)

data class ArcadeAttestMetrics(
    val verdict: String,
    val score: Double = 0.0,
    val decisionRecordPath: String = "",
)

data class ArcadeAttestGate(
    val before: ArcadeAttestMetrics?,
    val after: ArcadeAttestMetrics,
    val passed: Boolean,
)

data class RedteamDoctrineMetrics(
    val unresolvedSymbols: Int = 0,
    val secretsFound: Int = 0,
    val unmappedClaims: Int = 0,
    val newSmells: Int = 0,
)

data class RedteamDoctrineGate(
    val before: RedteamDoctrineMetrics?,
    val after: RedteamDoctrineMetrics,
    val passed: Boolean,
)

data class DefectInvariants(
    val persistenceRestoreSymmetry: SimpleVitalGate,
    val multiPassNPlus1Guard: SimpleVitalGate,
    val exceptionContractConsistency: SimpleVitalGate,
    val observabilityTrajectoryCapture: SimpleVitalGate,
)

data class SelfRebuildRerunGate(
    val generationBefore: Int? = null,
    val generationAfter: Int = 0,
    val rebuilt: Boolean = false,
    val rerunPassed: Boolean = false,
    val passed: Boolean,
    val notes: String = "",
)

data class ExtendedGatesSnapshot(
    val publicApiCompat: SimpleVitalGate? = null,
    val supplychainHygiene: SimpleVitalGate? = null,
)

data class CustomGateResult(
    val id: String,
    val name: String = "",
    val blocking: Boolean = true,
    val before: String = "",
    val after: String = "",
    val delta: String = "",
    val passed: Boolean,
    val notes: String = "",
)

data class RuntimeManifestSummary(
    val schemaVersion: String,
    val project: String,
    val runtimeName: String,
    val generation: Int,
    val installedForkSha: String?,
    val installedSourceHash: String?,
    val upstreamHeadSha: String?,
    val lastBuiltAt: String?,
    val status: String,
    val lastKnownGoodSha: String?,
    val lastKnownGoodGeneration: Int,
)

data class CodegraphReceiptSummary(
    val schemaVersion: String,
    val project: String,
    val language: String,
    val mcpBinaryVersion: String,
    val ingestedNodes: Int,
    val ingestedEdges: Int,
    val codegraphCalls: Int,
    val blastRadiusCalls: Int,
    val lookupCalls: Int,
    val maxAffectedNodes: Int,
    val hubFanoutDelta: Int,
    val passed: Boolean,
    val timestamp: String,
    val ingestMode: String? = null,
)

data class VitalGatesSnapshot(
    val buildTest: SimpleVitalGate,
    val lintFormat: SimpleVitalGate,
    val arcadeL1L2: ArcadeL1L2Gate,
    val arcadeAttest: ArcadeAttestGate,
    val redteamDoctrine: RedteamDoctrineGate,
    val defectInvariants: DefectInvariants,
    val rulCodegraph: SimpleVitalGate,
    val dogfoodSelfhost: SimpleVitalGate,
    val selfRebuildRerun: SelfRebuildRerunGate,
)

data class MetricsRecord(
    val schemaVersion: String,
    val runId: String,
    val timestamp: String,
    val project: String,
    val language: String,
    val mode: String,
    val branch: String,
    val upstreamRepo: String,
    val forkRepo: String,
    val syncLag: SyncLagMetric,
    val vitalGates: VitalGatesSnapshot,
    val extendedGates: ExtendedGatesSnapshot? = null,
    val customGates: List<CustomGateResult> = emptyList(),
    val allVitalGatesPassed: Boolean,
    val forkAutoMergeEligible: Boolean,
    val codegraphCalls: Int? = null,
)

data class LessonEvidence(
    val upstreamIssues: List<String> = emptyList(),
    val forkPrs: List<String> = emptyList(),
    val arcadePrs: List<String> = emptyList(),
)

data class LessonEntry(
    val lessonId: String,
    val problemId: String,
    val gateIds: List<String>,
    val scope: String,
    val title: String,
    val invariant: String,
    val detectionSignal: String,
    val fixPattern: String,
    val applicableProjects: List<String>,
    val evidence: LessonEvidence = LessonEvidence(),
)

data class LessonsFile(
    val schemaVersion: String,
    val project: String,
    val languageFamily: String,
    val guildChannels: List<String>,
    val lessons: List<LessonEntry>,
)

data class XrefEntry(
    val xrefId: String,
    val upstreamIssue: String?,
    val issueState: String,
    val forkPrs: List<String> = emptyList(),
    val arcadePrs: List<String> = emptyList(),
    val problemIds: List<String> = emptyList(),
    val gateIds: List<String> = emptyList(),
    val lessonIds: List<String> = emptyList(),
    val status: String,
)

data class XrefIndexFile(
    val schemaVersion: String,
    val project: String,
    val upstreamRepo: String,
    val forkRepo: String,
    val entries: List<XrefEntry>,
)

enum class ValidationSeverity { ERROR, WARNING }

data class ValidationIssue(
    val severity: ValidationSeverity,
    val code: String,
    val project: String,
    val sourceId: String,
    val message: String,
)

data class ValidationReport(
    val issues: List<ValidationIssue>,
) {
    val errors: List<ValidationIssue>
        get() = issues.filter { it.severity == ValidationSeverity.ERROR }
    val warnings: List<ValidationIssue>
        get() = issues.filter { it.severity == ValidationSeverity.WARNING }
    val isValid: Boolean
        get() = errors.isEmpty()
}

data class SyncLagDelta(
    val currentCommits: Int,
    val currentHours: Double,
    val commitsDeltaFromPrevious: Int?,
    val hoursDeltaFromPrevious: Double?,
    val upstreamHeadSha: String,
    val forkHeadSha: String,
)

data class GateEvaluation(
    val gateId: String,
    val category: String,
    val beforeSummary: String,
    val afterSummary: String,
    val deltaSummary: String,
    val passed: Boolean,
    val failureReasons: List<String> = emptyList(),
)

data class ArcadeMetricsDelta(
    val l1SpecViolationsDelta: Int,
    val l2CyclesDelta: Int,
    val highSmellsDelta: Int,
    val balancedArchitectureScoreDelta: Double,
)

data class ProjectVitalGateSummary(
    val project: String,
    val runCount: Int,
    val latestRunId: String?,
    val latestTimestamp: String?,
    val latestMode: String?,
    val latestBranch: String?,
    val syncLag: SyncLagDelta?,
    val arcadeDelta: ArcadeMetricsDelta?,
    val gates: List<GateEvaluation>,
    val extendedGates: List<GateEvaluation> = emptyList(),
    val customGates: List<GateEvaluation> = emptyList(),
    val passedGateCount: Int,
    val totalGateCount: Int,
    val vitalGatesPassRate: Double,
    val vitalGateCategoriesPassed: Int,
    val allVitalGatesPassed: Boolean,
    val blockingExtendedAndCustomPassed: Boolean = true,
    val forkAutoMergeEligible: Boolean,
    val requiresOwnerApproval: Boolean,
    val approvalOwner: String,
    val mergePolicyReasons: List<String>,
    val policyDiscrepancies: List<String> = emptyList(),
    val runtimeManifest: RuntimeManifestSummary? = null,
    val codegraphReceipt: CodegraphReceiptSummary? = null,
)

data class DogfoodCoverageSummary(
    val project: String,
    val runtimeName: String?,
    val generation: Int?,
    val runtimeStatus: String,
    val installedForkSha: String?,
    val codegraphReceiptPresent: Boolean,
    val codegraphPassed: Boolean?,
    val mcpBinaryVersion: String?,
    val ingestedNodes: Int?,
    val ingestedEdges: Int?,
    val codegraphCalls: Int?,
    val maxAffectedNodes: Int?,
    val hubFanoutDelta: Int?,
)

data class SharedLessonRecord(
    val lessonId: String,
    val problemId: String,
    val scope: String,
    val title: String,
    val invariant: String,
    val detectionSignal: String,
    val fixPattern: String,
    val gateIds: List<String>,
    val sourceProjects: List<String>,
    val applicableProjects: List<String>,
    val guildChannels: List<String>,
    val upstreamIssues: List<String>,
    val forkPrs: List<String>,
    val arcadePrs: List<String>,
    val linkedXrefIds: List<String>,
)

data class GuildChannelFeed(
    val channelName: String,
    val projects: List<String>,
    val lessonIds: List<String>,
    val problemIds: List<String>,
    val crossFrameworkLessonIds: List<String>,
)

data class CrossFrameworkReport(
    val schemaVersion: String = LearningConstants.SCHEMA_VERSION,
    val selectedProject: String,
    val projects: List<String>,
    val pairSummaries: Map<String, PairMetadata>,
    val sharedLessonIndex: List<SharedLessonRecord>,
    val problemCoverageMatrix: Map<String, Map<String, String>>,
    val gateHealthByProject: Map<String, ProjectVitalGateSummary>,
    val dogfoodCoverageByProject: Map<String, DogfoodCoverageSummary> = emptyMap(),
    val guildFeeds: Map<String, GuildChannelFeed>,
    val validation: ValidationReport,
)
