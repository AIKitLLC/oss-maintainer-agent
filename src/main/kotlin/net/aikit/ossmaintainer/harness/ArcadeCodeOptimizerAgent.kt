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
package net.aikit.ossmaintainer.harness

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import net.aikit.ossmaintainer.config.ContextCompactionSettings
import net.aikit.ossmaintainer.config.PromptCachingSettings
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.Redactor
import net.aikit.ossmaintainer.llm.FreeLlmPort
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmCompletionResponse
import net.aikit.ossmaintainer.llm.LlmProviderException
import net.aikit.ossmaintainer.rulite.RuliteKnowledgeEngine
import net.aikit.ossmaintainer.triage.ForkPrReviewRequest
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant

data class ContextCompactionPolicy(
    val enabled: Boolean = true,
    val maxHistoryChars: Int = DEFAULT_MAX_HISTORY_CHARS,
    val keepRecentTurns: Int = DEFAULT_KEEP_RECENT_TURNS,
) {
    init {
        require(maxHistoryChars >= 1) { "maxHistoryChars must be >= 1" }
        require(keepRecentTurns >= 1) { "keepRecentTurns must be >= 1" }
    }

    companion object {
        const val DEFAULT_MAX_HISTORY_CHARS = 240_000
        const val DEFAULT_KEEP_RECENT_TURNS = 4

        fun fromSettings(settings: ContextCompactionSettings): ContextCompactionPolicy = ContextCompactionPolicy(
            enabled = settings.enabled,
            maxHistoryChars = settings.maxHistoryChars,
            keepRecentTurns = settings.keepRecentTurns,
        )
    }
}

data class OptimizationRunRequest(
    val targetRepoSlug: String,
    val worktreeDir: Path,
    val baseSha: String,
    val task: OptimizationTask,
    val baselineSnapshot: ArcadeRepoSnapshot,
    val instructionProfile: InstructionProfile,
    val activeLessons: List<HarnessLesson> = emptyList(),
    val maxTurns: Int = DEFAULT_MAX_TURNS,
    val maxFiles: Int = ForkPrReviewRequest.DEFAULT_MAX_FILES,
    val maxChangedLines: Int = ForkPrReviewRequest.DEFAULT_MAX_CHANGED_LINES,
    val openPr: Boolean = false,
    val rulite: RuliteKnowledgeEngine? = null,
    val codeGraphHandle: String? = null,
    val maxStagnantAttempts: Int = DEFAULT_MAX_STAGNANT_ATTEMPTS,
    val goal: OptimizerGoal = OptimizerGoal.ARCADE,
    val compactionPolicy: ContextCompactionPolicy = ContextCompactionPolicy(),
    val promptCaching: PromptCachingSettings = PromptCachingSettings(),
) {
    init {
        require(maxTurns in 1..MAX_TURNS_LIMIT) { "maxTurns must be 1..$MAX_TURNS_LIMIT" }
        require(maxStagnantAttempts >= 1) { "maxStagnantAttempts must be >= 1" }
    }

    companion object {
        const val MAX_TURNS_LIMIT = 100
        const val DEFAULT_MAX_TURNS = 100
        const val DEFAULT_MAX_STAGNANT_ATTEMPTS = 3
        const val DEFAULT_PERF_MAX_FILES = 15
        const val DEFAULT_PERF_MAX_CHANGED_LINES = 1200

        fun maxFilesForTask(taskType: String): Int = when (taskType) {
            "cycle" -> ForkPrReviewRequest.DEFAULT_CYCLE_MAX_FILES
            "performance" -> DEFAULT_PERF_MAX_FILES
            else -> ForkPrReviewRequest.DEFAULT_MAX_FILES
        }

        fun maxChangedLinesForTask(taskType: String): Int = when (taskType) {
            "cycle" -> ForkPrReviewRequest.DEFAULT_CYCLE_MAX_CHANGED_LINES
            "performance" -> DEFAULT_PERF_MAX_CHANGED_LINES
            else -> ForkPrReviewRequest.DEFAULT_MAX_CHANGED_LINES
        }
    }
}

data class TargetDiagnosis(
    val taskId: String,
    val module: String,
    val reason: String,
    val stagnantChecks: Int,
    val smellSwapDetected: Boolean,
    val turnsUsed: Int,
    val baselineCycles: Int,
    val lastCycles: Int,
    val baselineHighSmells: Int,
    val lastHighSmells: Int,
    val baselineTotalSmells: Int,
    val lastTotalSmells: Int,
    val topSmells: List<String>,
    val recommendation: String,
)

data class PerfProofReport(
    val moduleHotspotsBefore: Int,
    val moduleHotspotsAfter: Int,
    val moduleRoiBefore: Int,
    val moduleRoiAfter: Int,
    val targetHotspotsBefore: Int,
    val targetHotspotsAfter: Int,
    val targetRoiBefore: Int,
    val targetRoiAfter: Int,
    val targetByCategoryBefore: Map<String, Int>,
    val targetByCategoryAfter: Map<String, Int>,
    val testsUpdated: Boolean,
    val benchLines: List<String> = emptyList(),
)

data class JavaModernProofReport(
    val moduleSignalsBefore: Int,
    val moduleSignalsAfter: Int,
    val moduleRoiBefore: Int,
    val moduleRoiAfter: Int,
    val targetSignalsBefore: Int,
    val targetSignalsAfter: Int,
    val targetRoiBefore: Int,
    val targetRoiAfter: Int,
    val targetByCategoryBefore: Map<String, Int>,
    val targetByCategoryAfter: Map<String, Int>,
    val testsUpdated: Boolean,
    val repoJavaBaseline: String = "",
    val benchLines: List<String> = emptyList(),
)

data class OptimizationRunResult(
    val metric: HarnessRunMetric,
    val passedHardGate: Boolean,
    val summary: String,
    val compatibilityNotes: String,
    val distilledLesson: String?,
    val distilledCategory: String,
    val finalSnapshot: ArcadeRepoSnapshot?,
    val diffStats: DiffStats,
    val turnLog: List<String>,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val promptCacheHitTokens: Int = 0,
    val promptCacheMissTokens: Int = 0,
    val diagnosis: TargetDiagnosis? = null,
    val shouldRotateTarget: Boolean = false,
    val perfProof: PerfProofReport? = null,
    val javaModernProof: JavaModernProofReport? = null,
    val compactionsTriggered: Int = 0,
    val compactedHistoryEntries: Int = 0,
    val charsSavedByCompaction: Int = 0,
) {
    val promptCacheHitRatePct: Double
        get() {
            val denom = if (promptCacheHitTokens + promptCacheMissTokens > 0) {
                promptCacheHitTokens + promptCacheMissTokens
            } else {
                promptTokens
            }
            return if (denom <= 0) 0.0 else ((promptCacheHitTokens.toDouble() * 100.0) / denom).coerceIn(0.0, 100.0)
        }
}

/**
 * Embabel GOAP `@Agent` driving a multi-turn, tool-using architectural optimization loop
 * backed by Google Free Gemini (`gemini-helium` -> `gemini-3.8-flash` -> `gemini-3.5-flash-lite`),
 * deterministic Maven + Spotless + 2-Level ARCADE hard gates, and an automated post-run
 * self-improvement Reflector that distills reusable lessons into `harness/lessons.json`.
 */
@Agent(
    name = "OssMaintainerArcadeOptimizer",
    description = "Tool-using Kotlin/JVM architectural optimizer that breaks ARCADE Level-2 cycles and high smells with deterministic verification and self-improving instructions.",
)
class ArcadeCodeOptimizerAgent(
    private val llm: FreeLlmPort,
    private val reflectorLlm: FreeLlmPort = llm,
    private val killSwitch: KillSwitch,
    private val clock: Clock = Clock.systemUTC(),
    private val transientLlmRetryBackoffMs: Long = 3_000L,
    private val deepSeekReasoningEffort: String? = null,
    private val arcadeSnapshotRunner: (Path) -> ArcadeRepoSnapshot = { ArcadeTaskDiscovery.runArcadeSnapshot(it) },
) {
    private val mapper: JsonMapper = JsonMapper.builder().build()
    private val codegraphToolNames = setOf("graph_lookup", "graph_blast_radius", "semantic_search")

    internal fun logTurnHeartbeat(turn: Int, maxTurns: Int, taskId: String, status: String) {
        println("[turn $turn/$maxTurns] task=$taskId status=$status")
        System.out.flush()
    }

    internal fun isTransientLlmFailure(e: LlmProviderException): Boolean {
        if (!e.retryableAtCaller) return false
        val code = e.statusCode
        return code == null || code >= 500 || code == 429
    }

    internal fun completeWithSingleTransientRetry(
        request: LlmCompletionRequest,
        onCall: () -> Unit,
    ): LlmCompletionResponse {
        onCall()
        return try {
            llm.complete(request)
        } catch (e: LlmProviderException) {
            if (!isTransientLlmFailure(e)) throw e
            if (transientLlmRetryBackoffMs > 0L) {
                try {
                    Thread.sleep(transientLlmRetryBackoffMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                }
            }
            onCall()
            llm.complete(request)
        }
    }

    @Action
    @AchievesGoal(description = "Run a bounded tool-using refactor loop, enforce Maven + ARCADE hard gates, and distill a self-improvement lesson.")
    fun optimize(request: OptimizationRunRequest): OptimizationRunResult {
        val startedAt = clock.instant()
        val tools = CodingWorkspaceTools(
            repoRoot = request.worktreeDir,
            allowedModulePrefix = request.task.module,
            rulite = request.rulite,
            codeGraphHandle = request.codeGraphHandle,
            arcadeSnapshotRunner = arcadeSnapshotRunner,
        )
        val systemPrompt = InstructionRegistry.renderSystemPrompt(
            profile = request.instructionProfile,
            lessons = request.activeLessons,
        )
        val history = mutableListOf<String>()
        val turnLog = mutableListOf<String>()

        var turnsUsed = 0
        var llmCalls = 0
        var codegraphCalls = 0
        var compileFailures = 0
        var spotlessFailures = 0
        var lastModel = llm.modelName
        var finishSummary = ""
        var finishCompat = ""
        var latestSnapshot: ArcadeRepoSnapshot? = null
        var passedHardGate = false
        var failureCategory = ""
        var outcome = HarnessRunMetric.OUTCOME_FAILED_BUDGET
        var consecutiveNonImprovingArcade = 0
        var smellSwapDetected = false
        var prevSmellTypesSig: String? = null
        var prevTotalSmells: Int? = null
        val seenNonImprovingStates = mutableSetOf<String>()
        var stagnationTriggered = false
        var targetDiagnosis: TargetDiagnosis? = null
        var latestPerfProof: PerfProofReport? = null
        var latestJavaModernProof: JavaModernProofReport? = null

        val baselinePerfHotspots = if (request.goal == OptimizerGoal.PERFORMANCE) {
            ArcadeTaskDiscovery.scanModulePerformanceHotspots(request.worktreeDir, request.task.module)
        } else {
            null
        }
        val baselineJavaSignals = if (request.goal == OptimizerGoal.JAVA_MODERNIZE) {
            ArcadeTaskDiscovery.scanModuleJavaModernizationSignals(request.worktreeDir, request.task.module)
        } else {
            null
        }
        val repoJavaBaseline = if (request.goal == OptimizerGoal.JAVA_MODERNIZE) {
            ArcadeTaskDiscovery.detectRepoJavaBaseline(request.worktreeDir)
        } else {
            null
        }
        val taskHeader = buildString {
            appendLine("## Assigned Optimization Task")
            appendLine("- **Goal Lane:** `${request.goal.cliName}`")
            appendLine("- **Repository:** `${request.targetRepoSlug}` (`main@${request.baseSha.take(9)}`)")
            appendLine("- **Target Module:** `${request.task.module}`")
            appendLine("- **Task ID:** `${request.task.taskId}` (`${request.task.taskType}`)")
            appendLine("- **Diff Budget:** <= ${request.maxFiles} files, <= ${request.maxChangedLines} changed lines")
            appendLine("- **Objective:** ${request.task.description}")
            appendLine("- **Target Packages:** ${request.task.targetPackages.joinToString(", ") { "`$it`" }}")
            appendLine("- **Baseline ARCADE (repo-wide):** `cycles=${request.baselineSnapshot.totalCycles}`, `high_smells=${request.baselineSnapshot.totalHighSmells}`, `total_smells=${request.baselineSnapshot.totalSmells}`, `spec_errors=${request.baselineSnapshot.specErrors}`")
            if (baselinePerfHotspots != null) {
                appendLine("- **Baseline Performance Hotspots (`${request.task.module}`):** `total=${baselinePerfHotspots.totalCount}` (${baselinePerfHotspots.countsByCategory})")
            }
            if (baselineJavaSignals != null && repoJavaBaseline != null) {
                appendLine("- **Detected Repo JDK Baseline:** `${repoJavaBaseline.formatSummary()}`")
                appendLine("- **Baseline Java Modernization Signals (`${request.task.module}`):** `total=${baselineJavaSignals.totalCount}`, `roi=${baselineJavaSignals.roiScore}` (${baselineJavaSignals.countsByCategory})")
            }
            appendLine()
            val signalHeading = when (request.goal) {
                OptimizerGoal.PERFORMANCE -> "### Pre-Extracted Hot-Path Signals"
                OptimizerGoal.JAVA_MODERNIZE -> "### Pre-Extracted Java Modernization Signals"
                OptimizerGoal.ARCADE -> "### Pre-Extracted Package Graph / Files"
            }
            appendLine(signalHeading)
            appendLine(request.task.edgeSummary)
        }

        val taskHeaderWithCodegraph = if (tools.hasCodeGraph()) {
            val seedQuery = request.task.targetPackages
                .joinToString(" ") { it.substringAfterLast('.') }
                .ifBlank { request.task.description }
            val blast = tools.graphBlastRadius(seedQuery.take(300), k = 5, hops = 2)
            if (blast.ok && blast.output.isNotBlank()) {
                taskHeader + "\n\n### Preloaded Codegraph Blast Radius (rul-sqlite)" +
                    "\n" + blast.output.take(2000)
            } else {
                taskHeader
            }
        } else {
            taskHeader
        }

        val readCache = mutableMapOf<String, Pair<Int, String>>()
        val cacheRoutingKey = request.promptCaching.routingKeyFor(
            repoSlugOrName = request.targetRepoSlug,
            goal = if (request.goal == OptimizerGoal.ARCADE) null else request.goal.cliName,
        )
        val promptCacheRetention = request.promptCaching.effectiveRetention()
        var totalPromptTokens = 0
        var totalCompletionTokens = 0
        var totalPromptCacheHitTokens = 0
        var totalPromptCacheMissTokens = 0
        var epochNumber = 0
        var compactionsTriggered = 0
        var compactedHistoryEntries = 0
        var charsSavedByCompaction = 0
        var finishTriggeredAndPassed = false

        fun maybeCompactHistoryEpoch() {
            val compacted = compactHistoryEpochIfNeeded(
                history = history,
                policy = request.compactionPolicy,
                currentEpoch = epochNumber,
            )
            if (compacted.compacted) {
                epochNumber = compacted.epochNumber
                compactionsTriggered++
                compactedHistoryEntries += compacted.compactedEntriesCount
                charsSavedByCompaction += compacted.charsSaved
                if (compacted.endTurn > 0) {
                    readCache.entries.removeIf { it.value.first <= compacted.endTurn }
                }
                turnLog += "Epoch #${compacted.epochNumber} compaction: collapsed ${compacted.compactedEntriesCount} turn(s) (Turns ${compacted.startTurn}..${compacted.endTurn}), saved ${compacted.charsSaved} chars"
            }
        }

        for (turn in 1..request.maxTurns) {
            killSwitch.check()
            turnsUsed = turn

            val userPrompt = buildTurnPrompt(
                taskHeader = taskHeaderWithCodegraph,
                history = history,
                turn = turn,
                maxTurns = request.maxTurns,
                editsAppliedSoFar = tools.gitDiffStats().changedFiles.size,
                maxFiles = request.maxFiles,
                hasCodeGraph = tools.hasCodeGraph(),
            )

            val response = try {
                completeWithSingleTransientRetry(
                    LlmCompletionRequest(
                        systemPrompt = systemPrompt,
                        userPrompt = userPrompt,
                        maxOutputTokens = 8192,
                        temperature = 0.0,
                        reasoningEffort = deepSeekReasoningEffort,
                        cacheRoutingKey = cacheRoutingKey,
                        promptCacheRetention = promptCacheRetention,
                    ),
                    onCall = { llmCalls++ },
                )
            } catch (e: Exception) {
                failureCategory = formatLlmFailureCategory(e)
                outcome = HarnessRunMetric.OUTCOME_FAILED_LLM
                turnLog += "Turn $turn: LLM error: $failureCategory"
                logTurnHeartbeat(turn, request.maxTurns, request.task.taskId, "llm_error")
                break
            }
            lastModel = "${response.provider}/${response.model}"
            response.usage?.let { u ->
                totalPromptTokens += u.promptTokens
                totalCompletionTokens += u.completionTokens
                totalPromptCacheHitTokens += u.promptCacheHitTokens
                totalPromptCacheMissTokens += u.promptCacheMissTokens
            }

            val actionNode = parseActionJson(response.text)
            if (actionNode == null) {
                val errObs = "ERROR: Response was not valid JSON matching {\"thought\",\"actions\":[{\"tool\",\"args\"}]}. Return strictly ONE raw JSON object."
                history += capHistoryEntry("### Turn $turn (INVALID JSON)\nObservation: $errObs")
                maybeCompactHistoryEpoch()
                turnLog += "Turn $turn: invalid JSON from model"
                logTurnHeartbeat(turn, request.maxTurns, request.task.taskId, "invalid_json")
                continue
            }

            val thought = actionNode.path("thought").asString("").take(220)
            val actionItems = extractActionItems(actionNode)
            if (actionItems.isEmpty()) {
                val errObs = "ERROR: JSON missing non-empty 'actions' array (or 'tool' field). Example: {\"thought\":\"...\",\"actions\":[{\"tool\":\"read_file\",\"args\":{\"path\":\"...\"}}]}"
                history += capHistoryEntry("### Turn $turn (EMPTY ACTIONS)\nThought: $thought\nObservation: $errObs")
                maybeCompactHistoryEpoch()
                turnLog += "Turn $turn [empty]: $thought"
                logTurnHeartbeat(turn, request.maxTurns, request.task.taskId, "empty_actions")
                continue
            }

            val turnObsParts = mutableListOf<String>()
            val turnToolsUsed = mutableListOf<String>()
            val pendingReadCommits = mutableListOf<PendingReadCommit>()
            for ((toolName, args) in actionItems.take(10)) {
                turnToolsUsed += toolName
                if (toolName in codegraphToolNames) codegraphCalls++
                if (toolName == "finish") {
                    finishSummary = args.path("summary").asString("").trim().ifBlank { request.task.prTitle }
                    finishCompat = args.path("compatibilityNotes").asString("").trim()
                        .ifBlank { "Preserves Kotlin source compatibility and passes full module verification." }

                    val gateOutcome = verifyFinalHardGate(
                        tools = tools,
                        request = request,
                        baselinePerfHotspots = baselinePerfHotspots,
                        baselineJavaSignals = baselineJavaSignals,
                        repoJavaBaseline = repoJavaBaseline,
                    )
                    latestSnapshot = gateOutcome.snapshot ?: latestSnapshot
                    latestPerfProof = gateOutcome.perfProof ?: latestPerfProof
                    latestJavaModernProof = gateOutcome.javaModernProof ?: latestJavaModernProof
                    if (gateOutcome.compileFailed) compileFailures++
                    if (gateOutcome.spotlessFailed) spotlessFailures++

                    if (gateOutcome.passed) {
                        passedHardGate = true
                        finishTriggeredAndPassed = true
                        outcome = if (request.openPr) {
                            HarnessRunMetric.OUTCOME_PR_OPENED
                        } else {
                            HarnessRunMetric.OUTCOME_VERIFIED_DRY_RUN
                        }
                        failureCategory = ""
                        turnLog += "Turn $turn [${turnToolsUsed.joinToString("+")} -> HARD_GATE PASS]: ${gateOutcome.message}"
                        logTurnHeartbeat(turn, request.maxTurns, request.task.taskId, "finish_pass")
                        break
                    } else {
                        failureCategory = gateOutcome.failureCategory
                        outcome = gateOutcome.outcomeOnFail
                        turnObsParts += "[finish -> REJECTED by Hard Gate]:\n${gateOutcome.message}\nFix the blocking issue and verify before calling `finish` again."
                        turnLog += "Turn $turn [${turnToolsUsed.joinToString("+")} -> HARD_GATE REJECTED]: $failureCategory"
                        logTurnHeartbeat(turn, request.maxTurns, request.task.taskId, "finish_rejected:$failureCategory")
                        break
                    }
                }

                val toolOutcome = executeTool(
                    toolName = toolName,
                    args = args,
                    tools = tools,
                    request = request,
                )
                if (toolOutcome.snapshot != null) {
                    latestSnapshot = toolOutcome.snapshot
                }
                if (toolOutcome.result.isCompileError) compileFailures++
                if (toolOutcome.result.isSpotlessError) spotlessFailures++

                val boundedObs = when {
                    toolName == "read_file" && toolOutcome.result.ok -> {
                        val relPath = args.path("path").asString("").trim()
                        val startLine = args.path("startLine").asInt(1)
                        val endLine = args.path("endLine").asInt(CodingWorkspaceTools.DEFAULT_READ_LINES)
                        val cacheKey = "$relPath:$startLine-$endLine"
                        val compacted = compactObservation(toolName, toolOutcome.result.output)
                        val hash = sha256Hex(compacted)
                        val prev = readCache[cacheKey]
                        if (prev != null && prev.second == hash) {
                            "[cache-ref: $relPath unchanged since Turn ${prev.first}]"
                        } else {
                            pendingReadCommits += PendingReadCommit(
                                partIndex = turnObsParts.size,
                                cacheKey = cacheKey,
                                turn = turn,
                                hash = hash,
                            )
                            compacted
                        }
                    }
                    toolName in FILE_MUTATING_TOOLS && toolOutcome.result.ok -> {
                        val p = args.path("path").asString("").trim()
                        val src = args.path("src").asString("").trim()
                        val dst = args.path("dst").asString("").trim()
                        val from = args.path("from").asString(args.path("fromPath").asString("")).trim()
                        val to = args.path("to").asString(args.path("toPath").asString("")).trim()
                        val mutatedPaths = listOf(p, src, dst, from, to).filter { it.isNotBlank() }
                        invalidateReadCache(readCache, mutatedPaths)
                        val mutatedPrefixes = mutatedPaths.map { "$it:" }
                        if (mutatedPrefixes.isNotEmpty()) {
                            pendingReadCommits.removeIf { c -> mutatedPrefixes.any { c.cacheKey.startsWith(it) } }
                        }
                        compactObservation(toolName, toolOutcome.result.output)
                    }
                    else -> compactObservation(toolName, toolOutcome.result.output)
                }
                turnObsParts += "[$toolName -> ${if (toolOutcome.result.ok) "OK" else "FAIL"}]\n$boundedObs"
                if (toolName == "run_arcade" && toolOutcome.snapshot != null) {
                    val snap = toolOutcome.snapshot
                    if (arcadeCriterionMet(request.goal, request.baselineSnapshot, snap)) {
                        consecutiveNonImprovingArcade = 0
                        smellSwapDetected = false
                        prevSmellTypesSig = null
                        prevTotalSmells = null
                    } else {
                        consecutiveNonImprovingArcade++
                        val typesSig = arcadeSmellTypesSignature(snap, request.task.module)
                        val stateSig = arcadeStateSignature(snap, request.task.module)
                        if (consecutiveNonImprovingArcade >= 2 &&
                            snap.totalSmells >= request.baselineSnapshot.totalSmells &&
                            (
                                stateSig in seenNonImprovingStates ||
                                    (prevSmellTypesSig != null && prevSmellTypesSig != typesSig && snap.totalSmells >= (prevTotalSmells ?: Int.MAX_VALUE))
                                )
                        ) {
                            smellSwapDetected = true
                        }
                        seenNonImprovingStates += stateSig
                        prevSmellTypesSig = typesSig
                        prevTotalSmells = snap.totalSmells

                        if (consecutiveNonImprovingArcade >= request.maxStagnantAttempts) {
                            val resetRes = tools.resetWorktreeHard()
                            stagnationTriggered = true
                            val topSmells = CodingWorkspaceTools.formatTopSmells(
                                snap.moduleMetrics(request.task.module)?.smells?.takeIf { it.isNotEmpty() }
                                    ?: snap.modules.flatMap { it.smells },
                                limit = 5,
                            )
                            val reason = if (smellSwapDetected) {
                                "Smell-swap loop detected across $consecutiveNonImprovingArcade non-improving run_arcade checks (total smells stayed >= baseline ${request.baselineSnapshot.totalSmells})."
                            } else {
                                "Stagnation early-stop after $consecutiveNonImprovingArcade consecutive non-improving run_arcade checks."
                            }
                            val recommendation = if (smellSwapDetected) {
                                "Avoid splitting into <3-entity subpackages (use inspect_package_entities first); keep cohesive types together or pick a lower-coupling target."
                            } else {
                                "Rotate to next eligible module; reconsider decomposition strategy before retrying ${request.task.taskId}."
                            }
                            targetDiagnosis = TargetDiagnosis(
                                taskId = request.task.taskId,
                                module = request.task.module,
                                reason = reason,
                                stagnantChecks = consecutiveNonImprovingArcade,
                                smellSwapDetected = smellSwapDetected,
                                turnsUsed = turn,
                                baselineCycles = request.baselineSnapshot.totalCycles,
                                lastCycles = snap.totalCycles,
                                baselineHighSmells = request.baselineSnapshot.totalHighSmells,
                                lastHighSmells = snap.totalHighSmells,
                                baselineTotalSmells = request.baselineSnapshot.totalSmells,
                                lastTotalSmells = snap.totalSmells,
                                topSmells = topSmells,
                                recommendation = recommendation,
                            )
                            failureCategory = if (smellSwapDetected) InstructionRegistry.STAGNATION_SMELL_SWAP else "stagnation_early_stop"
                            outcome = HarnessRunMetric.OUTCOME_FAILED_ARCADE
                            turnObsParts += "[STAGNATION_EARLY_STOP] $reason Reset: ${resetRes.output}. Rotating to next target."
                            turnLog += "Turn $turn [${turnToolsUsed.joinToString("+")} -> STAGNATION_EARLY_STOP]: $reason (resetOk=${resetRes.ok})"
                            logTurnHeartbeat(turn, request.maxTurns, request.task.taskId, "stagnation_early_stop")
                            break
                        }
                    }
                }
                // Stop batch early if an edit/maven step fails so the model sees the exact error immediately
                if (!toolOutcome.result.ok && toolName in setOf("edit_file", "create_file", "run_maven")) {
                    break
                }
            }
            if (finishTriggeredAndPassed || stagnationTriggered) {
                break
            }
            if (turnObsParts.isNotEmpty()) {
                turnLog += "Turn $turn [${turnToolsUsed.joinToString("+")}]: $thought"
                history += finalizeTurnHistoryEntry(
                    header = "### Turn $turn (${turnToolsUsed.joinToString(", ")})\nThought: $thought\n",
                    obsParts = turnObsParts,
                    readCache = readCache,
                    pendingReadCommits = pendingReadCommits,
                )
                maybeCompactHistoryEpoch()
                logTurnHeartbeat(turn, request.maxTurns, request.task.taskId, turnToolsUsed.joinToString("+"))
            }
        }

        // Auto-finish rescue: if the agent already achieved strict ARCADE improvement on the final turn
        // without an extra turn left to invoke `finish`, still run the full ironclad Hard Gate!
        var finalDiff = tools.gitDiffStats()
        if (!passedHardGate &&
            !stagnationTriggered &&
            outcome != HarnessRunMetric.OUTCOME_FAILED_LLM &&
            finalDiff.changedFiles.isNotEmpty() &&
            latestSnapshot != null &&
            arcadeCriterionMet(request.goal, request.baselineSnapshot, latestSnapshot)
        ) {
            val rescueGate = verifyFinalHardGate(
                tools = tools,
                request = request,
                baselinePerfHotspots = baselinePerfHotspots,
                baselineJavaSignals = baselineJavaSignals,
                repoJavaBaseline = repoJavaBaseline,
            )
            latestSnapshot = rescueGate.snapshot ?: latestSnapshot
            latestPerfProof = rescueGate.perfProof ?: latestPerfProof
            latestJavaModernProof = rescueGate.javaModernProof ?: latestJavaModernProof
            if (rescueGate.compileFailed) compileFailures++
            if (rescueGate.spotlessFailed) spotlessFailures++
            if (rescueGate.passed) {
                passedHardGate = true
                outcome = if (request.openPr) {
                    HarnessRunMetric.OUTCOME_PR_OPENED
                } else {
                    HarnessRunMetric.OUTCOME_VERIFIED_DRY_RUN
                }
                failureCategory = ""
                finishSummary = request.task.prTitle
                finishCompat = "Verified with full module tests, Spotless, downstream -amd test-compile, and zero-regression 2-Level ARCADE FQN gate."
                turnLog += "Auto-Finish [HARD_GATE PASS]: ${rescueGate.message}"
                finalDiff = tools.gitDiffStats()
            } else {
                failureCategory = rescueGate.failureCategory
                outcome = rescueGate.outcomeOnFail
                turnLog += "Auto-Finish [HARD_GATE REJECTED]: $failureCategory"
            }
        }
        if (!passedHardGate && failureCategory.isBlank()) {
            failureCategory = "max_turns_exhausted(${request.maxTurns})"
            outcome = HarnessRunMetric.OUTCOME_FAILED_BUDGET
        }

        val durationSec = Duration.between(startedAt, clock.instant()).seconds.coerceAtLeast(1)
        val afterSnap = latestSnapshot ?: request.baselineSnapshot
        val runId = "opt-${startedAt.epochSecond}-${request.task.taskId}"

        val metric = HarnessRunMetric(
            runId = runId,
            timestamp = startedAt.toString(),
            instructionVersion = request.instructionProfile.version,
            model = lastModel,
            targetRepo = request.targetRepoSlug,
            module = request.task.module,
            taskId = request.task.taskId,
            taskType = request.task.taskType,
            baseSha = request.baseSha,
            turnsUsed = turnsUsed,
            llmCalls = llmCalls,
            compileFailures = compileFailures,
            spotlessFailures = spotlessFailures,
            cyclesBefore = request.baselineSnapshot.totalCycles,
            cyclesAfter = afterSnap.totalCycles,
            smellsBefore = request.baselineSnapshot.totalSmells,
            smellsAfter = afterSnap.totalSmells,
            highSmellsBefore = request.baselineSnapshot.totalHighSmells,
            highSmellsAfter = afterSnap.totalHighSmells,
            outcome = outcome,
            failureCategory = failureCategory,
            codegraphCalls = codegraphCalls,
            durationSec = durationSec,
            compactionsTriggered = compactionsTriggered,
            compactedHistoryEntries = compactedHistoryEntries,
            charsSavedByCompaction = charsSavedByCompaction,
        )

        val (lessonRule, lessonCategory) = distillSelfImprovementLesson(
            metric = metric,
            turnLog = turnLog,
            historyTail = history.takeLast(4),
        )

        return OptimizationRunResult(
            metric = metric,
            passedHardGate = passedHardGate,
            summary = finishSummary.ifBlank { request.task.prTitle },
            compatibilityNotes = finishCompat,
            distilledLesson = lessonRule,
            distilledCategory = lessonCategory,
            finalSnapshot = latestSnapshot,
            diffStats = finalDiff,
            turnLog = turnLog,
            promptTokens = totalPromptTokens,
            completionTokens = totalCompletionTokens,
            promptCacheHitTokens = totalPromptCacheHitTokens,
            promptCacheMissTokens = totalPromptCacheMissTokens,
            diagnosis = targetDiagnosis,
            shouldRotateTarget = stagnationTriggered,
            perfProof = latestPerfProof,
            javaModernProof = latestJavaModernProof,
            compactionsTriggered = compactionsTriggered,
            compactedHistoryEntries = compactedHistoryEntries,
            charsSavedByCompaction = charsSavedByCompaction,
        )
    }

    private data class ToolExecOutcome(
        val result: ToolResult,
        val snapshot: ArcadeRepoSnapshot? = null,
    )

    private fun executeTool(
        toolName: String,
        args: JsonNode,
        tools: CodingWorkspaceTools,
        request: OptimizationRunRequest,
    ): ToolExecOutcome = when (toolName) {
        "list_files" -> ToolExecOutcome(
            tools.listFiles(
                relDir = args.path("dir").asString(request.task.module),
                maxResults = args.path("maxResults").asInt(60),
            ),
        )
        "inspect_package_entities" -> {
            val filesNode = args.path("filesToMove").takeIf { it.isArray } ?: args.path("files")
            val filesToMove: List<String> = if (filesNode.isArray) {
                buildList {
                    for (item in filesNode) {
                        val s = item.asString("").trim()
                        if (s.isNotEmpty()) add(s)
                    }
                }
            } else {
                emptyList()
            }
            ToolExecOutcome(
                tools.inspectPackageEntities(
                    pkgName = args.path("package").asString(args.path("pkg").asString("")),
                    proposedSubpackage = args.path("proposedSubpackage").asString(args.path("subpackage").asString("")),
                    filesToMove = filesToMove,
                ),
            )
        }
        "search_code" -> ToolExecOutcome(
            tools.searchCode(
                query = args.path("query").asString(""),
                pathPrefix = args.path("pathPrefix").asString(""),
                glob = args.path("glob").asString(""),
                regex = args.path("regex").asBoolean(false),
                maxResults = args.path("maxResults").asInt(CodingWorkspaceTools.DEFAULT_SEARCH_MAX_RESULTS),
            ),
        )
        "graph_lookup" -> ToolExecOutcome(
            tools.graphLookup(
                name = args.path("name").asString(""),
                exact = args.path("exact").asBoolean(false),
            ),
        )
        "graph_blast_radius" -> ToolExecOutcome(
            tools.graphBlastRadius(
                query = args.path("query").asString(""),
                k = args.path("k").asInt(5),
                hops = args.path("hops").asInt(2),
            ),
        )
        "semantic_search" -> ToolExecOutcome(
            tools.semanticCodeSearch(
                query = args.path("query").asString(""),
                k = args.path("k").asInt(8),
            ),
        )
        "read_file" -> ToolExecOutcome(
            tools.readFile(
                relPath = args.path("path").asString(""),
                startLine = args.path("startLine").asInt(1),
                endLine = args.path("endLine").asInt(CodingWorkspaceTools.DEFAULT_READ_LINES),
            ),
        )
        "edit_file" -> ToolExecOutcome(
            tools.editFile(
                relPath = args.path("path").asString(""),
                search = args.path("search").asString(""),
                replace = args.path("replace").asString(""),
            ),
        )
        "create_file" -> ToolExecOutcome(
            tools.createFile(
                relPath = args.path("path").asString(""),
                content = args.path("content").asString(""),
            ),
        )
        "delete_file" -> ToolExecOutcome(
            tools.deleteFile(relPath = args.path("path").asString("")),
        )
        "revert_file" -> ToolExecOutcome(
            tools.revertFile(relPath = args.path("path").asString("")),
        )
        "move_file" -> ToolExecOutcome(
            tools.moveFile(
                fromPath = args.path("from").asString(args.path("fromPath").asString("")),
                toPath = args.path("to").asString(args.path("toPath").asString("")),
                updateImports = args.path("updateImports").asBoolean(true),
            ),
        )
        "run_spotless_apply" -> ToolExecOutcome(
            tools.runSpotlessApply(args.path("module").asString(request.task.module)),
        )
        "run_maven" -> ToolExecOutcome(
            tools.runMavenVerify(args.path("module").asString(request.task.module)),
        )
        "run_arcade" -> {
            val (res, snap) = tools.runArcadeCheck(
                baseline = request.baselineSnapshot,
                targetModule = request.task.module,
                requireStrictImprovement = request.goal == OptimizerGoal.ARCADE,
            )
            ToolExecOutcome(res, snap)
        }
        "git_diff_summary" -> ToolExecOutcome(tools.gitDiffSummary())
        else -> ToolExecOutcome(ToolResult(false, "ERROR: Unknown tool '$toolName'"))
    }

    private data class HardGateOutcome(
        val passed: Boolean,
        val message: String,
        val failureCategory: String = "",
        val outcomeOnFail: String = HarnessRunMetric.OUTCOME_FAILED_ARCADE,
        val snapshot: ArcadeRepoSnapshot? = null,
        val compileFailed: Boolean = false,
        val spotlessFailed: Boolean = false,
        val perfProof: PerfProofReport? = null,
        val javaModernProof: JavaModernProofReport? = null,
    )

    private fun verifyFinalHardGate(
        tools: CodingWorkspaceTools,
        request: OptimizationRunRequest,
        baselinePerfHotspots: PerformanceHotspotSummary? = null,
        baselineJavaSignals: JavaModernSignalSummary? = null,
        repoJavaBaseline: JavaInfraBaseline? = null,
    ): HardGateOutcome {
        val diff = tools.gitDiffStats()
        if (diff.changedFiles.isEmpty()) {
            return HardGateOutcome(false, "Zero files modified.", "empty_diff", HarnessRunMetric.OUTCOME_FAILED_ARCADE)
        }
        if (diff.changedFiles.size > request.maxFiles) {
            return HardGateOutcome(
                false,
                "Changed file count ${diff.changedFiles.size} exceeds maxFiles=${request.maxFiles}",
                "diff_too_many_files",
                HarnessRunMetric.OUTCOME_FAILED_ARCADE,
            )
        }
        if (diff.totalChangedLines > request.maxChangedLines) {
            return HardGateOutcome(
                false,
                "Changed lines ${diff.totalChangedLines} exceeds maxChangedLines=${request.maxChangedLines}",
                "diff_too_large",
                HarnessRunMetric.OUTCOME_FAILED_ARCADE,
            )
        }

        if (request.goal == OptimizerGoal.PERFORMANCE || request.goal == OptimizerGoal.JAVA_MODERNIZE) {
            val touchedProd = diff.changedFiles.any { path ->
                path.contains("/src/main/") || path.startsWith("src/main/")
            }
            if (!touchedProd) {
                val label = if (request.goal == OptimizerGoal.JAVA_MODERNIZE) "Java Modernization" else "Performance"
                val category = if (request.goal == OptimizerGoal.JAVA_MODERNIZE) {
                    "java_modern_no_production_change"
                } else {
                    "perf_no_production_change"
                }
                return HardGateOutcome(
                    passed = false,
                    message = "$label Hard Gate FAILED: diff must update at least one production file under src/main/ (changed=${diff.changedFiles}).",
                    failureCategory = category,
                    outcomeOnFail = HarnessRunMetric.OUTCOME_FAILED_ARCADE,
                )
            }
        }

        // Auto-apply Spotless once right before final Maven verify so formatting never causes avoidable rejects
        tools.runSpotlessApply(request.task.module)

        val maven = tools.runMavenVerify(request.task.module)
        if (!maven.ok) {
            return HardGateOutcome(
                passed = false,
                message = "Maven verify FAILED:\n${maven.output}",
                failureCategory = if (maven.isSpotlessError) "spotless_failed" else "maven_compile_or_test_failed",
                outcomeOnFail = HarnessRunMetric.OUTCOME_FAILED_COMPILE,
                compileFailed = maven.isCompileError,
                spotlessFailed = maven.isSpotlessError,
            )
        }

        // Ironclad cross-module compatibility gate: compile ALL downstream dependent modules + their tests
        val downstream = tools.runDownstreamCompileCheck(request.task.module)
        if (!downstream.ok) {
            return HardGateOutcome(
                passed = false,
                message = "Downstream cross-module compile gate FAILED:\n${downstream.output}",
                failureCategory = "downstream_module_compile_failed",
                outcomeOnFail = HarnessRunMetric.OUTCOME_FAILED_COMPILE,
                compileFailed = true,
            )
        }

        val (arcadeRes, snap) = tools.runArcadeCheck(
            baseline = request.baselineSnapshot,
            targetModule = request.task.module,
            requireStrictImprovement = request.goal == OptimizerGoal.ARCADE,
        )
        if (!arcadeRes.ok || snap == null) {
            return HardGateOutcome(
                passed = false,
                message = "ARCADE Hard Gate FAILED:\n${arcadeRes.output}",
                failureCategory = when (request.goal) {
                    OptimizerGoal.PERFORMANCE -> "arcade_regression_in_perf_lane"
                    OptimizerGoal.JAVA_MODERNIZE -> "arcade_regression_in_java_modern_lane"
                    OptimizerGoal.ARCADE -> "arcade_no_improvement_or_regression"
                },
                outcomeOnFail = HarnessRunMetric.OUTCOME_FAILED_ARCADE,
                snapshot = snap,
            )
        }

        if (request.goal == OptimizerGoal.PERFORMANCE) {
            val afterHotspots = ArcadeTaskDiscovery.scanModulePerformanceHotspots(
                repoDir = request.worktreeDir,
                module = request.task.module,
            )
            val beforeHotspots = baselinePerfHotspots ?: afterHotspots
            val targetPkgs = request.task.targetPackages.toSet()
            val benchLines = maven.output.lineSequence()
                .map { it.trim() }
                .filter { it.contains("[PERF_BENCH]") }
                .map { Redactor.excerpt(it, 200) }
                .toList()
                .take(6)
            val touchedTests = diff.changedFiles.any { path ->
                path.contains("/src/test/") || path.startsWith("src/test/")
            }
            val (proof, failure) = evaluatePerfProofGate(
                beforeHotspots = beforeHotspots,
                afterHotspots = afterHotspots,
                targetPackages = targetPkgs,
                touchedTests = touchedTests,
                benchLines = benchLines,
            )
            if (failure != null) {
                return HardGateOutcome(
                    passed = false,
                    message = failure.second,
                    failureCategory = failure.first,
                    outcomeOnFail = HarnessRunMetric.OUTCOME_FAILED_ARCADE,
                    snapshot = snap,
                    perfProof = proof,
                )
            }
            return HardGateOutcome(
                passed = true,
                message = "Maven PASS + Downstream PASS + ARCADE ZERO-REGRESSION + PERF PROOF (target ${proof.targetHotspotsBefore}->${proof.targetHotspotsAfter}, module ${proof.moduleHotspotsBefore}->${proof.moduleHotspotsAfter}, roi ${proof.moduleRoiBefore}->${proof.moduleRoiAfter}, benchLines=${benchLines.size}, cycles ${request.baselineSnapshot.totalCycles}->${snap.totalCycles}, high ${request.baselineSnapshot.totalHighSmells}->${snap.totalHighSmells}, total ${request.baselineSnapshot.totalSmells}->${snap.totalSmells}, files=${diff.changedFiles.size}, lines=${diff.totalChangedLines})",
                snapshot = snap,
                perfProof = proof,
            )
        }

        if (request.goal == OptimizerGoal.JAVA_MODERNIZE) {
            val afterSignals = ArcadeTaskDiscovery.scanModuleJavaModernizationSignals(
                repoDir = request.worktreeDir,
                module = request.task.module,
            )
            val beforeSignals = baselineJavaSignals ?: afterSignals
            val targetPkgs = request.task.targetPackages.toSet()
            val benchLines = maven.output.lineSequence()
                .map { it.trim() }
                .filter { it.contains("[JAVA_BENCH]") }
                .map { Redactor.excerpt(it, 200) }
                .toList()
                .take(6)
            val touchedTests = diff.changedFiles.any { path ->
                path.contains("/src/test/") || path.startsWith("src/test/")
            }
            val (proof, failure) = evaluateJavaModernProofGate(
                beforeSignals = beforeSignals,
                afterSignals = afterSignals,
                targetPackages = targetPkgs,
                touchedTests = touchedTests,
                repoJavaBaseline = repoJavaBaseline?.formatSummary().orEmpty(),
                benchLines = benchLines,
            )
            if (failure != null) {
                return HardGateOutcome(
                    passed = false,
                    message = failure.second,
                    failureCategory = failure.first,
                    outcomeOnFail = HarnessRunMetric.OUTCOME_FAILED_ARCADE,
                    snapshot = snap,
                    javaModernProof = proof,
                )
            }
            return HardGateOutcome(
                passed = true,
                message = "Maven PASS + Downstream PASS + ARCADE ZERO-REGRESSION + JAVA MODERN PROOF (target ${proof.targetSignalsBefore}->${proof.targetSignalsAfter}, module ${proof.moduleSignalsBefore}->${proof.moduleSignalsAfter}, roi ${proof.moduleRoiBefore}->${proof.moduleRoiAfter}, benchLines=${benchLines.size}, cycles ${request.baselineSnapshot.totalCycles}->${snap.totalCycles}, high ${request.baselineSnapshot.totalHighSmells}->${snap.totalHighSmells}, total ${request.baselineSnapshot.totalSmells}->${snap.totalSmells}, files=${diff.changedFiles.size}, lines=${diff.totalChangedLines})",
                snapshot = snap,
                javaModernProof = proof,
            )
        }

        return HardGateOutcome(
            passed = true,
            message = "Maven PASS + ARCADE IMPROVED (cycles ${request.baselineSnapshot.totalCycles}->${snap.totalCycles}, high ${request.baselineSnapshot.totalHighSmells}->${snap.totalHighSmells}, total ${request.baselineSnapshot.totalSmells}->${snap.totalSmells}, files=${diff.changedFiles.size}, lines=${diff.totalChangedLines})",
            snapshot = snap,
        )
    }

    private fun arcadeCriterionMet(
        goal: OptimizerGoal,
        baseline: ArcadeRepoSnapshot,
        candidate: ArcadeRepoSnapshot,
    ): Boolean = when (goal) {
        OptimizerGoal.ARCADE -> CodingWorkspaceTools.isStrictArcadeImprovement(baseline, candidate)
        OptimizerGoal.PERFORMANCE, OptimizerGoal.JAVA_MODERNIZE -> CodingWorkspaceTools.isArcadeZeroRegression(baseline, candidate)
    }

    /**
     * Self-Improvement Reflector: distills 1 concise, generalizable engineering lesson from the
     * completed run so future runs avoid repeating the same mistake or reuse winning patterns.
     */
    private fun distillSelfImprovementLesson(
        metric: HarnessRunMetric,
        turnLog: List<String>,
        historyTail: List<String>,
    ): Pair<String?, String> {
        if (metric.outcome == HarnessRunMetric.OUTCOME_FAILED_LLM || metric.turnsUsed == 0) {
            return null to "general"
        }
        return try {
            val sys = """
                You are a concise engineering harness reflector.
                Given the trace of an autonomous Kotlin/ARCADE refactoring run, distill AT MOST ONE short, reusable rule (<= 180 chars)
                that helps future runs succeed faster (e.g., Kotlin typealias vs Java callers, ARCADE edge direction, Spotless, Maven testing).
                If there is no genuinely new, actionable lesson, return {"rule": "", "category": "none"}.
                Return ONLY raw JSON: {"rule": "...", "category": "arcade|kotlin|maven|strategy|none"}.
            """.trimIndent()
            val user = buildString {
                appendLine("Outcome: ${metric.outcome} | failureCategory: ${metric.failureCategory}")
                appendLine("Module: ${metric.module} | Task: ${metric.taskId} (${metric.taskType})")
                appendLine("Turns: ${metric.turnsUsed} | CompileFailures: ${metric.compileFailures} | SpotlessFailures: ${metric.spotlessFailures}")
                appendLine("ARCADE: cycles ${metric.cyclesBefore}->${metric.cyclesAfter}, high ${metric.highSmellsBefore}->${metric.highSmellsAfter}, total ${metric.smellsBefore}->${metric.smellsAfter}")
                appendLine("\nTurn summary:")
                turnLog.takeLast(10).forEach { appendLine("- $it") }
                if (historyTail.isNotEmpty()) {
                    appendLine("\nFinal observations:")
                    appendLine(historyTail.joinToString("\n").take(2500))
                }
            }
            val resp = reflectorLlm.complete(
                LlmCompletionRequest(
                    systemPrompt = sys,
                    userPrompt = user,
                    maxOutputTokens = 256,
                    temperature = 0.0,
                    reasoningEffort = "low",
                ),
            )
            val node = parseActionJson(resp.text) ?: return null to "general"
            val rule = node.path("rule").asString("").trim().takeIf { it.length >= 15 }
            val cat = node.path("category").asString("general").trim().lowercase()
            if (cat == "none") null to "none" else rule to cat
        } catch (_: Exception) {
            null to "general"
        }
    }

    internal fun buildTurnPrompt(
        taskHeader: String,
        history: List<String>,
        turn: Int,
        maxTurns: Int,
        editsAppliedSoFar: Int,
        maxFiles: Int = OptimizationRunRequest.maxFilesForTask("high_smell"),
        hasCodeGraph: Boolean = false,
    ): String = renderTurnPrompt(
        taskHeader = taskHeader,
        history = history,
        turn = turn,
        maxTurns = maxTurns,
        editsAppliedSoFar = editsAppliedSoFar,
        maxFiles = maxFiles,
        hasCodeGraph = hasCodeGraph,
    )

    internal data class PendingReadCommit(
        val partIndex: Int,
        val cacheKey: String,
        val turn: Int,
        val hash: String,
    )

    internal data class EpochCompactionOutcome(
        val compacted: Boolean,
        val epochNumber: Int,
        val compactedEntriesCount: Int,
        val charsSaved: Int,
        val startTurn: Int = 0,
        val endTurn: Int = 0,
        val checkpointEntry: String? = null,
    )

    internal object EpochHistoryCompactor {
        const val CHECKPOINT_HEADER_PREFIX = "### [Compacted Epoch #"
        private const val MAX_SUMMARY_FILES = 24
        private const val MAX_SUMMARY_EDITS = 24
        private const val MAX_SUMMARY_CHECKS = 12

        private val checkpointHeaderRegex = Regex("""^### \[Compacted Epoch #(\d+): Turns (\d+)\.\.(\d+)]""")
        private val turnHeaderRegex = Regex("""^### Turn (\d+)\b""")
        private val fileReadHeaderRegex = Regex("""^FILE:\s+([^\s(]+)""", RegexOption.MULTILINE)
        private val cacheRefRegex = Regex("""\[cache-ref:\s+(\S+)\s+unchanged since Turn\b""")
        private val updatedEditRegex = Regex("""OK:\s+Updated\s+'([^']+)'""")
        private val createdEditRegex = Regex("""OK:\s+Created\s+'([^']+)'""")
        private val deletedEditRegex = Regex("""OK:\s+Deleted\s+'([^']+)'""")
        private val revertedEditRegex = Regex("""OK:\s+(?:Reverted tracked file|Removed untracked file)\s+'([^']+)'""")
        private val movedEditRegex = Regex("""OK:\s+Moved\s+'([^']+)'\s+->\s+'([^']+)'""")
        private val checkResultRegex = Regex("""\[(run_maven|run_arcade|run_spotless_apply)\s*->\s*(OK|FAIL)]""")
        private val finishRejectedRegex = Regex("""\[finish\s*->\s*REJECTED by Hard Gate]""")

        fun isEpochCheckpoint(entry: String): Boolean = entry.startsWith(CHECKPOINT_HEADER_PREFIX)

        fun totalHistoryChars(history: List<String>): Int = history.sumOf { it.length }

        fun compactIfNeeded(
            history: MutableList<String>,
            policy: ContextCompactionPolicy = ContextCompactionPolicy(),
            currentEpoch: Int = 0,
        ): EpochCompactionOutcome {
            if (!policy.enabled) {
                return EpochCompactionOutcome(false, currentEpoch, 0, 0)
            }
            if (history.size <= policy.keepRecentTurns) {
                return EpochCompactionOutcome(false, currentEpoch, 0, 0)
            }
            if (totalHistoryChars(history) <= policy.maxHistoryChars) {
                return EpochCompactionOutcome(false, currentEpoch, 0, 0)
            }

            val splitIndex = history.size - policy.keepRecentTurns
            val prefix = history.subList(0, splitIndex).toList()
            val uncompactedTurns = prefix.count { !isEpochCheckpoint(it) }
            if (uncompactedTurns == 0) {
                return EpochCompactionOutcome(false, currentEpoch, 0, 0)
            }

            val recentTail = history.subList(splitIndex, history.size).toList()
            val nextEpoch = currentEpoch + 1
            val (startTurn, endTurn) = resolveTurnRange(prefix)
            val prefixChars = prefix.sumOf { it.length }
            val checkpoint = buildCheckpointEntry(
                prefix = prefix,
                epochNumber = nextEpoch,
                startTurn = startTurn,
                endTurn = endTurn,
                maxHistoryChars = policy.maxHistoryChars,
                prefixChars = prefixChars,
            )
            if (checkpoint.length >= prefixChars) {
                return EpochCompactionOutcome(false, currentEpoch, 0, 0)
            }

            history.clear()
            history.add(checkpoint)
            history.addAll(recentTail)
            return EpochCompactionOutcome(
                compacted = true,
                epochNumber = nextEpoch,
                compactedEntriesCount = uncompactedTurns,
                charsSaved = (prefixChars - checkpoint.length).coerceAtLeast(0),
                startTurn = startTurn,
                endTurn = endTurn,
                checkpointEntry = checkpoint,
            )
        }

        private fun resolveTurnRange(prefix: List<String>): Pair<Int, Int> {
            var minTurn = Int.MAX_VALUE
            var maxTurn = Int.MIN_VALUE
            for (entry in prefix) {
                val cpMatch = checkpointHeaderRegex.find(entry)
                if (cpMatch != null) {
                    val s = cpMatch.groupValues[2].toIntOrNull()
                    val e = cpMatch.groupValues[3].toIntOrNull()
                    if (s != null) minTurn = minOf(minTurn, s)
                    if (e != null) maxTurn = maxOf(maxTurn, e)
                    continue
                }
                val turnMatch = turnHeaderRegex.find(entry)
                val t = turnMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (t != null) {
                    minTurn = minOf(minTurn, t)
                    maxTurn = maxOf(maxTurn, t)
                }
            }
            if (minTurn == Int.MAX_VALUE || maxTurn == Int.MIN_VALUE) {
                return 1 to prefix.size.coerceAtLeast(1)
            }
            return minTurn to maxTurn
        }

        private fun buildCheckpointEntry(
            prefix: List<String>,
            epochNumber: Int,
            startTurn: Int,
            endTurn: Int,
            maxHistoryChars: Int,
            prefixChars: Int,
        ): String {
            val filesRead = linkedSetOf<String>()
            val editsApplied = linkedSetOf<String>()
            val checks = linkedSetOf<String>()

            for (entry in prefix) {
                if (isEpochCheckpoint(entry)) {
                    mergeCheckpointBullets(entry, filesRead, editsApplied, checks)
                    continue
                }
                val turnNum = turnHeaderRegex.find(entry)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val turnTag = turnNum?.let { "T$it:" }.orEmpty()

                fileReadHeaderRegex.findAll(entry).forEach { m -> filesRead += m.groupValues[1] }
                cacheRefRegex.findAll(entry).forEach { m -> filesRead += m.groupValues[1] }

                updatedEditRegex.findAll(entry).forEach { m -> editsApplied += "edit:${m.groupValues[1]}" }
                createdEditRegex.findAll(entry).forEach { m -> editsApplied += "create:${m.groupValues[1]}" }
                deletedEditRegex.findAll(entry).forEach { m -> editsApplied += "delete:${m.groupValues[1]}" }
                revertedEditRegex.findAll(entry).forEach { m -> editsApplied += "revert:${m.groupValues[1]}" }
                movedEditRegex.findAll(entry).forEach { m -> editsApplied += "move:${m.groupValues[1]}->${m.groupValues[2]}" }

                checkResultRegex.findAll(entry).forEach { m ->
                    checks += "$turnTag${m.groupValues[1]}=${m.groupValues[2]}"
                }
                if (finishRejectedRegex.containsMatchIn(entry)) {
                    checks += "${turnTag}finish=REJECTED"
                }
            }

            val raw = buildString {
                appendLine("### [Compacted Epoch #$epochNumber: Turns $startTurn..$endTurn]")
                appendLine("- Files read: ${formatBoundedItems(filesRead, MAX_SUMMARY_FILES)}")
                appendLine("- Edits applied: ${formatBoundedItems(editsApplied, MAX_SUMMARY_EDITS)}")
                append("- Checks: ${formatBoundedItems(checks, MAX_SUMMARY_CHECKS)}")
            }
            val budgetCap = minOf(MAX_HISTORY_ENTRY_CHARS, (maxHistoryChars / 2).coerceAtLeast(240))
            val maxAllowed = minOf(budgetCap, (prefixChars - 1).coerceAtLeast(80))
            return capHistoryEntry(raw, maxAllowed)
        }

        private fun mergeCheckpointBullets(
            checkpoint: String,
            filesRead: MutableSet<String>,
            editsApplied: MutableSet<String>,
            checks: MutableSet<String>,
        ) {
            for (line in checkpoint.lineSequence()) {
                when {
                    line.startsWith("- Files read:") -> parseBulletItems(line.removePrefix("- Files read:"), filesRead)
                    line.startsWith("- Edits applied:") -> parseBulletItems(line.removePrefix("- Edits applied:"), editsApplied)
                    line.startsWith("- Checks:") -> parseBulletItems(line.removePrefix("- Checks:"), checks)
                }
            }
        }

        private fun parseBulletItems(rawList: String, target: MutableSet<String>) {
            val cleaned = rawList.trim().replace(Regex("""\s*\(\+\d+\s+more\)$"""), "")
            if (cleaned.isEmpty() || cleaned == "none") return
            for (item in cleaned.split(", ")) {
                val trimmed = item.trim()
                if (trimmed.isNotEmpty() && trimmed != "none") {
                    target += trimmed
                }
            }
        }

        private fun formatBoundedItems(items: Set<String>, limit: Int): String {
            if (items.isEmpty()) return "none"
            // Keep the newest facts: in chronological insertion order the latest entries are
            // the most useful when the planner resumes after an epoch compaction.
            val extra = (items.size - limit).coerceAtLeast(0)
            val shown = items.drop(extra).joinToString(", ")
            return if (extra > 0) "$shown (+$extra more)" else shown
        }
    }

    companion object {
        internal const val MAX_HISTORY_ENTRY_CHARS = 10_000
        private const val TRUNCATION_SUFFIX = "\n...[entry truncated]"

        /**
         * Formats an LLM failure for [HarnessRunMetric.failureCategory] without losing the
         * last-resort provider at the tail of a multi-provider fallback error. The result stays
         * within [InstructionRegistry.MAX_FAILURE_CATEGORY_CHARS], matching the persisted schema.
         */
        internal fun formatLlmFailureCategory(error: Throwable): String {
            val prefix = "llm_error:"
            val raw = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
            return prefix + Redactor.excerptHeadTail(raw, InstructionRegistry.MAX_FAILURE_CATEGORY_CHARS - prefix.length)
        }

        internal fun compactHistoryEpochIfNeeded(
            history: MutableList<String>,
            policy: ContextCompactionPolicy = ContextCompactionPolicy(),
            currentEpoch: Int = 0,
        ): EpochCompactionOutcome = EpochHistoryCompactor.compactIfNeeded(
            history = history,
            policy = policy,
            currentEpoch = currentEpoch,
        )

        internal fun evaluatePerfProofGate(
            beforeHotspots: PerformanceHotspotSummary,
            afterHotspots: PerformanceHotspotSummary,
            targetPackages: Set<String>,
            touchedTests: Boolean,
            benchLines: List<String> = emptyList(),
        ): Pair<PerfProofReport, Pair<String, String>?> {
            val proof = PerfProofReport(
                moduleHotspotsBefore = beforeHotspots.totalCount,
                moduleHotspotsAfter = afterHotspots.totalCount,
                moduleRoiBefore = beforeHotspots.roiScore,
                moduleRoiAfter = afterHotspots.roiScore,
                targetHotspotsBefore = beforeHotspots.countForPackages(targetPackages),
                targetHotspotsAfter = afterHotspots.countForPackages(targetPackages),
                targetRoiBefore = beforeHotspots.roiScoreForPackages(targetPackages),
                targetRoiAfter = afterHotspots.roiScoreForPackages(targetPackages),
                targetByCategoryBefore = beforeHotspots.countsByCategoryForPackages(targetPackages),
                targetByCategoryAfter = afterHotspots.countsByCategoryForPackages(targetPackages),
                testsUpdated = touchedTests,
                benchLines = benchLines,
            )
            val targetReduced = proof.targetHotspotsAfter < proof.targetHotspotsBefore
            val moduleRoiReduced = proof.moduleRoiAfter < proof.moduleRoiBefore
            val noModuleRegression = proof.moduleHotspotsAfter <= proof.moduleHotspotsBefore
            if (!targetReduced || !moduleRoiReduced || !noModuleRegression) {
                return proof to (
                    "perf_no_hotspot_reduction" to
                        "Performance Proof Gate FAILED: must strictly reduce target package hotspots and module ROI with zero new hotspots (target ${proof.targetHotspotsBefore}->${proof.targetHotspotsAfter}, module ${proof.moduleHotspotsBefore}->${proof.moduleHotspotsAfter}, roi ${proof.moduleRoiBefore}->${proof.moduleRoiAfter})."
                    )
            }
            if (!touchedTests) {
                return proof to (
                    "perf_missing_verification_test" to
                        "Performance Proof Gate FAILED: add or update a deterministic verification/benchmark test under src/test/ covering the optimized hot path."
                    )
            }
            return proof to null
        }

        internal fun evaluateJavaModernProofGate(
            beforeSignals: JavaModernSignalSummary,
            afterSignals: JavaModernSignalSummary,
            targetPackages: Set<String>,
            touchedTests: Boolean,
            repoJavaBaseline: String = "",
            benchLines: List<String> = emptyList(),
        ): Pair<JavaModernProofReport, Pair<String, String>?> {
            val proof = JavaModernProofReport(
                moduleSignalsBefore = beforeSignals.totalCount,
                moduleSignalsAfter = afterSignals.totalCount,
                moduleRoiBefore = beforeSignals.roiScore,
                moduleRoiAfter = afterSignals.roiScore,
                targetSignalsBefore = beforeSignals.countForPackages(targetPackages),
                targetSignalsAfter = afterSignals.countForPackages(targetPackages),
                targetRoiBefore = beforeSignals.roiScoreForPackages(targetPackages),
                targetRoiAfter = afterSignals.roiScoreForPackages(targetPackages),
                targetByCategoryBefore = beforeSignals.countsByCategoryForPackages(targetPackages),
                targetByCategoryAfter = afterSignals.countsByCategoryForPackages(targetPackages),
                testsUpdated = touchedTests,
                repoJavaBaseline = repoJavaBaseline,
                benchLines = benchLines,
            )
            val targetReduced = proof.targetSignalsAfter < proof.targetSignalsBefore
            val moduleRoiReduced = proof.moduleRoiAfter < proof.moduleRoiBefore
            val noModuleRegression = proof.moduleSignalsAfter <= proof.moduleSignalsBefore
            if (!targetReduced || !moduleRoiReduced || !noModuleRegression) {
                return proof to (
                    "java_modern_no_signal_reduction" to
                        "Java Modernization Proof Gate FAILED: must strictly reduce target package signals and module ROI with zero new signals (target ${proof.targetSignalsBefore}->${proof.targetSignalsAfter}, module ${proof.moduleSignalsBefore}->${proof.moduleSignalsAfter}, roi ${proof.moduleRoiBefore}->${proof.moduleRoiAfter})."
                    )
            }
            if (!touchedTests) {
                return proof to (
                    "java_modern_missing_verification_test" to
                        "Java Modernization Proof Gate FAILED: add or update a deterministic verification test under src/test/ covering the modernized path."
                    )
            }
            return proof to null
        }

        internal fun capHistoryEntry(
            rawEntry: String,
            maxChars: Int = MAX_HISTORY_ENTRY_CHARS,
        ): String =
            if (rawEntry.length <= maxChars) {
                rawEntry
            } else {
                rawEntry.take((maxChars - TRUNCATION_SUFFIX.length).coerceAtLeast(0)) + TRUNCATION_SUFFIX
            }

        /**
         * Builds and caps a turn history entry while committing to [readCache] ONLY those
         * `read_file` observations whose full text survived intact before truncation.
         * Prevents truncated Turn-1 batched reads from poisoning `readCache` with false
         * `[cache-ref: ... unchanged since Turn N]` stubs on Turn 2.
         */
        internal fun finalizeTurnHistoryEntry(
            header: String,
            obsParts: List<String>,
            readCache: MutableMap<String, Pair<Int, String>>,
            pendingReadCommits: List<PendingReadCommit>,
            maxChars: Int = MAX_HISTORY_ENTRY_CHARS,
        ): String {
            val rawEntry = header + obsParts.joinToString("\n\n")
            val capped = capHistoryEntry(rawEntry, maxChars)
            val retainedLen = if (rawEntry.length <= maxChars) {
                rawEntry.length
            } else {
                (maxChars - TRUNCATION_SUFFIX.length).coerceAtLeast(0)
            }
            if (pendingReadCommits.isNotEmpty()) {
                val partEndOffsets = IntArray(obsParts.size)
                var offset = header.length
                for (i in obsParts.indices) {
                    if (i > 0) offset += 2
                    offset += obsParts[i].length
                    partEndOffsets[i] = offset
                }
                for (commit in pendingReadCommits) {
                    if (commit.partIndex in partEndOffsets.indices && partEndOffsets[commit.partIndex] <= retainedLen) {
                        readCache[commit.cacheKey] = commit.turn to commit.hash
                    }
                }
            }
            return capped
        }

        internal val FILE_MUTATING_TOOLS: Set<String> = setOf("edit_file", "create_file", "delete_file", "move_file", "revert_file")

        internal fun sha256Hex(text: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(java.nio.charset.StandardCharsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        internal fun deduplicateReadObservation(
            readCache: MutableMap<String, Pair<Int, String>>,
            cacheKey: String,
            relPath: String,
            turn: Int,
            content: String,
        ): String {
            val hash = sha256Hex(content)
            val prev = readCache[cacheKey]
            if (prev != null && prev.second == hash) {
                return "[cache-ref: $relPath unchanged since Turn ${prev.first}]"
            }
            readCache[cacheKey] = turn to hash
            return content
        }

        internal fun invalidateReadCache(readCache: MutableMap<String, Pair<Int, String>>, paths: List<String>) {
            val prefixes = paths.filter { it.isNotBlank() }.map { "$it:" }
            if (prefixes.isEmpty()) return
            readCache.keys.removeIf { key -> prefixes.any { key.startsWith(it) } }
        }

        /**
         * KV-cache-stable turn prompt builder targeting >= 95% DeepSeek prefix cache hits:
         * 1. Static prefix (`taskHeader` + codegraph sidecar + JSON output contract) is 100% byte-identical across ALL turns.
         * 2. History header is constant (`## Execution History`) — never embeds `history.size`.
         * 3. History entries are strictly append-only (capped once at append time, never retroactively truncated).
         * 4. Dynamic tail is an ultra-compact 1-line cursor (+ conditional flags only when triggered).
         */
        internal fun renderTurnPrompt(
            taskHeader: String,
            history: List<String>,
            turn: Int,
            maxTurns: Int,
            editsAppliedSoFar: Int,
            maxFiles: Int = OptimizationRunRequest.maxFilesForTask("high_smell"),
            hasCodeGraph: Boolean = false,
        ): String = buildString {
            appendLine(taskHeader)
            if (hasCodeGraph) {
                appendLine()
                appendLine("### Codegraph Sidecar ALREADY INDEXED — USE IT FIRST (`rul-sqlite`)")
                appendLine("Turn 1 MUST include at least one codegraph action before any `read_file`:")
                appendLine("- `graph_blast_radius` (query, k=5, hops=2)")
                appendLine("- `graph_lookup` (name, exact=false)")
                appendLine("- `semantic_search` (query, k=8)")
                appendLine("These return affected symbols, fan-in hubs and related files in milliseconds; then read only the files they point to.")
            }
            appendLine()
            appendLine("Return strictly ONE raw JSON object: {\"thought\": \"...\", \"actions\": [{\"tool\": \"...\", \"args\": {...}}]} (1..10 actions per turn).")
            if (history.isNotEmpty()) {
                appendLine()
                appendLine("## Execution History")
                history.forEach { entry ->
                    appendLine(entry)
                }
            }
            appendLine()
            append("Turn $turn/$maxTurns | edits=$editsAppliedSoFar/$maxFiles")
            if (hasCodeGraph && turn == 1) {
                append(" | FIRST_TURN: start with graph_blast_radius")
            }
            if (editsAppliedSoFar > maxFiles) {
                append(" | BUDGET_EXCEEDED: revert non-essential files to <=$maxFiles")
            }
            if (turn >= 4 && editsAppliedSoFar == 0) {
                append(" | EDIT_NOW: 0 edits so far")
            }
            if (turn >= maxTurns - 2) {
                append(" | URGENT: run spotless/maven/arcade & finish")
            }
            appendLine()
        }
    }

    private fun extractActionItems(actionNode: JsonNode): List<Pair<String, JsonNode>> {
        val out = mutableListOf<Pair<String, JsonNode>>()
        val actionsArr = actionNode.path("actions")
        if (actionsArr.isArray) {
            for (item in actionsArr) {
                val t = item.path("tool").asString("").trim().lowercase()
                if (t.isNotEmpty()) {
                    out += t to item.path("args")
                }
            }
        }
        if (out.isEmpty()) {
            val singleTool = actionNode.path("tool").asString("").trim().lowercase()
            if (singleTool.isNotEmpty()) {
                out += singleTool to actionNode.path("args")
            }
        }
        return out
    }

    private fun arcadeSmellTypesSignature(snap: ArcadeRepoSnapshot, targetModule: String): String {
        val smells = snap.moduleMetrics(targetModule)?.smells?.takeIf { it.isNotEmpty() }
            ?: snap.modules.flatMap { it.smells }
        return smells.map { "${it.severity.lowercase()}:${it.smellType.lowercase()}" }
            .sorted()
            .joinToString(",")
    }

    private fun arcadeStateSignature(snap: ArcadeRepoSnapshot, targetModule: String): String {
        val mod = snap.moduleMetrics(targetModule)
        val c = mod?.cycleCount ?: snap.totalCycles
        val h = mod?.highSmellCount ?: snap.totalHighSmells
        val t = mod?.totalSmellCount ?: snap.totalSmells
        return "c=$c|h=$h|t=$t|types=${arcadeSmellTypesSignature(snap, targetModule)}"
    }

    private fun compactObservation(toolName: String, raw: String): String {
        val cap = when (toolName) {
            "read_file" -> 16_000
            "search_code" -> 6_000
            "run_maven" -> 6_000
            "inspect_package_entities" -> 4_000
            "run_arcade" -> 3_200
            else -> 2_400
        }
        return if (raw.length <= cap) raw else raw.take(cap) + "\n... (truncated ${raw.length - cap} chars)"
    }

    internal fun parseActionJson(raw: String): JsonNode? {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val node = mapper.readTree(cleaned.substring(start, end + 1))
            if (node.isObject) node else null
        } catch (_: Exception) {
            null
        }
    }
}
