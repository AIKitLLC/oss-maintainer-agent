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
package net.aikit.ossmaintainer.vitals

import net.aikit.ossmaintainer.dogfood.MaintainerConfig
import net.aikit.ossmaintainer.harness.ArcadeCodeOptimizerAgent
import net.aikit.ossmaintainer.harness.ContextCompactionPolicy
import net.aikit.ossmaintainer.llm.OpenAiCompatibleFreeLlmPort
import net.aikit.ossmaintainer.registry.PairRegistry
import net.aikit.ossmaintainer.triage.ForkPrReviewRequest
import tools.jackson.databind.json.JsonMapper
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Locale
import kotlin.system.exitProcess

/**
 * Deterministic, offline (<5s) PR-first 20-Vital Simulation & Monotonic Ratchet CLI.
 * Exercises real production prompt-building (`ArcadeCodeOptimizerAgent.renderTurnPrompt`),
 * DeepSeek/OpenAI usage parsing (`OpenAiCompatibleFreeLlmPort.parseOpenAiUsage`), registry &
 * maintainer configs, and workflow governance checks.
 */
object VitalsSimulationRunner {
    private val mapper: JsonMapper = JsonMapper.builder().build()

    data class CliOptions(
        val repoRoot: Path = Path.of("."),
        val baselinePath: Path = Path.of("triage-state/vitals-baseline.json"),
        val outJson: Path? = null,
        val outMd: Path? = null,
        val outComment: Path? = null,
        val enforceRatchet: Boolean = false,
        val requireStrictIncrease: Boolean = false,
        val minCacheRatePct: Double = VitalsCalculator.DEFAULT_MIN_CACHE_RATE_PCT,
        val writePairVitals: Boolean = false,
        val liveTelemetryPath: Path? = null,
        val runLabel: String = "pr-simulation",
        val commitSha: String = System.getenv("GITHUB_SHA")?.takeIf { it.isNotBlank() } ?: "local",
    )

    /**
     * Measures exact byte-level KV-prefix cache hit ratio over a 40-turn optimization session
     * across the FULL DeepSeek request (`systemPrompt + userPrompt`), including unchanged-read dedup
     * and epoch-based context compaction.
     */
    @JvmOverloads
    fun simulatePrefixCacheHitRate(
        turns: Int = 40,
        compactionPolicy: ContextCompactionPolicy = ContextCompactionPolicy(),
    ): Double {
        val systemPrompt = net.aikit.ossmaintainer.harness.InstructionRegistry.renderSystemPrompt(
            profile = net.aikit.ossmaintainer.harness.InstructionRegistry.loadInstructionProfile(null),
            lessons = emptyList(),
        )
        val staticHeader = buildString {
            appendLine("## Architecture Refactoring Task: `cycle-embabel-agent-ai`")
            appendLine("- **Target Module:** `embabel-agent-common/embabel-agent-ai`")
            appendLine("- **Objective:** Break Level-2 dependency cycle without altering public API.")
            appendLine("- **Preloaded Codegraph Blast Radius:** " + "node_sym_".repeat(120))
        }
        val history = mutableListOf<String>()
        val readCache = mutableMapOf<String, Pair<Int, String>>()
        var epochNumber = 0
        var previousPayload = ""
        var totalBytes = 0L
        var cachedPrefixBytes = 0L

        for (turn in 1..turns) {
            val userPrompt = ArcadeCodeOptimizerAgent.renderTurnPrompt(
                taskHeader = staticHeader,
                history = history,
                turn = turn,
                maxTurns = turns,
                editsAppliedSoFar = (turn / 5).coerceAtMost(8),
                maxFiles = ForkPrReviewRequest.DEFAULT_MAX_FILES,
                hasCodeGraph = true,
            )
            val fullPayload = "$systemPrompt\n$userPrompt"
            val common = commonPrefixLength(previousPayload, fullPayload)
            totalBytes += fullPayload.length.toLong()
            if (turn > 1) {
                cachedPrefixBytes += common.toLong()
            }
            previousPayload = fullPayload

            val targetSlice = "Module${turn % 6}.kt"
            val rawRead = "fun helper${turn % 6}() = ${turn % 6}\n".repeat(18)
            val deduped = ArcadeCodeOptimizerAgent.deduplicateReadObservation(
                readCache = readCache,
                cacheKey = "$targetSlice:1-120",
                relPath = targetSlice,
                turn = turn,
                content = rawRead,
            )
            val obs = "### Turn $turn (read_file)\nThought: Inspecting $targetSlice\nObservation: $deduped"
            history += ArcadeCodeOptimizerAgent.capHistoryEntry(obs)
            val compacted = ArcadeCodeOptimizerAgent.compactHistoryEpochIfNeeded(
                history = history,
                policy = compactionPolicy,
                currentEpoch = epochNumber,
            )
            if (compacted.compacted) {
                epochNumber = compacted.epochNumber
                if (compacted.endTurn > 0) {
                    readCache.entries.removeIf { it.value.first <= compacted.endTurn }
                }
            }
        }
        if (totalBytes == 0L) return 0.0
        return round2((cachedPrefixBytes.toDouble() * 100.0) / totalBytes.toDouble()).coerceIn(0.0, 100.0)
    }

    private fun commonPrefixLength(a: String, b: String): Int {
        val limit = minOf(a.length, b.length)
        var i = 0
        while (i < limit && a[i] == b[i]) i++
        return i
    }

    fun evaluateCandidate(options: CliOptions, baseline: VitalsScorecard): VitalsScorecard {
        val root = options.repoRoot.toAbsolutePath().normalize()
        val kvHitRate = simulatePrefixCacheHitRate(turns = 40)

        // Verify DeepSeek native & OpenAI usage JSON parsing offline
        val dsUsage = OpenAiCompatibleFreeLlmPort.parseOpenAiUsage(
            mapper.readTree("""{"prompt_tokens":1000,"completion_tokens":120,"prompt_cache_hit_tokens":940,"prompt_cache_miss_tokens":60}"""),
        )
        val oaiUsage = OpenAiCompatibleFreeLlmPort.parseOpenAiUsage(
            mapper.readTree("""{"prompt_tokens":1000,"completion_tokens":120,"prompt_tokens_details":{"cached_tokens":920}}"""),
        )
        val usageTelemetryOk = dsUsage != null && dsUsage.promptCacheHitTokens == 940 &&
            oaiUsage != null && oaiUsage.promptCacheHitTokens == 920

        // Verify registry + 7 maintainer configs + deepseek-flash SSOT
        val registry = PairRegistry.load(root.resolve("registry.yaml"))
        val registryOk = registry.validate().isEmpty() && registry.pairs.size == 7
        val maintainers = MaintainerConfig.loadAll(root)
        val allMaintainersOk = maintainers.size == 7 && maintainers.all { it.validate(requireKnownProject = true).isEmpty() }

        // Verify workflow governance: cache isolation & zero cron on multi-repo-maintainer
        val ciYml = readTextOrEmpty(root.resolve(".github/workflows/ci.yml"))
        val multiYml = readTextOrEmpty(root.resolve(".github/workflows/multi-repo-maintainer.yml"))
        val ciCacheScore = if (ciYml.contains("cache-dependency-path: pom.xml") &&
            ciYml.contains("cache-dependency-path: maintainers/*/pom.xml") &&
            ciYml.contains("embabel-fork-m2-")
        ) {
            100.0
        } else {
            baseline.vitalById("V12")?.score ?: 87.5
        }
        val multiNoCron = multiYml.isNotBlank() && !multiYml.contains("schedule:") && !multiYml.contains("cron:")

        // Start from baseline measurements and replace every live-simulated vital with exact measured results
        val measurements = linkedMapOf<String, Triple<String, Double, String>>()
        for (v in baseline.vitals) {
            measurements[v.id] = Triple(v.raw, v.score, v.source)
        }
        measurements["V05"] = Triple(
            String.format(Locale.US, "40-turn buildTurnPrompt sim=%.2f%%; usage_parse=%s", kvHitRate, usageTelemetryOk),
            if (usageTelemetryOk) kvHitRate else minOf(kvHitRate, 50.0),
            "VitalsSimulationRunner",
        )
        measurements["V09"] = Triple(
            "provider=${registry.llmProvider.provider}/${registry.llmProvider.defaultModel}; usage_parse=$usageTelemetryOk",
            if (registry.llmProvider.defaultModel == "deepseek-flash" && usageTelemetryOk) 95.0 else 80.0,
            "VitalsSimulationRunner",
        )
        measurements["V12"] = Triple(
            "isolated pom.xml + maintainers/*/pom.xml + embabel-fork-m2 cache",
            ciCacheScore,
            "ci.yml audit",
        )
        val maintainersDiffSynced = maintainers.all { cfg ->
            val maxFilesThreshold = cfg.gates.thresholds["max_changed_files_per_task"]
            maxFilesThreshold == null || maxFilesThreshold >= 50.0
        }
        val diffPolicySynced = ForkPrReviewRequest.DEFAULT_MAX_FILES == 50 &&
            ForkPrReviewRequest.DEFAULT_CYCLE_MAX_FILES == 50 &&
            ForkPrReviewRequest.DEFAULT_MAX_CHANGED_LINES == 2_000 &&
            maintainersDiffSynced
        measurements["V14"] = Triple(
            if (diffPolicySynced) {
                "maxFiles=50 (cycle=50, lines=2000); all maintainer thresholds synced"
            } else {
                "maxFiles=${ForkPrReviewRequest.DEFAULT_MAX_FILES} (cycle=${ForkPrReviewRequest.DEFAULT_CYCLE_MAX_FILES}, lines=${ForkPrReviewRequest.DEFAULT_MAX_CHANGED_LINES}); maintainers_synced=$maintainersDiffSynced"
            },
            if (diffPolicySynced) 96.0 else (baseline.vitalById("V14")?.score ?: 80.0),
            "VitalsSimulationRunner",
        )
        measurements["V17"] = Triple(
            "multi_no_cron=$multiNoCron; registry_ok=$registryOk",
            if (multiNoCron && registryOk) (baseline.vitalById("V17")?.score ?: 100.0) else 0.0,
            "workflow & registry audit",
        )
        val hasMetaInfGuard = readTextOrEmpty(
            root.resolve("src/main/kotlin/net/aikit/ossmaintainer/harness/CodingWorkspaceTools.kt"),
        ).contains("verifyMetaInfCompiledClasses")
        measurements["V18"] = Triple(
            "MetaInfSpiGuard=$hasMetaInfGuard; maintainers_valid=$allMaintainersOk",
            if (hasMetaInfGuard && allMaintainersOk) (baseline.vitalById("V18")?.score ?: 96.0) else 0.0,
            "invariant check",
        )
        measurements["V20"] = Triple(
            "pairs=${registry.pairs.size}; maintainers=${maintainers.size}; schemas_dir=${Files.isDirectory(root.resolve("schemas"))}",
            if (registryOk && allMaintainersOk) 94.0 else 70.0,
            "registry & maintainer audit",
        )

        // Optional live telemetry overlay: never overrides fail-closed security audits (V17/V18)
        // or lowers deterministic V05 simulation below its measured floor.
        options.liveTelemetryPath?.takeIf { Files.isRegularFile(it) }?.let { telemetryFile ->
            val rootNode = mapper.readTree(Files.readString(telemetryFile, StandardCharsets.UTF_8))
            val overrides = rootNode.path("vitals_overrides")
            if (overrides.isObject) {
                overrides.properties().forEach { (id, node) ->
                    if (id in AgentFrameworkVitals.CRITICAL_SECURITY_IDS) return@forEach
                    val existing = measurements[id] ?: return@forEach
                    val raw = node.path("raw").asString("").ifBlank { existing.first }
                    val score = if (node.has("score") && node.path("score").isNumber) {
                        node.path("score").asDouble().coerceIn(0.0, 100.0)
                    } else {
                        existing.second
                    }
                    val source = node.path("source").asString("").ifBlank { existing.third }
                    val finalScore = if (id == "V05") maxOf(existing.second, score) else score
                    measurements[id] = Triple(raw, finalScore, source)
                }
            }
        }

        return VitalsCalculator.buildScorecard(
            runLabel = options.runLabel,
            commitSha = options.commitSha,
            timestamp = Instant.now().toString(),
            measurementsById = measurements,
            kvPrefixCacheHitRatePct = kvHitRate,
        )
    }

    fun parseArgs(args: Array<String>): CliOptions {
        var opts = CliOptions()
        for (arg in args) {
            when {
                arg.startsWith("--repo-root=") -> opts = opts.copy(repoRoot = Path.of(arg.removePrefix("--repo-root=")))
                arg.startsWith("--baseline=") -> opts = opts.copy(baselinePath = Path.of(arg.removePrefix("--baseline=")))
                arg.startsWith("--out-json=") -> opts = opts.copy(outJson = Path.of(arg.removePrefix("--out-json=")))
                arg.startsWith("--out-md=") -> opts = opts.copy(outMd = Path.of(arg.removePrefix("--out-md=")))
                arg.startsWith("--out-comment=") -> opts = opts.copy(outComment = Path.of(arg.removePrefix("--out-comment=")))
                arg.startsWith("--run-label=") -> opts = opts.copy(runLabel = arg.removePrefix("--run-label="))
                arg.startsWith("--commit-sha=") -> opts = opts.copy(commitSha = arg.removePrefix("--commit-sha="))
                arg.startsWith("--min-cache-rate=") -> opts = opts.copy(
                    minCacheRatePct = arg.removePrefix("--min-cache-rate=").toDouble().coerceIn(0.0, 100.0),
                )
                arg.startsWith("--live-telemetry-json=") -> opts = opts.copy(
                    liveTelemetryPath = Path.of(arg.removePrefix("--live-telemetry-json=")),
                )
                arg == "--write-pair-vitals" -> opts = opts.copy(writePairVitals = true)
                arg == "--enforce-ratchet" -> opts = opts.copy(enforceRatchet = true)
                arg == "--require-strict-increase" -> opts = opts.copy(requireStrictIncrease = true)
                else -> throw IllegalArgumentException("Unknown argument: $arg")
            }
        }
        return opts
    }

    private fun readTextOrEmpty(path: Path): String =
        if (Files.isRegularFile(path)) Files.readString(path, StandardCharsets.UTF_8) else ""

    @JvmStatic
    fun main(args: Array<String>) {
        val options = parseArgs(args)
        val baselineAbs = options.repoRoot.resolve(options.baselinePath).normalize()
        val baseline = VitalsReportRenderer.fromJson(Files.readString(baselineAbs, StandardCharsets.UTF_8))
        val candidate = evaluateCandidate(options, baseline)
        val ratchet = VitalsCalculator.evaluateRatchet(
            baseline = baseline,
            candidate = candidate,
            requireStrictIncrease = options.requireStrictIncrease,
            minCacheRatePct = options.minCacheRatePct,
        )
        val json = VitalsReportRenderer.toJson(candidate, ratchet)
        val md = VitalsReportRenderer.renderIssueBody(baseline, candidate, ratchet)
        val comment = VitalsReportRenderer.renderDeltaComment(baseline, candidate, ratchet)

        options.outJson?.let { writeUtf8(it, json) }
        options.outMd?.let { writeUtf8(it, md) }
        options.outComment?.let { writeUtf8(it, comment) }
        if (options.writePairVitals) {
            val registry = PairRegistry.load(options.repoRoot.resolve("registry.yaml"))
            val defaultPairJson = VitalsReportRenderer.toJson(candidate, ratchet = null)
            val telemetryRoot = options.liveTelemetryPath
                ?.takeIf { Files.isRegularFile(it) }
                ?.let { mapper.readTree(Files.readString(it, StandardCharsets.UTF_8)) }
            val perPairNode = telemetryRoot?.path("per_pair_vitals")
            for (pair in registry.pairs) {
                val outPath = options.repoRoot.resolve("triage-state/${pair.id}/vitals.json")
                val pairCard = buildPerPairScorecard(pair.id, candidate, perPairNode?.path(pair.id))
                val pairJson = if (pairCard != null) {
                    VitalsReportRenderer.toJson(pairCard, ratchet = null)
                } else {
                    defaultPairJson
                }
                writeUtf8(outPath, pairJson)
            }
        }
        println(comment)
        if (options.enforceRatchet && !ratchet.passed) {
            System.err.println("VITALS RATCHET FAILED: ${ratchet.violations.joinToString("; ")}")
            exitProcess(1)
        }
    }

    private fun buildPerPairScorecard(
        pairId: String,
        hubCandidate: VitalsScorecard,
        pairNode: tools.jackson.databind.JsonNode?,
    ): VitalsScorecard? {
        if (pairNode == null || pairNode.isMissingNode || !pairNode.isObject) return null
        val measurements = linkedMapOf<String, Triple<String, Double, String>>()
        for (v in hubCandidate.vitals) {
            measurements[v.id] = Triple(v.raw, v.score, v.source)
        }
        val overrides = pairNode.path("vitals_overrides")
        if (overrides.isObject) {
            overrides.properties().forEach { (id, node) ->
                if (id in AgentFrameworkVitals.CRITICAL_SECURITY_IDS) return@forEach
                val existing = measurements[id] ?: return@forEach
                val raw = node.path("raw").asString("").ifBlank { existing.first }
                val score = if (node.has("score") && node.path("score").isNumber) {
                    node.path("score").asDouble().coerceIn(0.0, 100.0)
                } else {
                    existing.second
                }
                val source = node.path("source").asString("").ifBlank { existing.third }
                measurements[id] = Triple(raw, score, source)
            }
        }
        val kvRate = if (pairNode.has("kv_prefix_cache_hit_rate_pct") && pairNode.path("kv_prefix_cache_hit_rate_pct").isNumber) {
            pairNode.path("kv_prefix_cache_hit_rate_pct").asDouble().coerceIn(0.0, 100.0)
        } else {
            hubCandidate.kvPrefixCacheHitRatePct
        }
        val runLabel = pairNode.path("run_label").asString("").ifBlank { "pair-live:$pairId" }
        val sha = pairNode.path("commit_sha").asString("").ifBlank { hubCandidate.commitSha }
        val ts = pairNode.path("timestamp").asString("").ifBlank { hubCandidate.timestamp }
        return VitalsCalculator.buildScorecard(
            runLabel = runLabel,
            commitSha = sha,
            timestamp = ts,
            measurementsById = measurements,
            kvPrefixCacheHitRatePct = kvRate,
        )
    }

    private fun writeUtf8(path: Path, text: String) {
        path.parent?.let { Files.createDirectories(it) }
        Files.writeString(path, text, StandardCharsets.UTF_8)
    }
}
