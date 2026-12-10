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

import net.aikit.ossmaintainer.domain.ArcadeBenchmarkDelta
import net.aikit.ossmaintainer.domain.ArcadeHealthSnapshot
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.guard.Redactor
import tools.jackson.databind.json.JsonMapper
import java.time.Instant

/**
 * Persisted longitudinal ARCADE state stored in `triage-state/benchmarks/latest.json`
 * so warm triage runs can compute baseline deltas with 0 extra GitHub reads.
 */
data class StoredArcadeBenchmarkState(
    val latest: ArcadeHealthSnapshot,
    val baselineCommitSha: String,
    val baselineBalancedArchitectureScore: Double,
    val baselinePrincipleAlignmentScore: Double,
    val baselineTotalSmells: Int,
    val baselineCyclicDependencies: Int,
    val snapshotCount: Int,
) {
    fun toDelta(): ArcadeBenchmarkDelta = ArcadeBenchmarkDelta(
        baselineCommitSha = baselineCommitSha,
        snapshotCount = snapshotCount,
        balancedScoreDelta = latest.balancedArchitectureScore - baselineBalancedArchitectureScore,
        principleAlignmentDelta = latest.principleAlignmentScore - baselinePrincipleAlignmentScore,
        totalSmellsDelta = latest.totalSmells - baselineTotalSmells,
        cyclicDependenciesDelta = latest.cyclicDependencies - baselineCyclicDependencies,
    )
}

/**
 * Deterministic parser & serializer for ARCADE architecture analysis artifacts (`M-ARCADE-BENCH`).
 * Every figure comes strictly from CI workflow artifacts and commit SHAs — never an LLM judge.
 */
object ArcadeBenchmarkTracker {
    val PREFERRED_ARTIFACT_NAMES = listOf("arcade-agent-baseline", "arcade-agent-self-analysis")
    val PREFERRED_JSON_ENTRIES = listOf("arcade_analysis_baseline.json", "arcade_analysis_results.json")
    val SPEC_ARTIFACT_NAMES = listOf("arcade-spec-conformance")
    val SPEC_JSON_ENTRIES = listOf("arcade-spec-report.json")

    private val mapper: JsonMapper = JsonMapper.builder().build()

    fun parseArcadeAnalysisJson(
        rawJson: String,
        repo: RepoRef,
        workflowRunId: Long,
        workflowRunUrl: String,
    ): ArcadeHealthSnapshot? {
        if (rawJson.isBlank()) return null
        val root = try {
            mapper.readTree(rawJson)
        } catch (_: Exception) {
            return null
        }
        val commitSha = root.path("commit_sha").asString("").trim()
        if (commitSha.isBlank()) return null

        val analyzedAt = try {
            Instant.parse(root.path("timestamp").asString(""))
        } catch (_: Exception) {
            Instant.EPOCH
        }
        val metrics = root.path("metrics")
        val derived = root.path("derived_metrics")
        val smellsNode = root.path("smells")

        val smellCounts = linkedMapOf<String, Int>()
        var totalSmells = 0
        var cyclicCount = 0
        if (smellsNode.isArray) {
            for (smell in smellsNode) {
                totalSmells++
                val type = smell.path("type").asString("")
                    .ifBlank { smell.path("smell_type").asString("") }
                    .ifBlank { smell.path("kind").asString("Unknown") }
                val safeType = Redactor.excerpt(type, 60)
                smellCounts[safeType] = (smellCounts[safeType] ?: 0) + 1
                if (safeType.contains("cycl", ignoreCase = true)) {
                    cyclicCount++
                }
            }
        }

        return ArcadeHealthSnapshot(
            repo = repo,
            commitSha = Redactor.excerpt(commitSha, 40),
            workflowRunId = workflowRunId,
            workflowRunUrl = workflowRunUrl,
            analyzedAt = analyzedAt,
            components = root.path("num_components").asInt(0).coerceAtLeast(0),
            entities = root.path("num_entities").asInt(0).coerceAtLeast(0),
            edges = root.path("num_edges").asInt(0).coerceAtLeast(0),
            balancedArchitectureScore = derived.path("BalancedArchitectureScore").asDouble(0.0),
            principleAlignmentScore = derived.path("PrincipleAlignmentScore").asDouble(0.0),
            dependencyHealth = derived.path("DependencyHealth").asDouble(0.0),
            rci = metrics.path("RCI").asDouble(0.0),
            turboMq = metrics.path("TurboMQ").asDouble(0.0),
            twoWayPairRatio = metrics.path("TwoWayPairRatio").asDouble(0.0),
            totalSmells = totalSmells,
            cyclicDependencies = cyclicCount,
            smellCountsByType = smellCounts,
        )
    }

    /** Enriches a Level-1 [ArcadeHealthSnapshot] with Level-2 Per-Module FQN counts from `arcade-spec-report.json`. */
    fun enrichWithSpecReport(snapshot: ArcadeHealthSnapshot, specReportJson: String?): ArcadeHealthSnapshot {
        if (specReportJson.isNullOrBlank()) return snapshot
        val root = try {
            mapper.readTree(specReportJson)
        } catch (_: Exception) {
            return snapshot
        }
        val interNode = root.path("inter_module")
        val l1High = if (interNode.has("high_smells") && !interNode.path("high_smells").isNull) {
            interNode.path("high_smells").asInt(0).coerceAtLeast(0)
        } else {
            null
        }
        val l2Total = if (root.has("per_module_smells_total") && !root.path("per_module_smells_total").isNull) {
            root.path("per_module_smells_total").asInt(0).coerceAtLeast(0)
        } else {
            null
        }
        val l2High = if (root.has("per_module_high_smells") && !root.path("per_module_high_smells").isNull) {
            root.path("per_module_high_smells").asInt(0).coerceAtLeast(0)
        } else {
            null
        }
        val perModule = root.path("per_module")
        var l2Cycles: Int? = null
        var l2Clean: Int? = null
        if (perModule.isArray) {
            var cycles = 0
            var clean = 0
            for (mod in perModule) {
                val modSmells = mod.path("smells")
                if (!modSmells.isArray || modSmells.size() == 0) {
                    clean++
                } else {
                    for (sm in modSmells) {
                        val t = sm.path("type").asString("")
                            .ifBlank { sm.path("smell_type").asString("") }
                            .ifBlank { sm.path("kind").asString("") }
                        if (t.contains("cycl", ignoreCase = true)) {
                            cycles++
                        }
                    }
                }
            }
            l2Cycles = cycles
            l2Clean = clean
        }
        return snapshot.copy(
            level1HighSmells = l1High ?: snapshot.level1HighSmells,
            level2TotalSmells = l2Total ?: snapshot.level2TotalSmells,
            level2HighSmells = l2High ?: snapshot.level2HighSmells,
            level2CyclicDependencies = l2Cycles ?: snapshot.level2CyclicDependencies,
            level2CleanModules = l2Clean ?: snapshot.level2CleanModules,
        )
    }

    /** Parses a standalone [ArcadeHealthSnapshot] JSON (e.g. `benchmarks/upstream-baseline.json`). */
    fun parseSnapshot(rawJson: String?): ArcadeHealthSnapshot? {
        if (rawJson.isNullOrBlank()) return null
        return try {
            parseSnapshotNode(mapper.readTree(rawJson))
        } catch (_: Exception) {
            null
        }
    }

    fun serializeSnapshot(snapshot: ArcadeHealthSnapshot): String =
        mapper.writerWithDefaultPrettyPrinter().writeValueAsString(snapshotToMap(snapshot))

    fun updateState(
        previous: StoredArcadeBenchmarkState?,
        latest: ArcadeHealthSnapshot,
    ): StoredArcadeBenchmarkState {
        if (previous == null) {
            return StoredArcadeBenchmarkState(
                latest = latest,
                baselineCommitSha = latest.commitSha,
                baselineBalancedArchitectureScore = latest.balancedArchitectureScore,
                baselinePrincipleAlignmentScore = latest.principleAlignmentScore,
                baselineTotalSmells = latest.totalSmells,
                baselineCyclicDependencies = latest.cyclicDependencies,
                snapshotCount = 1,
            )
        }
        val incremented = if (previous.latest.workflowRunId == latest.workflowRunId) {
            previous.snapshotCount
        } else {
            previous.snapshotCount + 1
        }
        return previous.copy(
            latest = latest,
            snapshotCount = incremented,
        )
    }

    fun serializeStoredState(state: StoredArcadeBenchmarkState): String {
        val payload = linkedMapOf<String, Any?>(
            "baselineCommitSha" to state.baselineCommitSha,
            "baselineBalancedArchitectureScore" to state.baselineBalancedArchitectureScore,
            "baselinePrincipleAlignmentScore" to state.baselinePrincipleAlignmentScore,
            "baselineTotalSmells" to state.baselineTotalSmells,
            "baselineCyclicDependencies" to state.baselineCyclicDependencies,
            "snapshotCount" to state.snapshotCount,
            "latest" to snapshotToMap(state.latest),
        )
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload)
    }

    fun parseStoredState(rawJson: String?): StoredArcadeBenchmarkState? {
        if (rawJson.isNullOrBlank()) return null
        return try {
            val root = mapper.readTree(rawJson)
            val latestNode = root.path("latest")
            val latest = parseSnapshotNode(latestNode) ?: return null
            StoredArcadeBenchmarkState(
                latest = latest,
                baselineCommitSha = root.path("baselineCommitSha").asString(latest.commitSha),
                baselineBalancedArchitectureScore = root.path("baselineBalancedArchitectureScore").asDouble(latest.balancedArchitectureScore),
                baselinePrincipleAlignmentScore = root.path("baselinePrincipleAlignmentScore").asDouble(latest.principleAlignmentScore),
                baselineTotalSmells = root.path("baselineTotalSmells").asInt(latest.totalSmells),
                baselineCyclicDependencies = root.path("baselineCyclicDependencies").asInt(latest.cyclicDependencies),
                snapshotCount = root.path("snapshotCount").asInt(1).coerceAtLeast(1),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun parseSnapshotNode(node: tools.jackson.databind.JsonNode): ArcadeHealthSnapshot? {
        if (!node.isObject) return null
        val repo = RepoRef.parse(node.path("repo").asString(""))
        val commitSha = node.path("commitSha").asString("")
        if (commitSha.isBlank()) return null
        val smellMap = linkedMapOf<String, Int>()
        val smellNode = node.path("smellCountsByType")
        if (smellNode.isObject) {
            for ((k, v) in smellNode.properties()) {
                smellMap[Redactor.excerpt(k, 60)] = v.asInt(0)
            }
        }
        return ArcadeHealthSnapshot(
            repo = repo,
            commitSha = commitSha,
            workflowRunId = node.path("workflowRunId").asLong(0L),
            workflowRunUrl = node.path("workflowRunUrl").asString(""),
            analyzedAt = Instant.parse(node.path("analyzedAt").asString("")),
            components = node.path("components").asInt(0),
            entities = node.path("entities").asInt(0),
            edges = node.path("edges").asInt(0),
            balancedArchitectureScore = node.path("balancedArchitectureScore").asDouble(0.0),
            principleAlignmentScore = node.path("principleAlignmentScore").asDouble(0.0),
            dependencyHealth = node.path("dependencyHealth").asDouble(0.0),
            rci = node.path("rci").asDouble(0.0),
            turboMq = node.path("turboMq").asDouble(0.0),
            twoWayPairRatio = node.path("twoWayPairRatio").asDouble(0.0),
            totalSmells = node.path("totalSmells").asInt(0),
            cyclicDependencies = node.path("cyclicDependencies").asInt(0),
            smellCountsByType = smellMap,
            level1HighSmells = optionalInt(node.path("level1HighSmells")),
            level2TotalSmells = optionalInt(node.path("level2TotalSmells")),
            level2HighSmells = optionalInt(node.path("level2HighSmells")),
            level2CyclicDependencies = optionalInt(node.path("level2CyclicDependencies")),
            level2CleanModules = optionalInt(node.path("level2CleanModules")),
        )
    }

    private fun optionalInt(node: tools.jackson.databind.JsonNode): Int? =
        if (node.isMissingNode || node.isNull) null else node.asInt()

    fun toHistoryJsonLine(snapshot: ArcadeHealthSnapshot): String =
        mapper.writeValueAsString(snapshotToMap(snapshot))

    private fun snapshotToMap(s: ArcadeHealthSnapshot): Map<String, Any?> = linkedMapOf(
        "repo" to s.repo.fullName,
        "commitSha" to s.commitSha,
        "workflowRunId" to s.workflowRunId,
        "workflowRunUrl" to s.workflowRunUrl,
        "analyzedAt" to s.analyzedAt.toString(),
        "components" to s.components,
        "entities" to s.entities,
        "edges" to s.edges,
        "balancedArchitectureScore" to s.balancedArchitectureScore,
        "principleAlignmentScore" to s.principleAlignmentScore,
        "dependencyHealth" to s.dependencyHealth,
        "rci" to s.rci,
        "turboMq" to s.turboMq,
        "twoWayPairRatio" to s.twoWayPairRatio,
        "totalSmells" to s.totalSmells,
        "cyclicDependencies" to s.cyclicDependencies,
        "smellCountsByType" to s.smellCountsByType,
        "level1HighSmells" to s.level1HighSmells,
        "level2TotalSmells" to s.level2TotalSmells,
        "level2HighSmells" to s.level2HighSmells,
        "level2CyclicDependencies" to s.level2CyclicDependencies,
        "level2CleanModules" to s.level2CleanModules,
    )
}
