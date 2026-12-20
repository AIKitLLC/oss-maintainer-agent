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

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.TreeMap
import java.util.TreeSet

/**
 * Deterministic cross-framework comparison engine, lesson-index generator, Guild feed router,
 * and JSON/Markdown reporter for the 7 registered maintainer repo pairs.
 */
object CrossFrameworkLearningEngine {
    private val mapper: JsonMapper = JsonMapper.builder().build()

    data class LoadedState(
        val lessonsByProject: Map<String, LessonsFile>,
        val xrefByProject: Map<String, XrefIndexFile>,
        val metricsByProject: Map<String, List<MetricsRecord>>,
        val parseIssues: List<ValidationIssue>,
        val runtimeManifestsByProject: Map<String, RuntimeManifestSummary> = emptyMap(),
        val codegraphReceiptsByProject: Map<String, CodegraphReceiptSummary> = emptyMap(),
    )

    fun loadState(repoRoot: Path, projectFilter: String = "all"): LoadedState {
        val stateRoot = repoRoot.resolve("triage-state")
        val targetProjects = resolveTargetProjects(projectFilter)

        val lessons = TreeMap<String, LessonsFile>()
        val xrefs = TreeMap<String, XrefIndexFile>()
        val metrics = TreeMap<String, List<MetricsRecord>>()
        val manifests = TreeMap<String, RuntimeManifestSummary>()
        val receipts = TreeMap<String, CodegraphReceiptSummary>()
        val parseIssues = mutableListOf<ValidationIssue>()

        for (project in targetProjects) {
            val dir = stateRoot.resolve(project)
            if (!Files.isDirectory(dir)) {
                parseIssues += ValidationIssue(
                    severity = ValidationSeverity.ERROR,
                    code = "MISSING_PROJECT_STATE_DIR",
                    project = project,
                    sourceId = "triage-state/$project",
                    message = "Missing state directory triage-state/$project",
                )
                continue
            }

            val lessonsPath = dir.resolve("lessons.json")
            if (!Files.isRegularFile(lessonsPath)) {
                parseIssues += ValidationIssue(
                    ValidationSeverity.ERROR,
                    "MISSING_LESSONS_FILE",
                    project,
                    "lessons.json",
                    "Missing triage-state/$project/lessons.json",
                )
            } else {
                parseLessonsJson(Files.readString(lessonsPath, StandardCharsets.UTF_8), project, parseIssues)
                    ?.let { lessons[project] = it }
            }

            val xrefPath = dir.resolve("xref-index.json")
            if (!Files.isRegularFile(xrefPath)) {
                parseIssues += ValidationIssue(
                    ValidationSeverity.ERROR,
                    "MISSING_XREF_FILE",
                    project,
                    "xref-index.json",
                    "Missing triage-state/$project/xref-index.json",
                )
            } else {
                parseXrefIndexJson(Files.readString(xrefPath, StandardCharsets.UTF_8), project, parseIssues)
                    ?.let { xrefs[project] = it }
            }

            val metricsPath = dir.resolve("metrics.jsonl")
            if (!Files.isRegularFile(metricsPath)) {
                parseIssues += ValidationIssue(
                    ValidationSeverity.ERROR,
                    "MISSING_METRICS_FILE",
                    project,
                    "metrics.jsonl",
                    "Missing triage-state/$project/metrics.jsonl",
                )
                metrics[project] = emptyList()
            } else {
                metrics[project] = parseMetricsJsonl(
                    Files.readString(metricsPath, StandardCharsets.UTF_8),
                    project,
                    parseIssues,
                )
            }

            val manifestPath = dir.resolve("runtime-manifest.json")
            if (Files.isRegularFile(manifestPath)) {
                parseRuntimeManifestJson(Files.readString(manifestPath, StandardCharsets.UTF_8), project, parseIssues)
                    ?.let { manifests[project] = it }
            }

            val receiptPath = dir.resolve("benchmarks").resolve("codegraph-receipt.json")
            if (Files.isRegularFile(receiptPath)) {
                parseCodegraphReceiptJson(Files.readString(receiptPath, StandardCharsets.UTF_8), project, parseIssues)
                    ?.let { receipts[project] = it }
            }
        }

        return LoadedState(lessons, xrefs, metrics, parseIssues, manifests, receipts)
    }

    fun generateReport(
        repoRoot: Path,
        projectFilter: String = "all",
    ): CrossFrameworkReport {
        val state = loadState(repoRoot, projectFilter)
        return buildReport(
            selectedProject = projectFilter,
            lessonsByProject = state.lessonsByProject,
            xrefByProject = state.xrefByProject,
            metricsByProject = state.metricsByProject,
            extraValidationIssues = state.parseIssues,
            runtimeManifestsByProject = state.runtimeManifestsByProject,
            codegraphReceiptsByProject = state.codegraphReceiptsByProject,
        )
    }

    fun buildReport(
        selectedProject: String = "all",
        lessonsByProject: Map<String, LessonsFile>,
        xrefByProject: Map<String, XrefIndexFile>,
        metricsByProject: Map<String, List<MetricsRecord>>,
        extraValidationIssues: List<ValidationIssue> = emptyList(),
        runtimeManifestsByProject: Map<String, RuntimeManifestSummary> = emptyMap(),
        codegraphReceiptsByProject: Map<String, CodegraphReceiptSummary> = emptyMap(),
    ): CrossFrameworkReport {
        val targetProjects = resolveTargetProjects(selectedProject)
        val validation = XrefTaxonomyValidator.validate(lessonsByProject, xrefByProject, extraValidationIssues)

        val sharedLessonIndex = buildSharedLessonIndex(lessonsByProject, xrefByProject)
        val problemCoverageMatrix = buildProblemCoverageMatrix(sharedLessonIndex, xrefByProject)
        val gateHealth = TreeMap<String, ProjectVitalGateSummary>()
        val dogfoodCoverage = TreeMap<String, DogfoodCoverageSummary>()
        for (project in targetProjects) {
            val manifest = runtimeManifestsByProject[project]
            val receipt = codegraphReceiptsByProject[project]
            val summary = VitalGateEvaluator.evaluateMetricsSeries(
                project = project,
                records = metricsByProject[project].orEmpty(),
                runtimeManifest = manifest,
                codegraphReceipt = receipt,
            )
            gateHealth[project] = summary
            dogfoodCoverage[project] = DogfoodCoverageSummary(
                project = project,
                runtimeName = manifest?.runtimeName,
                generation = manifest?.generation,
                runtimeStatus = manifest?.status ?: "missing",
                installedForkSha = manifest?.installedForkSha,
                codegraphReceiptPresent = receipt != null,
                codegraphPassed = receipt?.passed,
                mcpBinaryVersion = receipt?.mcpBinaryVersion,
                ingestedNodes = receipt?.ingestedNodes,
                ingestedEdges = receipt?.ingestedEdges,
                codegraphCalls = receipt?.codegraphCalls ?: summary.gates
                    .firstOrNull { it.gateId == LearningConstants.GATE_RUL_CODEGRAPH }
                    ?.let { metricsByProject[project]?.lastOrNull()?.codegraphCalls },
                maxAffectedNodes = receipt?.maxAffectedNodes,
                hubFanoutDelta = receipt?.hubFanoutDelta,
            )
        }

        val pairSummaries = TreeMap<String, PairMetadata>()
        for (project in targetProjects) {
            LearningConstants.PAIRS_BY_ID[project]?.let { pairSummaries[project] = it }
        }

        val guildFeeds = buildGuildFeeds(sharedLessonIndex)

        return CrossFrameworkReport(
            schemaVersion = LearningConstants.SCHEMA_VERSION,
            selectedProject = selectedProject,
            projects = targetProjects,
            pairSummaries = pairSummaries,
            sharedLessonIndex = sharedLessonIndex,
            problemCoverageMatrix = problemCoverageMatrix,
            gateHealthByProject = gateHealth,
            dogfoodCoverageByProject = dogfoodCoverage,
            guildFeeds = guildFeeds,
            validation = validation,
        )
    }

    fun buildSharedLessonIndex(
        lessonsByProject: Map<String, LessonsFile>,
        xrefByProject: Map<String, XrefIndexFile>,
    ): List<SharedLessonRecord> {
        class MutableAggregate(
            val lessonId: String,
            val problemId: String,
            val scope: String,
            val title: String,
            val invariant: String,
            val detectionSignal: String,
            val fixPattern: String,
            val gateIds: TreeSet<String> = TreeSet(),
            val sourceProjects: TreeSet<String> = TreeSet(),
            val applicableProjects: TreeSet<String> = TreeSet(),
            val guildChannels: TreeSet<String> = TreeSet(),
            val upstreamIssues: TreeSet<String> = TreeSet(),
            val forkPrs: TreeSet<String> = TreeSet(),
            val arcadePrs: TreeSet<String> = TreeSet(),
            val linkedXrefIds: TreeSet<String> = TreeSet(),
        )

        val aggregates = TreeMap<String, MutableAggregate>()
        for (project in lessonsByProject.keys.sorted()) {
            val file = lessonsByProject.getValue(project)
            for (lesson in file.lessons.sortedBy { it.lessonId }) {
                val agg = aggregates.getOrPut(lesson.lessonId) {
                    MutableAggregate(
                        lessonId = lesson.lessonId,
                        problemId = lesson.problemId,
                        scope = lesson.scope,
                        title = lesson.title,
                        invariant = lesson.invariant,
                        detectionSignal = lesson.detectionSignal,
                        fixPattern = lesson.fixPattern,
                    )
                }
                agg.gateIds.addAll(lesson.gateIds)
                agg.sourceProjects.add(project)
                agg.applicableProjects.addAll(lesson.applicableProjects)
                agg.guildChannels.addAll(routeGuildChannelsForLesson(lesson.problemId, lesson.scope))
                agg.upstreamIssues.addAll(lesson.evidence.upstreamIssues)
                agg.forkPrs.addAll(lesson.evidence.forkPrs)
                agg.arcadePrs.addAll(lesson.evidence.arcadePrs)
            }
        }

        for (project in xrefByProject.keys.sorted()) {
            val file = xrefByProject.getValue(project)
            for (entry in file.entries.sortedBy { it.xrefId }) {
                for (lessonId in entry.lessonIds.sorted()) {
                    val agg = aggregates[lessonId] ?: continue
                    agg.linkedXrefIds.add("$project:${entry.xrefId}")
                    entry.upstreamIssue?.let { agg.upstreamIssues.add(it) }
                    agg.forkPrs.addAll(entry.forkPrs)
                    agg.arcadePrs.addAll(entry.arcadePrs)
                }
            }
        }

        return aggregates.values.map { agg ->
            SharedLessonRecord(
                lessonId = agg.lessonId,
                problemId = agg.problemId,
                scope = agg.scope,
                title = agg.title,
                invariant = agg.invariant,
                detectionSignal = agg.detectionSignal,
                fixPattern = agg.fixPattern,
                gateIds = agg.gateIds.toList(),
                sourceProjects = agg.sourceProjects.toList(),
                applicableProjects = agg.applicableProjects.toList(),
                guildChannels = agg.guildChannels.toList(),
                upstreamIssues = agg.upstreamIssues.toList(),
                forkPrs = agg.forkPrs.toList(),
                arcadePrs = agg.arcadePrs.toList(),
                linkedXrefIds = agg.linkedXrefIds.toList(),
            )
        }
    }

    fun routeGuildChannelsForLesson(problemId: String, scope: String): List<String> {
        val isCross = scope == "cross-framework" || problemId.startsWith("PROB-ALL-")
        if (isCross) {
            return listOf(LearningConstants.GUILD_JVM_CROSS, LearningConstants.GUILD_TS_PY_CROSS)
        }
        return when {
            problemId.startsWith("PROB-JVM-") -> listOf(LearningConstants.GUILD_JVM_CROSS)
            problemId.startsWith("PROB-TS-") || problemId.startsWith("PROB-PY-") ->
                listOf(LearningConstants.GUILD_TS_PY_CROSS)
            else -> emptyList()
        }
    }

    fun buildGuildFeeds(sharedLessons: List<SharedLessonRecord>): Map<String, GuildChannelFeed> {
        val feeds = TreeMap<String, GuildChannelFeed>()

        val jvmLessons = sharedLessons.filter { LearningConstants.GUILD_JVM_CROSS in it.guildChannels }
        feeds[LearningConstants.GUILD_JVM_CROSS] = GuildChannelFeed(
            channelName = LearningConstants.GUILD_JVM_CROSS,
            projects = LearningConstants.JVM_PROJECTS.toList(),
            lessonIds = jvmLessons.map { it.lessonId }.sorted(),
            problemIds = jvmLessons.map { it.problemId }.distinct().sorted(),
            crossFrameworkLessonIds = jvmLessons
                .filter { it.scope == "cross-framework" || it.problemId.startsWith("PROB-ALL-") }
                .map { it.lessonId }
                .sorted(),
        )

        val tsPyLessons = sharedLessons.filter { LearningConstants.GUILD_TS_PY_CROSS in it.guildChannels }
        feeds[LearningConstants.GUILD_TS_PY_CROSS] = GuildChannelFeed(
            channelName = LearningConstants.GUILD_TS_PY_CROSS,
            projects = LearningConstants.TS_PY_PROJECTS.toList(),
            lessonIds = tsPyLessons.map { it.lessonId }.sorted(),
            problemIds = tsPyLessons.map { it.problemId }.distinct().sorted(),
            crossFrameworkLessonIds = tsPyLessons
                .filter { it.scope == "cross-framework" || it.problemId.startsWith("PROB-ALL-") }
                .map { it.lessonId }
                .sorted(),
        )

        return feeds
    }

    fun buildProblemCoverageMatrix(
        sharedLessons: List<SharedLessonRecord>,
        xrefByProject: Map<String, XrefIndexFile>,
    ): Map<String, Map<String, String>> {
        val allProblemIds = TreeSet<String>()
        val lessonSource = mutableMapOf<Pair<String, String>, Boolean>()
        val applicable = mutableMapOf<Pair<String, String>, Boolean>()
        val xrefLinked = mutableMapOf<Pair<String, String>, Boolean>()

        for (lesson in sharedLessons) {
            allProblemIds.add(lesson.problemId)
            for (proj in lesson.sourceProjects) {
                lessonSource[lesson.problemId to proj] = true
            }
            for (proj in lesson.applicableProjects) {
                applicable[lesson.problemId to proj] = true
            }
        }
        for ((project, xrefFile) in xrefByProject) {
            for (entry in xrefFile.entries) {
                for (prob in entry.problemIds) {
                    allProblemIds.add(prob)
                    xrefLinked[prob to project] = true
                }
            }
        }

        val matrix = TreeMap<String, Map<String, String>>()
        for (prob in allProblemIds) {
            val row = TreeMap<String, String>()
            for (project in LearningConstants.ALL_PROJECT_IDS) {
                val key = prob to project
                val hasLesson = lessonSource[key] == true
                val hasXref = xrefLinked[key] == true
                val isApplicable = applicable[key] == true
                row[project] = when {
                    hasLesson && hasXref -> "lesson+xref"
                    hasXref -> "xref"
                    hasLesson -> "lesson"
                    isApplicable -> "applicable"
                    else -> "-"
                }
            }
            matrix[prob] = row
        }
        return matrix
    }

    fun renderJson(report: CrossFrameworkReport): String {
        val root = TreeMap<String, Any?>()
        root["gate_health_by_project"] = TreeMap<String, Any?>().apply {
            for ((project, summary) in report.gateHealthByProject.toSortedMap()) {
                this[project] = summaryToMap(summary)
            }
        }
        root["guild_feeds"] = TreeMap<String, Any?>().apply {
            for ((channel, feed) in report.guildFeeds.toSortedMap()) {
                this[channel] = TreeMap<String, Any?>(
                    mapOf(
                        "channel_name" to feed.channelName,
                        "cross_framework_lesson_ids" to feed.crossFrameworkLessonIds,
                        "lesson_ids" to feed.lessonIds,
                        "problem_ids" to feed.problemIds,
                        "projects" to feed.projects,
                    ),
                )
            }
        }
        root["dogfood_coverage_by_project"] = TreeMap<String, Any?>().apply {
            for ((project, dogfood) in report.dogfoodCoverageByProject.toSortedMap()) {
                this[project] = TreeMap<String, Any?>(
                    mapOf(
                        "codegraph_calls" to dogfood.codegraphCalls,
                        "codegraph_passed" to dogfood.codegraphPassed,
                        "codegraph_receipt_present" to dogfood.codegraphReceiptPresent,
                        "generation" to dogfood.generation,
                        "hub_fanout_delta" to dogfood.hubFanoutDelta,
                        "ingested_edges" to dogfood.ingestedEdges,
                        "ingested_nodes" to dogfood.ingestedNodes,
                        "installed_fork_sha" to dogfood.installedForkSha,
                        "max_affected_nodes" to dogfood.maxAffectedNodes,
                        "mcp_binary_version" to dogfood.mcpBinaryVersion,
                        "project" to dogfood.project,
                        "runtime_name" to dogfood.runtimeName,
                        "runtime_status" to dogfood.runtimeStatus,
                    ),
                )
            }
        }
        root["pair_summaries"] = TreeMap<String, Any?>().apply {
            for ((project, pair) in report.pairSummaries.toSortedMap()) {
                this[project] = TreeMap<String, Any?>(
                    mapOf(
                        "fork_repo" to pair.forkRepo,
                        "guild_channel" to pair.guildChannel,
                        "language" to pair.language,
                        "language_family" to pair.languageFamily,
                        "project" to pair.project,
                        "upstream_repo" to pair.upstreamRepo,
                    ),
                )
            }
        }
        root["problem_coverage_matrix"] = TreeMap<String, Any?>().apply {
            for ((problemId, row) in report.problemCoverageMatrix.toSortedMap()) {
                this[problemId] = TreeMap(row)
            }
        }
        root["projects"] = report.projects
        root["schema_version"] = report.schemaVersion
        root["selected_project"] = report.selectedProject
        root["shared_lesson_index"] = report.sharedLessonIndex.map { lesson ->
            TreeMap<String, Any?>(
                mapOf(
                    "applicable_projects" to lesson.applicableProjects,
                    "arcade_prs" to lesson.arcadePrs,
                    "detection_signal" to lesson.detectionSignal,
                    "fix_pattern" to lesson.fixPattern,
                    "fork_prs" to lesson.forkPrs,
                    "gate_ids" to lesson.gateIds,
                    "guild_channels" to lesson.guildChannels,
                    "invariant" to lesson.invariant,
                    "lesson_id" to lesson.lessonId,
                    "linked_xref_ids" to lesson.linkedXrefIds,
                    "problem_id" to lesson.problemId,
                    "scope" to lesson.scope,
                    "source_projects" to lesson.sourceProjects,
                    "title" to lesson.title,
                    "upstream_issues" to lesson.upstreamIssues,
                ),
            )
        }
        root["validation"] = TreeMap<String, Any?>(
            mapOf(
                "error_count" to report.validation.errors.size,
                "is_valid" to report.validation.isValid,
                "issues" to report.validation.issues.map { issue ->
                    TreeMap<String, Any?>(
                        mapOf(
                            "code" to issue.code,
                            "message" to issue.message,
                            "project" to issue.project,
                            "severity" to issue.severity.name,
                            "source_id" to issue.sourceId,
                        ),
                    )
                },
                "warning_count" to report.validation.warnings.size,
            ),
        )
        return mapper.writerWithDefaultPrettyPrinter()
            .writeValueAsString(root)
            .replace("\r\n", "\n") + "\n"
    }

    fun renderMarkdown(report: CrossFrameworkReport): String {
        val sb = StringBuilder()
        sb.appendLine("# Cross-Framework Learning & Vital Gates Report")
        sb.appendLine()
        sb.appendLine("- **Schema version**: `${report.schemaVersion}`")
        sb.appendLine("- **Scope**: `${report.selectedProject}` (${report.projects.size} pair(s))")
        sb.appendLine("- **Validation**: `${if (report.validation.isValid) "PASS" else "FAIL"}` (${report.validation.errors.size} error(s), ${report.validation.warnings.size} warning(s))")
        sb.appendLine("- **Shared lessons indexed**: `${report.sharedLessonIndex.size}`")
        sb.appendLine("- **Problem IDs tracked**: `${report.problemCoverageMatrix.size}`")
        sb.appendLine()

        sb.appendLine("## 1. Registered Pairs")
        sb.appendLine()
        sb.appendLine("| Project | Family | Upstream | Fork | Guild Channel |")
        sb.appendLine("| --- | --- | --- | --- | --- |")
        for ((_, pair) in report.pairSummaries.toSortedMap()) {
            sb.appendLine("| `${pair.project}` | `${pair.languageFamily}` (`${pair.language}`) | `${pair.upstreamRepo}` | `${pair.forkRepo}` | ${pair.guildChannel} |")
        }
        sb.appendLine()

        sb.appendLine("## 2. Problem-to-Framework Coverage Matrix (`PROB-*` × 7 Projects)")
        sb.appendLine()
        val headerProjects = LearningConstants.ALL_PROJECT_IDS
        sb.appendLine("| Problem ID | ${headerProjects.joinToString(" | ") { "`$it`" }} |")
        sb.appendLine("| --- | ${headerProjects.joinToString(" | ") { "---" }} |")
        for ((problemId, row) in report.problemCoverageMatrix.toSortedMap()) {
            val cells = headerProjects.map { row[it] ?: "-" }
            sb.appendLine("| `$problemId` | ${cells.joinToString(" | ")} |")
        }
        sb.appendLine()

        sb.appendLine("## 3. Vital Gate Health & Deltas (`metrics.jsonl`)")
        sb.appendLine()
        sb.appendLine("| Project | Runs | Mode | Branch | Pass Rate | All Gates | Fork Auto-Merge | Approval Owner | `M-SYNC-LAG` |")
        sb.appendLine("| --- | --- | --- | --- | --- | --- | --- | --- | --- |")
        for ((project, summary) in report.gateHealthByProject.toSortedMap()) {
            val sync = summary.syncLag?.let { "${it.currentCommits}c / ${it.currentHours}h" } ?: "n/a"
            sb.appendLine(
                "| `$project` | ${summary.runCount} | `${summary.latestMode ?: "-"}` | `${summary.latestBranch ?: "-"}` | `${summary.passedGateCount}/${summary.totalGateCount}` (${summary.vitalGatesPassRate}) | `${summary.allVitalGatesPassed}` | `${summary.forkAutoMergeEligible}` | `${summary.approvalOwner}` | `$sync` |",
            )
        }
        sb.appendLine()

        val withGates = report.gateHealthByProject.values.filter { it.gates.isNotEmpty() }
        if (withGates.isNotEmpty()) {
            for (summary in withGates.sortedBy { it.project }) {
                sb.appendLine("### `${summary.project}` Gate Deltas (`${summary.latestRunId}`)")
                sb.appendLine()
                sb.appendLine("| Gate ID | Before | After | Delta | Passed |")
                sb.appendLine("| --- | --- | --- | --- | --- |")
                for (gate in summary.gates) {
                    sb.appendLine("| `${gate.gateId}` | `${gate.beforeSummary}` | `${gate.afterSummary}` | `${gate.deltaSummary}` | `${gate.passed}` |")
                }
                for (gate in summary.extendedGates) {
                    sb.appendLine("| `${gate.gateId}` (extended) | `${gate.beforeSummary}` | `${gate.afterSummary}` | `${gate.deltaSummary}` | `${gate.passed}` |")
                }
                for (gate in summary.customGates) {
                    sb.appendLine("| `${gate.gateId}` (`${gate.category}`) | `${gate.beforeSummary}` | `${gate.afterSummary}` | `${gate.deltaSummary}` | `${gate.passed}` |")
                }
                sb.appendLine()
            }
        }

        sb.appendLine("## 4. Dogfood Generation & `rul-codegraph` MCP Coverage")
        sb.appendLine()
        sb.appendLine("| Project | Runtime | Gen | Status | Receipt | Codegraph Passed | Calls | Nodes/Edges | Max Blast Radius | Hub Fanout Δ |")
        sb.appendLine("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |")
        for ((project, dogfood) in report.dogfoodCoverageByProject.toSortedMap()) {
            val nodesEdges = if (dogfood.ingestedNodes != null && dogfood.ingestedEdges != null) {
                "${dogfood.ingestedNodes}/${dogfood.ingestedEdges}"
            } else {
                "-"
            }
            sb.appendLine(
                "| `$project` | `${dogfood.runtimeName ?: "-"}` | `${dogfood.generation ?: "-"}` | `${dogfood.runtimeStatus}` | `${dogfood.codegraphReceiptPresent}` | `${dogfood.codegraphPassed ?: "-"}` | `${dogfood.codegraphCalls ?: "-"}` | `$nodesEdges` | `${dogfood.maxAffectedNodes ?: "-"}` | `${dogfood.hubFanoutDelta ?: "-"}` |",
            )
        }
        sb.appendLine()

        sb.appendLine("## 5. Shared Lesson Index")
        sb.appendLine()
        sb.appendLine("| Lesson ID | Problem ID | Scope | Gate IDs | Source Projects | Linked Xrefs |")
        sb.appendLine("| --- | --- | --- | --- | --- | --- |")
        for (lesson in report.sharedLessonIndex) {
            val xrefs = if (lesson.linkedXrefIds.isEmpty()) "-" else lesson.linkedXrefIds.joinToString(", ") { "`$it`" }
            sb.appendLine(
                "| `${lesson.lessonId}` | `${lesson.problemId}` | `${lesson.scope}` | ${lesson.gateIds.joinToString(", ") { "`$it`" }} | ${lesson.sourceProjects.joinToString(", ") { "`$it`" }} | $xrefs |",
            )
        }
        sb.appendLine()

        sb.appendLine("## 6. Guild Channel Digests")
        sb.appendLine()
        for ((channel, feed) in report.guildFeeds.toSortedMap()) {
            sb.appendLine("### $channel")
            sb.appendLine()
            sb.appendLine("- **Projects**: ${feed.projects.joinToString(", ") { "`$it`" }}")
            sb.appendLine("- **Lessons (${feed.lessonIds.size})**: ${if (feed.lessonIds.isEmpty()) "none" else feed.lessonIds.joinToString(", ") { "`$it`" }}")
            sb.appendLine("- **Cross-framework overlap (${feed.crossFrameworkLessonIds.size})**: ${if (feed.crossFrameworkLessonIds.isEmpty()) "none" else feed.crossFrameworkLessonIds.joinToString(", ") { "`$it`" }}")
            sb.appendLine()
        }

        sb.appendLine("## 7. Validation Findings")
        sb.appendLine()
        if (report.validation.issues.isEmpty()) {
            sb.appendLine("No errors or warnings.")
        } else {
            sb.appendLine("| Severity | Code | Project | Source | Message |")
            sb.appendLine("| --- | --- | --- | --- | --- |")
            for (issue in report.validation.issues) {
                sb.appendLine("| `${issue.severity}` | `${issue.code}` | `${issue.project}` | `${issue.sourceId}` | ${issue.message} |")
            }
        }
        return sb.toString().replace("\r\n", "\n")
    }

    fun resolveTargetProjects(projectFilter: String): List<String> {
        val normalized = projectFilter.trim()
        if (normalized == "all" || normalized.isEmpty()) {
            return LearningConstants.ALL_PROJECT_IDS
        }
        require(normalized in LearningConstants.PAIRS_BY_ID) {
            "Unknown project '$projectFilter'. Expected 'all' or one of ${LearningConstants.ALL_PROJECT_IDS}"
        }
        return listOf(normalized)
    }

    internal fun parseLessonsJson(
        rawJson: String,
        project: String,
        issues: MutableList<ValidationIssue>,
    ): LessonsFile? {
        val root = try {
            mapper.readTree(rawJson)
        } catch (ex: Exception) {
            issues += ValidationIssue(
                ValidationSeverity.ERROR,
                "INVALID_JSON",
                project,
                "lessons.json",
                "Failed to parse lessons.json: ${ex.message}",
            )
            return null
        }
        val lessons = mutableListOf<LessonEntry>()
        val lessonsNode = root.path("lessons")
        if (lessonsNode.isArray) {
            for (node in lessonsNode) {
                val evidenceNode = node.path("evidence")
                lessons += LessonEntry(
                    lessonId = node.path("lesson_id").asString(""),
                    problemId = node.path("problem_id").asString(""),
                    gateIds = readStringList(node.path("gate_ids")),
                    scope = node.path("scope").asString(""),
                    title = node.path("title").asString(""),
                    invariant = node.path("invariant").asString(""),
                    detectionSignal = node.path("detection_signal").asString(""),
                    fixPattern = node.path("fix_pattern").asString(""),
                    applicableProjects = readStringList(node.path("applicable_projects")),
                    evidence = LessonEvidence(
                        upstreamIssues = readStringList(evidenceNode.path("upstream_issues")),
                        forkPrs = readStringList(evidenceNode.path("fork_prs")),
                        arcadePrs = readStringList(evidenceNode.path("arcade_prs")),
                    ),
                )
            }
        }
        return LessonsFile(
            schemaVersion = root.path("schema_version").asString(""),
            project = root.path("project").asString(""),
            languageFamily = root.path("language_family").asString(""),
            guildChannels = readStringList(root.path("guild_channels")),
            lessons = lessons,
        )
    }

    internal fun parseXrefIndexJson(
        rawJson: String,
        project: String,
        issues: MutableList<ValidationIssue>,
    ): XrefIndexFile? {
        val root = try {
            mapper.readTree(rawJson)
        } catch (ex: Exception) {
            issues += ValidationIssue(
                ValidationSeverity.ERROR,
                "INVALID_JSON",
                project,
                "xref-index.json",
                "Failed to parse xref-index.json: ${ex.message}",
            )
            return null
        }
        val entries = mutableListOf<XrefEntry>()
        val entriesNode = root.path("entries")
        if (entriesNode.isArray) {
            for (node in entriesNode) {
                val issueNode = node.path("upstream_issue")
                val upstreamIssue = if (issueNode.isMissingNode || issueNode.isNull) {
                    null
                } else {
                    issueNode.asString("").takeIf { it.isNotBlank() }
                }
                entries += XrefEntry(
                    xrefId = node.path("xref_id").asString(""),
                    upstreamIssue = upstreamIssue,
                    issueState = node.path("issue_state").asString(""),
                    forkPrs = readStringList(node.path("fork_prs")),
                    arcadePrs = readStringList(node.path("arcade_prs")),
                    problemIds = readStringList(node.path("problem_ids")),
                    gateIds = readStringList(node.path("gate_ids")),
                    lessonIds = readStringList(node.path("lesson_ids")),
                    status = node.path("status").asString(""),
                )
            }
        }
        return XrefIndexFile(
            schemaVersion = root.path("schema_version").asString(""),
            project = root.path("project").asString(""),
            upstreamRepo = root.path("upstream_repo").asString(""),
            forkRepo = root.path("fork_repo").asString(""),
            entries = entries,
        )
    }

    internal fun parseMetricsJsonl(
        rawJsonl: String,
        project: String,
        issues: MutableList<ValidationIssue>,
    ): List<MetricsRecord> {
        val records = mutableListOf<MetricsRecord>()
        rawJsonl.lineSequence().forEachIndexed { idx, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEachIndexed
            val root = try {
                mapper.readTree(line)
            } catch (ex: Exception) {
                issues += ValidationIssue(
                    ValidationSeverity.ERROR,
                    "INVALID_METRICS_JSONL",
                    project,
                    "metrics.jsonl:${idx + 1}",
                    "Failed to parse JSONL line ${idx + 1}: ${ex.message}",
                )
                return@forEachIndexed
            }
            val sync = root.path("sync_lag")
            val vg = root.path("vital_gates")
            val defects = vg.path("defect_invariants")
            records += MetricsRecord(
                schemaVersion = root.path("schema_version").asString(""),
                runId = root.path("run_id").asString(""),
                timestamp = root.path("timestamp").asString(""),
                project = root.path("project").asString(""),
                language = root.path("language").asString(""),
                mode = root.path("mode").asString(""),
                branch = root.path("branch").asString(""),
                upstreamRepo = root.path("upstream_repo").asString(""),
                forkRepo = root.path("fork_repo").asString(""),
                syncLag = SyncLagMetric(
                    mSyncLagCommits = sync.path("m_sync_lag_commits").asInt(0),
                    mSyncLagHours = sync.path("m_sync_lag_hours").asDouble(0.0),
                    upstreamHeadSha = sync.path("upstream_head_sha").asString(""),
                    forkHeadSha = sync.path("fork_head_sha").asString(""),
                ),
                vitalGates = VitalGatesSnapshot(
                    buildTest = readSimpleGate(vg.path("build_test")),
                    lintFormat = readSimpleGate(vg.path("lint_format")),
                    arcadeL1L2 = ArcadeL1L2Gate(
                        before = readOptionalArcadeMetrics(vg.path("arcade_l1_l2").path("before")),
                        after = readArcadeMetrics(vg.path("arcade_l1_l2").path("after")),
                        passed = vg.path("arcade_l1_l2").path("passed").asBoolean(false),
                    ),
                    arcadeAttest = ArcadeAttestGate(
                        before = readOptionalAttestMetrics(vg.path("arcade_attest").path("before")),
                        after = readAttestMetrics(vg.path("arcade_attest").path("after")),
                        passed = vg.path("arcade_attest").path("passed").asBoolean(false),
                    ),
                    redteamDoctrine = RedteamDoctrineGate(
                        before = readOptionalRedteamMetrics(vg.path("redteam_doctrine").path("before")),
                        after = readRedteamMetrics(vg.path("redteam_doctrine").path("after")),
                        passed = vg.path("redteam_doctrine").path("passed").asBoolean(false),
                    ),
                    defectInvariants = DefectInvariants(
                        persistenceRestoreSymmetry = readSimpleGate(defects.path("persistence_restore_symmetry")),
                        multiPassNPlus1Guard = readSimpleGate(defects.path("multi_pass_n_plus_1_guard")),
                        exceptionContractConsistency = readSimpleGate(defects.path("exception_contract_consistency")),
                        observabilityTrajectoryCapture = readSimpleGate(defects.path("observability_trajectory_capture")),
                    ),
                    rulCodegraph = readSimpleGate(vg.path("rul_codegraph")),
                    dogfoodSelfhost = readSimpleGate(vg.path("dogfood_selfhost")),
                    selfRebuildRerun = readSelfRebuildGate(vg.path("self_rebuild_rerun")),
                ),
                extendedGates = readExtendedGates(root.path("extended_gates")),
                customGates = readCustomGates(root.path("custom_gates")),
                allVitalGatesPassed = root.path("all_vital_gates_passed").asBoolean(false),
                forkAutoMergeEligible = root.path("fork_auto_merge_eligible").asBoolean(false),
                codegraphCalls = if (root.has("codegraph_calls") && !root.path("codegraph_calls").isNull) {
                    root.path("codegraph_calls").asInt(0)
                } else {
                    null
                },
            )
        }
        return records
    }

    internal fun parseRuntimeManifestJson(
        rawJson: String,
        project: String,
        issues: MutableList<ValidationIssue>,
    ): RuntimeManifestSummary? {
        val root = try {
            mapper.readTree(rawJson)
        } catch (ex: Exception) {
            issues += ValidationIssue(
                ValidationSeverity.ERROR,
                "INVALID_RUNTIME_MANIFEST_JSON",
                project,
                "runtime-manifest.json",
                "Failed to parse runtime-manifest.json: ${ex.message}",
            )
            return null
        }
        return RuntimeManifestSummary(
            schemaVersion = root.path("schema_version").asString(""),
            project = root.path("project").asString(""),
            runtimeName = root.path("runtime_name").asString(""),
            generation = root.path("generation").asInt(0),
            installedForkSha = readNullableString(root.path("installed_fork_sha")),
            installedSourceHash = readNullableString(root.path("installed_source_hash")),
            upstreamHeadSha = readNullableString(root.path("upstream_head_sha")),
            lastBuiltAt = readNullableString(root.path("last_built_at")),
            status = root.path("status").asString(""),
            lastKnownGoodSha = readNullableString(root.path("last_known_good_sha")),
            lastKnownGoodGeneration = root.path("last_known_good_generation").asInt(0),
        )
    }

    internal fun parseCodegraphReceiptJson(
        rawJson: String,
        project: String,
        issues: MutableList<ValidationIssue>,
    ): CodegraphReceiptSummary? {
        val root = try {
            mapper.readTree(rawJson)
        } catch (ex: Exception) {
            issues += ValidationIssue(
                ValidationSeverity.ERROR,
                "INVALID_CODEGRAPH_RECEIPT_JSON",
                project,
                "benchmarks/codegraph-receipt.json",
                "Failed to parse codegraph-receipt.json: ${ex.message}",
            )
            return null
        }
        return CodegraphReceiptSummary(
            schemaVersion = root.path("schema_version").asString(""),
            project = root.path("project").asString(""),
            language = root.path("language").asString(""),
            mcpBinaryVersion = root.path("mcp_binary_version").asString(""),
            ingestedNodes = root.path("ingested_nodes").asInt(0),
            ingestedEdges = root.path("ingested_edges").asInt(0),
            codegraphCalls = root.path("codegraph_calls").asInt(0),
            blastRadiusCalls = root.path("blast_radius_calls").asInt(0),
            lookupCalls = root.path("lookup_calls").asInt(0),
            maxAffectedNodes = root.path("max_affected_nodes").asInt(0),
            hubFanoutDelta = root.path("hub_fanout_delta").asInt(0),
            passed = root.path("passed").asBoolean(false),
            timestamp = root.path("timestamp").asString(""),
            ingestMode = readNullableString(root.path("ingest_mode")),
        )
    }

    private fun readSelfRebuildGate(node: JsonNode): SelfRebuildRerunGate = SelfRebuildRerunGate(
        generationBefore = if (node.has("generation_before") && !node.path("generation_before").isNull) {
            node.path("generation_before").asInt(0)
        } else {
            null
        },
        generationAfter = node.path("generation_after").asInt(0),
        rebuilt = node.path("rebuilt").asBoolean(false),
        rerunPassed = node.path("rerun_passed").asBoolean(false),
        passed = node.path("passed").asBoolean(false),
        notes = node.path("notes").asString(""),
    )

    private fun readExtendedGates(node: JsonNode): ExtendedGatesSnapshot? {
        if (node.isMissingNode || node.isNull || !node.isObject) return null
        val publicApi = node.path("public_api_compat").takeIf { !it.isMissingNode && !it.isNull }?.let { readSimpleGate(it) }
        val supplychain = node.path("supplychain_hygiene").takeIf { !it.isMissingNode && !it.isNull }?.let { readSimpleGate(it) }
        if (publicApi == null && supplychain == null) return null
        return ExtendedGatesSnapshot(publicApiCompat = publicApi, supplychainHygiene = supplychain)
    }

    private fun readCustomGates(node: JsonNode): List<CustomGateResult> {
        if (!node.isArray) return emptyList()
        val result = mutableListOf<CustomGateResult>()
        for (item in node) {
            result += CustomGateResult(
                id = item.path("id").asString(""),
                name = item.path("name").asString(""),
                blocking = if (item.has("blocking") && !item.path("blocking").isNull) item.path("blocking").asBoolean(true) else true,
                before = readScalar(item.path("before")),
                after = readScalar(item.path("after")),
                delta = readScalar(item.path("delta")),
                passed = item.path("passed").asBoolean(false),
                notes = item.path("notes").asString(""),
            )
        }
        return result
    }

    private fun readNullableString(node: JsonNode): String? =
        if (node.isMissingNode || node.isNull) null else node.asString("").takeIf { it.isNotEmpty() }

    private fun readSimpleGate(node: JsonNode): SimpleVitalGate = SimpleVitalGate(
        before = readScalar(node.path("before")),
        after = readScalar(node.path("after")),
        delta = readScalar(node.path("delta")),
        passed = node.path("passed").asBoolean(false),
    )

    private fun readScalar(node: JsonNode): String = when {
        node.isMissingNode || node.isNull -> ""
        node.isBoolean -> node.asBoolean().toString()
        node.isNumber -> node.asString("")
        else -> node.asString("")
    }

    private fun readOptionalArcadeMetrics(node: JsonNode): ArcadeL1L2Metrics? =
        if (node.isMissingNode || node.isNull || !node.isObject) null else readArcadeMetrics(node)

    private fun readArcadeMetrics(node: JsonNode): ArcadeL1L2Metrics = ArcadeL1L2Metrics(
        l1SpecViolations = node.path("l1_spec_violations").asInt(0),
        l2Cycles = node.path("l2_cycles").asInt(0),
        highSmells = node.path("high_smells").asInt(0),
        balancedArchitectureScore = node.path("balanced_architecture_score").asDouble(0.0),
    )

    private fun readOptionalAttestMetrics(node: JsonNode): ArcadeAttestMetrics? =
        if (node.isMissingNode || node.isNull || !node.isObject) null else readAttestMetrics(node)

    private fun readAttestMetrics(node: JsonNode): ArcadeAttestMetrics = ArcadeAttestMetrics(
        verdict = node.path("verdict").asString("block"),
        score = node.path("score").asDouble(0.0),
        decisionRecordPath = node.path("decision_record_path").asString(""),
    )

    private fun readOptionalRedteamMetrics(node: JsonNode): RedteamDoctrineMetrics? =
        if (node.isMissingNode || node.isNull || !node.isObject) null else readRedteamMetrics(node)

    private fun readRedteamMetrics(node: JsonNode): RedteamDoctrineMetrics = RedteamDoctrineMetrics(
        unresolvedSymbols = node.path("unresolvedSymbols").asInt(0),
        secretsFound = node.path("secretsFound").asInt(0),
        unmappedClaims = node.path("unmappedClaims").asInt(0),
        newSmells = node.path("newSmells").asInt(0),
    )

    private fun readStringList(node: JsonNode): List<String> {
        if (!node.isArray) return emptyList()
        val result = mutableListOf<String>()
        for (item in node) {
            result += item.asString("")
        }
        return result
    }

    private fun summaryToMap(summary: ProjectVitalGateSummary): Map<String, Any?> = TreeMap<String, Any?>(
        mapOf(
            "all_vital_gates_passed" to summary.allVitalGatesPassed,
            "approval_owner" to summary.approvalOwner,
            "arcade_delta" to summary.arcadeDelta?.let {
                TreeMap<String, Any?>(
                    mapOf(
                        "balanced_architecture_score_delta" to it.balancedArchitectureScoreDelta,
                        "high_smells_delta" to it.highSmellsDelta,
                        "l1_spec_violations_delta" to it.l1SpecViolationsDelta,
                        "l2_cycles_delta" to it.l2CyclesDelta,
                    ),
                )
            },
            "blocking_extended_and_custom_passed" to summary.blockingExtendedAndCustomPassed,
            "custom_gates" to summary.customGates.map { g -> gateToMap(g) },
            "extended_gates" to summary.extendedGates.map { g -> gateToMap(g) },
            "fork_auto_merge_eligible" to summary.forkAutoMergeEligible,
            "gates" to summary.gates.map { g -> gateToMap(g) },
            "latest_branch" to summary.latestBranch,
            "latest_mode" to summary.latestMode,
            "latest_run_id" to summary.latestRunId,
            "latest_timestamp" to summary.latestTimestamp,
            "merge_policy_reasons" to summary.mergePolicyReasons,
            "passed_gate_count" to summary.passedGateCount,
            "policy_discrepancies" to summary.policyDiscrepancies,
            "project" to summary.project,
            "requires_owner_approval" to summary.requiresOwnerApproval,
            "run_count" to summary.runCount,
            "sync_lag" to summary.syncLag?.let {
                TreeMap<String, Any?>(
                    mapOf(
                        "commits_delta_from_previous" to it.commitsDeltaFromPrevious,
                        "current_commits" to it.currentCommits,
                        "current_hours" to it.currentHours,
                        "fork_head_sha" to it.forkHeadSha,
                        "hours_delta_from_previous" to it.hoursDeltaFromPrevious,
                        "upstream_head_sha" to it.upstreamHeadSha,
                    ),
                )
            },
            "total_gate_count" to summary.totalGateCount,
            "vital_gate_categories_passed" to summary.vitalGateCategoriesPassed,
            "vital_gates_pass_rate" to summary.vitalGatesPassRate,
        ),
    )

    private fun gateToMap(g: GateEvaluation): Map<String, Any?> = TreeMap<String, Any?>(
        mapOf(
            "after" to g.afterSummary,
            "before" to g.beforeSummary,
            "category" to g.category,
            "delta" to g.deltaSummary,
            "failure_reasons" to g.failureReasons,
            "gate_id" to g.gateId,
            "passed" to g.passed,
        ),
    )
}
