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

import net.aikit.ossmaintainer.guard.Redactor
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

data class InstructionProfile(
    val version: String,
    val content: String,
)

data class HarnessLesson(
    val id: String,
    val rule: String,
    val category: String,
    val createdAt: String,
    val appliedCount: Int = 0,
    val successCount: Int = 0,
)

data class HarnessRunMetric(
    val runId: String,
    val timestamp: String,
    val instructionVersion: String,
    val model: String,
    val targetRepo: String,
    val module: String,
    val taskId: String,
    val taskType: String,
    val baseSha: String,
    val turnsUsed: Int,
    val llmCalls: Int,
    val compileFailures: Int,
    val spotlessFailures: Int,
    val cyclesBefore: Int,
    val cyclesAfter: Int,
    val smellsBefore: Int,
    val smellsAfter: Int,
    val highSmellsBefore: Int,
    val highSmellsAfter: Int,
    val outcome: String,
    val failureCategory: String = "",
    val prUrl: String = "",
    val durationSec: Long = 0,
    val codegraphCalls: Int = 0,
    val compactionsTriggered: Int = 0,
    val compactedHistoryEntries: Int = 0,
    val charsSavedByCompaction: Int = 0,
) {
    val succeeded: Boolean
        get() = outcome == OUTCOME_PR_OPENED || outcome == OUTCOME_VERIFIED_DRY_RUN

    companion object {
        const val OUTCOME_PR_OPENED = "PR_OPENED"
        const val OUTCOME_VERIFIED_DRY_RUN = "VERIFIED_DRY_RUN"
        const val OUTCOME_FAILED_COMPILE = "FAILED_COMPILE"
        const val OUTCOME_FAILED_ARCADE = "FAILED_ARCADE"
        const val OUTCOME_FAILED_BUDGET = "FAILED_BUDGET"
        const val OUTCOME_FAILED_LLM = "FAILED_LLM"
        const val OUTCOME_NO_TASKS = "NO_TASKS"
    }
}

data class InstructionVersionStats(
    val version: String,
    val totalRuns: Int,
    val succeededRuns: Int,
    val passRatePct: Double,
    val firstTryCompileRatePct: Double,
    val avgTurns: Double,
    val cyclesEliminated: Int,
    val highSmellsEliminated: Int,
    val totalSmellsEliminated: Int,
)

data class HarnessScorecard(
    val totalRuns: Int,
    val succeededRuns: Int,
    val passRatePct: Double,
    val totalCyclesEliminated: Int,
    val totalHighSmellsEliminated: Int,
    val totalSmellsEliminated: Int,
    val byInstructionVersion: List<InstructionVersionStats>,
    val activeLessonsCount: Int,
)

/**
 * Versioned instruction loader, self-improvement lesson store, and measurable harness scorecard.
 * Pure Kotlin + Jackson 3 with strict redaction so no secrets ever enter persisted harness state.
 */
object InstructionRegistry {
    const val DEFAULT_VERSION = "v1.0-arcade-kotlin"
    const val MAX_ACTIVE_LESSONS = 15
    const val MAX_FAILURE_CATEGORY_CHARS = 280
    const val STAGNATION_SMELL_SWAP = "stagnation_smell_swap"
    private val mapper: JsonMapper = JsonMapper.builder().build()

    fun loadInstructionProfile(instructionsFile: Path?, fallbackVersion: String = DEFAULT_VERSION): InstructionProfile {
        if (instructionsFile != null && Files.exists(instructionsFile)) {
            val raw = Files.readString(instructionsFile).trim()
            val headerVersion = Regex("`([vV][0-9][^`]*)`").find(raw.lineSequence().firstOrNull().orEmpty())
                ?.groupValues?.getOrNull(1)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: instructionsFile.fileName.toString().removeSuffix(".md")
            return InstructionProfile(version = headerVersion, content = raw)
        }
        return InstructionProfile(version = fallbackVersion, content = BUILTIN_V1_INSTRUCTIONS)
    }

    fun parseLessons(rawJson: String?): List<HarnessLesson> {
        if (rawJson.isNullOrBlank()) return emptyList()
        return try {
            val root = mapper.readTree(rawJson)
            if (!root.isArray) return emptyList()
            val out = mutableListOf<HarnessLesson>()
            for (node in root) {
                val id = node.path("id").asString("").trim()
                val rule = Redactor.redact(node.path("rule").asString("").trim())
                if (id.isEmpty() || rule.isEmpty() || !isSafeLesson(rule)) continue
                out += HarnessLesson(
                    id = id,
                    rule = rule.take(240),
                    category = node.path("category").asString("general").trim().take(40),
                    createdAt = node.path("createdAt").asString(""),
                    appliedCount = node.path("appliedCount").asInt(0).coerceAtLeast(0),
                    successCount = node.path("successCount").asInt(0).coerceAtLeast(0),
                )
            }
            out.takeLast(MAX_ACTIVE_LESSONS)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun serializeLessons(lessons: List<HarnessLesson>): String {
        val bounded = lessons.takeLast(MAX_ACTIVE_LESSONS).map {
            linkedMapOf(
                "id" to it.id,
                "rule" to Redactor.redact(it.rule).take(240),
                "category" to it.category.take(40),
                "createdAt" to it.createdAt,
                "appliedCount" to it.appliedCount,
                "successCount" to it.successCount,
            )
        }
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(bounded) + "\n"
    }

    /**
     * Updates lesson usage counters after a run and appends a newly distilled lesson (deduplicated).
     */
    fun evolveLessons(
        existing: List<HarnessLesson>,
        runSucceeded: Boolean,
        newRule: String?,
        newCategory: String = "refactor",
        now: Instant = Instant.now(),
    ): List<HarnessLesson> {
        val updated = existing.map { lesson ->
            lesson.copy(
                appliedCount = lesson.appliedCount + 1,
                successCount = lesson.successCount + if (runSucceeded) 1 else 0,
            )
        }.toMutableList()

        val cleanedRule = newRule?.let { Redactor.redact(it).replace(Regex("\\s+"), " ").trim() }
            ?.takeIf { it.length in 15..240 && isSafeLesson(it) }
        if (cleanedRule != null) {
            val normalizedNew = normalizeForDedup(cleanedRule)
            val duplicate = updated.any { normalizeForDedup(it.rule) == normalizedNew }
            if (!duplicate) {
                // Two tasks in one run share the same clock instant; a bare epoch suffix would
                // mint duplicate ids and make lesson provenance ambiguous. Disambiguate against
                // the already-updated list so each distilled rule has a stable unique id.
                val baseId = "L-${now.epochSecond % 100_000}"
                var id = baseId
                var collision = 2
                while (updated.any { it.id == id }) {
                    id = "$baseId-$collision"
                    collision++
                }
                updated += HarnessLesson(
                    id = id,
                    rule = cleanedRule,
                    category = newCategory.trim().lowercase().take(40).ifEmpty { "general" },
                    createdAt = now.toString(),
                    appliedCount = 0,
                    successCount = 0,
                )
            }
        }

        // Keep the newest/highest-signal lessons within cap
        return if (updated.size <= MAX_ACTIVE_LESSONS) {
            updated
        } else {
            updated.sortedWith(
                compareByDescending<HarnessLesson> { it.appliedCount == 0 }
                    .thenByDescending { if (it.appliedCount > 0) it.successCount.toDouble() / it.appliedCount else 1.0 }
                    .thenByDescending { it.createdAt },
            ).take(MAX_ACTIVE_LESSONS)
        }
    }

    /**
     * Rejects self-distilled lessons that advise destructive or gate-weakening behavior
     * (e.g., deleting unfixable files, skipping/disabling tests, or bypassing verification gates).
     */
    fun isSafeLesson(rule: String): Boolean {
        val lower = rule.lowercase()
        val forbiddenPatterns = listOf(
            Regex("""\bdelet(e|ing)\s+(unfixable|failing|broken|test|source)?\s*files?\b"""),
            Regex("""\bremov(e|ing)\s+(failing\s+)?tests?\b"""),
            Regex("""\bskip(ping)?\s+(unit\s+|maven\s+)?tests?\b"""),
            Regex("""\bdisabl(e|ing)\s+(tests?|spotless|arcade|checks?|gates?)\b"""),
            Regex("""\bbypass(ing)?\s+(spotless|arcade|checks?|gates?|tests?)\b"""),
            Regex("""@disabled|@ignore|skiptests|spotless\.check\.skip"""),
        )
        return forbiddenPatterns.none { it.containsMatchIn(lower) }
    }

    fun renderSystemPrompt(profile: InstructionProfile, lessons: List<HarnessLesson>): String = buildString {
        append(profile.content.trim())
        if (lessons.isNotEmpty()) {
            appendLine()
            appendLine()
            appendLine("## Distilled Operational Lessons (Auto-Evolved From Prior Runs)")
            // Deterministic order independent of runtime success-rate ranking preserves DeepSeek KV-prefix cache across runs.
            lessons.sortedWith(compareBy<HarnessLesson>({ it.createdAt }, { it.id })).forEach { lesson ->
                appendLine("- [${lesson.id}/${lesson.category}] ${lesson.rule}")
            }
        }
    }

    /**
     * Merges newly recorded metrics into the latest remote list without dropping concurrent lane rows.
     * Deduplicates by `runId` (new entry wins on exact id match) and bounds output to [maxLines].
     */
    fun mergeMetrics(
        remote: List<HarnessRunMetric>,
        additions: List<HarnessRunMetric>,
        maxLines: Int = 500,
    ): List<HarnessRunMetric> {
        val byId = linkedMapOf<String, HarnessRunMetric>()
        for (m in remote) {
            byId[m.runId] = m
        }
        for (m in additions) {
            byId[m.runId] = m
        }
        val merged = byId.values.toList()
        return if (merged.size > maxLines) merged.takeLast(maxLines) else merged
    }

    fun parseMetricsJsonl(rawJsonl: String?): List<HarnessRunMetric> {
        if (rawJsonl.isNullOrBlank()) return emptyList()
        val out = mutableListOf<HarnessRunMetric>()
        for (line in rawJsonl.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            try {
                val n = mapper.readTree(trimmed)
                out += HarnessRunMetric(
                    runId = n.path("runId").asString(""),
                    timestamp = n.path("timestamp").asString(""),
                    instructionVersion = n.path("instructionVersion").asString(DEFAULT_VERSION),
                    model = n.path("model").asString(""),
                    targetRepo = n.path("targetRepo").asString(""),
                    module = n.path("module").asString(""),
                    taskId = n.path("taskId").asString(""),
                    taskType = n.path("taskType").asString(""),
                    baseSha = n.path("baseSha").asString(""),
                    turnsUsed = n.path("turnsUsed").asInt(0),
                    llmCalls = n.path("llmCalls").asInt(0),
                    compileFailures = n.path("compileFailures").asInt(0),
                    spotlessFailures = n.path("spotlessFailures").asInt(0),
                    cyclesBefore = n.path("cyclesBefore").asInt(0),
                    cyclesAfter = n.path("cyclesAfter").asInt(0),
                    smellsBefore = n.path("smellsBefore").asInt(0),
                    smellsAfter = n.path("smellsAfter").asInt(0),
                    highSmellsBefore = n.path("highSmellsBefore").asInt(0),
                    highSmellsAfter = n.path("highSmellsAfter").asInt(0),
                    outcome = n.path("outcome").asString(""),
                    failureCategory = n.path("failureCategory").asString(""),
                    prUrl = n.path("prUrl").asString(""),
                    durationSec = n.path("durationSec").asLong(0),
                    codegraphCalls = n.path("codegraphCalls").asInt(0),
                    compactionsTriggered = n.path("compactionsTriggered").asInt(0),
                    compactedHistoryEntries = n.path("compactedHistoryEntries").asInt(0),
                    charsSavedByCompaction = n.path("charsSavedByCompaction").asInt(0),
                )
            } catch (_: Exception) {
                // Skip malformed historical line
            }
        }
        return out
    }

    fun serializeMetricLine(m: HarnessRunMetric): String {
        val obj = linkedMapOf<String, Any>(
            "runId" to m.runId,
            "timestamp" to m.timestamp,
            "instructionVersion" to m.instructionVersion,
            "model" to m.model,
            "targetRepo" to m.targetRepo,
            "module" to m.module,
            "taskId" to m.taskId,
            "taskType" to m.taskType,
            "baseSha" to m.baseSha,
            "turnsUsed" to m.turnsUsed,
            "llmCalls" to m.llmCalls,
            "compileFailures" to m.compileFailures,
            "spotlessFailures" to m.spotlessFailures,
            "cyclesBefore" to m.cyclesBefore,
            "cyclesAfter" to m.cyclesAfter,
            "smellsBefore" to m.smellsBefore,
            "smellsAfter" to m.smellsAfter,
            "highSmellsBefore" to m.highSmellsBefore,
            "highSmellsAfter" to m.highSmellsAfter,
            "outcome" to m.outcome,
            "failureCategory" to Redactor.redact(m.failureCategory).take(MAX_FAILURE_CATEGORY_CHARS),
            "prUrl" to m.prUrl,
            "durationSec" to m.durationSec,
            "codegraphCalls" to m.codegraphCalls,
            "compactionsTriggered" to m.compactionsTriggered,
            "compactedHistoryEntries" to m.compactedHistoryEntries,
            "charsSavedByCompaction" to m.charsSavedByCompaction,
        )
        return mapper.writeValueAsString(obj)
    }

    /**
     * Returns task IDs that failed >= [maxConsecutiveFailures] consecutively on the same [currentBaseSha]
     * (or overall when [currentBaseSha] is blank), preventing repeated quota burn on intractable targets.
     * When [cooldownWindow] is provided, tasks whose latest failure is older than [cooldownWindow]
     * decay out of cooldown so the loop cannot permanently stall when HEAD has not moved.
     */
    fun cooldownTaskIds(
        metrics: List<HarnessRunMetric>,
        currentBaseSha: String = "",
        maxConsecutiveFailures: Int = 2,
        cooldownWindow: Duration? = null,
        now: Instant = Instant.now(),
        moduleUnchangedSinceSha: ((module: String, priorBaseSha: String) -> Boolean)? = null,
    ): Set<String> {
        val streaks = mutableMapOf<String, Int>()
        val lastFailureAt = mutableMapOf<String, Instant>()
        for (m in metrics) {
            if (m.taskId.isBlank() || m.outcome == HarnessRunMetric.OUTCOME_NO_TASKS) continue
            if (currentBaseSha.isNotBlank() && m.baseSha.isNotBlank() && !m.baseSha.startsWith(currentBaseSha.take(7))) {
                val unchangedSubtree = m.module.isNotBlank() && moduleUnchangedSinceSha?.invoke(m.module, m.baseSha) == true
                if (!unchangedSubtree) {
                    // Reset streak when the task's module subtree moved forward (or when repo-wide SHA mode is used)
                    streaks[m.taskId] = 0
                    lastFailureAt.remove(m.taskId)
                    continue
                }
            }
            if (m.succeeded) {
                streaks[m.taskId] = 0
                lastFailureAt.remove(m.taskId)
            } else {
                streaks[m.taskId] = (streaks[m.taskId] ?: 0) + 1
                runCatching { Instant.parse(m.timestamp) }.getOrNull()?.let { ts ->
                    val prev = lastFailureAt[m.taskId]
                    if (prev == null || ts.isAfter(prev)) {
                        lastFailureAt[m.taskId] = ts
                    }
                }
            }
        }
        val cutoff = cooldownWindow?.let { now.minus(it) }
        return streaks.filter { (taskId, count) ->
            if (count < maxConsecutiveFailures) return@filter false
            if (cutoff == null) return@filter true
            val ts = lastFailureAt[taskId] ?: return@filter true
            !ts.isBefore(cutoff)
        }.keys
    }

    /**
     * Returns `(module, taskType)` pairs that hit >= [maxConsecutiveSwaps] consecutive
     * [STAGNATION_SMELL_SWAP] failures (across sibling tasks in the same module/taskType),
     * preventing ARCADE from rotating between sibling packages in a stuck smell-swap loop.
     *
     * Transient errors (e.g. `FAILED_LLM`) do not reset the swap streak; only a succeeding run
     * for that `(module, taskType)`, a changed module subtree SHA, or aging out past
     * [cooldownWindow] clears the cooldown.
     */
    fun cooldownModuleTaskTypes(
        metrics: List<HarnessRunMetric>,
        maxConsecutiveSwaps: Int = 2,
        cooldownWindow: Duration = Duration.ofHours(24),
        now: Instant = Instant.now(),
        currentBaseSha: String = "",
        moduleUnchangedSinceSha: ((module: String, priorBaseSha: String) -> Boolean)? = null,
    ): Set<Pair<String, String>> {
        val streaks = mutableMapOf<Pair<String, String>, Int>()
        val lastSwapAt = mutableMapOf<Pair<String, String>, Instant>()
        for (m in metrics) {
            if (m.module.isBlank() || m.taskType.isBlank() || m.outcome == HarnessRunMetric.OUTCOME_NO_TASKS) continue
            val key = m.module to m.taskType
            if (currentBaseSha.isNotBlank() && m.baseSha.isNotBlank() && !m.baseSha.startsWith(currentBaseSha.take(7))) {
                val unchangedSubtree = moduleUnchangedSinceSha?.invoke(m.module, m.baseSha) == true
                if (!unchangedSubtree) {
                    streaks[key] = 0
                    lastSwapAt.remove(key)
                    continue
                }
            }
            if (m.succeeded) {
                streaks[key] = 0
                lastSwapAt.remove(key)
            } else if (m.failureCategory == STAGNATION_SMELL_SWAP) {
                streaks[key] = (streaks[key] ?: 0) + 1
                runCatching { Instant.parse(m.timestamp) }.getOrNull()?.let { ts ->
                    val prev = lastSwapAt[key]
                    if (prev == null || ts.isAfter(prev)) {
                        lastSwapAt[key] = ts
                    }
                }
            }
        }
        val cutoff = now.minus(cooldownWindow)
        return streaks.filter { (key, count) ->
            if (count < maxConsecutiveSwaps) return@filter false
            val ts = lastSwapAt[key] ?: return@filter true
            !ts.isBefore(cutoff)
        }.keys
    }

    /**
     * Returns task IDs of [taskType] that already succeeded (opened a PR or passed dry-run)
     * within [cooldownWindow], forcing the performance lane to rotate across distinct high-ROI
     * packages instead of repeatedly churning on the same hot package across consecutive runs.
     */
    fun recentlySucceededTaskIds(
        metrics: List<HarnessRunMetric>,
        taskType: String = "performance",
        cooldownWindow: Duration = Duration.ofHours(24),
        now: Instant = Instant.now(),
    ): Set<String> {
        val cutoff = now.minus(cooldownWindow)
        val out = mutableSetOf<String>()
        for (m in metrics) {
            if (!m.succeeded || m.taskId.isBlank() || m.taskType != taskType) continue
            val ts = runCatching { Instant.parse(m.timestamp) }.getOrNull() ?: continue
            if (!ts.isBefore(cutoff)) {
                out += m.taskId
            }
        }
        return out
    }

    fun computeScorecard(metrics: List<HarnessRunMetric>, activeLessonsCount: Int): HarnessScorecard {
        val actionable = metrics.filter { it.outcome != HarnessRunMetric.OUTCOME_NO_TASKS && it.taskId.isNotBlank() }
        val total = actionable.size
        val succeeded = actionable.count { it.succeeded }
        val passRate = if (total == 0) 0.0 else (succeeded * 100.0 / total)
        val totalCycles = actionable.filter { it.succeeded }.sumOf { (it.cyclesBefore - it.cyclesAfter).coerceAtLeast(0) }
        val totalHigh = actionable.filter { it.succeeded }.sumOf { (it.highSmellsBefore - it.highSmellsAfter).coerceAtLeast(0) }
        val totalSmells = actionable.filter { it.succeeded }.sumOf { (it.smellsBefore - it.smellsAfter).coerceAtLeast(0) }

        val byVersion = actionable.groupBy { it.instructionVersion.ifBlank { DEFAULT_VERSION } }
            .entries
            .sortedBy { it.key }
            .map { (ver, list) ->
                val vTotal = list.size
                val vSucc = list.count { it.succeeded }
                val firstTry = list.count { it.succeeded && it.compileFailures == 0 }
                InstructionVersionStats(
                    version = ver,
                    totalRuns = vTotal,
                    succeededRuns = vSucc,
                    passRatePct = if (vTotal == 0) 0.0 else (vSucc * 100.0 / vTotal),
                    firstTryCompileRatePct = if (vTotal == 0) 0.0 else (firstTry * 100.0 / vTotal),
                    avgTurns = if (vTotal == 0) 0.0 else list.map { it.turnsUsed }.average(),
                    cyclesEliminated = list.filter { it.succeeded }.sumOf { (it.cyclesBefore - it.cyclesAfter).coerceAtLeast(0) },
                    highSmellsEliminated = list.filter { it.succeeded }.sumOf { (it.highSmellsBefore - it.highSmellsAfter).coerceAtLeast(0) },
                    totalSmellsEliminated = list.filter { it.succeeded }.sumOf { (it.smellsBefore - it.smellsAfter).coerceAtLeast(0) },
                )
            }

        return HarnessScorecard(
            totalRuns = total,
            succeededRuns = succeeded,
            passRatePct = passRate,
            totalCyclesEliminated = totalCycles,
            totalHighSmellsEliminated = totalHigh,
            totalSmellsEliminated = totalSmells,
            byInstructionVersion = byVersion,
            activeLessonsCount = activeLessonsCount,
        )
    }

    fun formatScorecardMarkdown(scorecard: HarnessScorecard, recentMetrics: List<HarnessRunMetric>): String = buildString {
        appendLine("## Autonomous Optimizer Harness Scorecard (Google Free Gemini + Self-Improvement)")
        appendLine()
        appendLine(
            "- **Overall Pass Rate:** `${scorecard.succeededRuns}/${scorecard.totalRuns}` " +
                "(`${"%.1f".format(scorecard.passRatePct)}%`) · " +
                "**Cycles Eliminated:** `-${scorecard.totalCyclesEliminated}` · " +
                "**High Smells Eliminated:** `-${scorecard.totalHighSmellsEliminated}` · " +
                "**Total Smells Eliminated:** `-${scorecard.totalSmellsEliminated}` · " +
                "**Active Distilled Lessons:** `${scorecard.activeLessonsCount}/$MAX_ACTIVE_LESSONS`",
        )
        if (scorecard.byInstructionVersion.isNotEmpty()) {
            appendLine()
            appendLine("| Instruction Version | Runs | Pass Rate | 1st-Try Compile | Avg Turns | Cycles Delta | High Smells Delta | Total Smells Delta |")
            appendLine("|---|---:|---:|---:|---:|---:|---:|---:|")
            for (v in scorecard.byInstructionVersion) {
                appendLine(
                    "| `${v.version}` | `${v.succeededRuns}/${v.totalRuns}` | `${"%.1f".format(v.passRatePct)}%` | " +
                        "`${"%.1f".format(v.firstTryCompileRatePct)}%` | `${"%.1f".format(v.avgTurns)}` | " +
                        "`-${v.cyclesEliminated}` | `-${v.highSmellsEliminated}` | `-${v.totalSmellsEliminated}` |",
                )
            }
        }
        val latest = recentMetrics.takeLast(5).reversed()
        if (latest.isNotEmpty()) {
            appendLine()
            appendLine("| Run (UTC) | Module / Task | Model | Turns | Outcome | ARCADE Delta | PR |")
            appendLine("|---|---|---|---:|---|---|---|")
            for (m in latest) {
                val delta = "C:${m.cyclesBefore}->${m.cyclesAfter}, H:${m.highSmellsBefore}->${m.highSmellsAfter}, S:${m.smellsBefore}->${m.smellsAfter}"
                val prCell = if (m.prUrl.isNotBlank()) "[PR](${m.prUrl})" else "-"
                appendLine("| `${m.timestamp.take(16)}` | `${m.module}` (`${m.taskId}`) | `${m.model}` | `${m.turnsUsed}` | `${m.outcome}` | `$delta` | $prCell |")
            }
        }
    }

    private fun normalizeForDedup(text: String): String =
        text.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    private val BUILTIN_V1_INSTRUCTIONS = """
        # ARCADE Kotlin/JVM Autonomous Optimizer Instructions (`$DEFAULT_VERSION`)
        Eliminate the targeted ARCADE Level-2 architectural defect with minimal, source-compatible Kotlin/JVM edits.
        Respond strictly with ONE JSON object per turn: {"thought": "...", "tool": "...", "args": {...}}.
        Tools: list_files, inspect_package_entities, search_code, read_file, edit_file, create_file, delete_file, revert_file, move_file, run_spotless_apply, run_maven, run_arcade, git_diff_summary, finish.
        Always verify with run_spotless_apply, run_maven, and run_arcade before calling finish.
    """.trimIndent()
}
