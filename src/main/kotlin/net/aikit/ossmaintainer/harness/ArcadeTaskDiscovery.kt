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

import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile

data class ArcadeSmellEntry(
    val smellType: String,
    val severity: String,
    val affectedComponents: List<String>,
    val description: String,
)

data class ArcadeModuleMetrics(
    val module: String,
    val numEntities: Int,
    val smells: List<ArcadeSmellEntry>,
) {
    val cycleCount: Int get() = smells.count { it.smellType.equals("Dependency Cycle", ignoreCase = true) }
    val highSmellCount: Int get() = smells.count { it.severity.equals("high", ignoreCase = true) }
    val totalSmellCount: Int get() = smells.size
}

data class ArcadeRepoSnapshot(
    val specErrors: Int,
    val specWarnings: Int,
    val unmappedEntities: Int,
    val modules: List<ArcadeModuleMetrics>,
) {
    val totalCycles: Int get() = modules.sumOf { it.cycleCount }
    val totalHighSmells: Int get() = modules.sumOf { it.highSmellCount }
    val totalSmells: Int get() = modules.sumOf { it.totalSmellCount }

    fun moduleMetrics(module: String): ArcadeModuleMetrics? =
        modules.firstOrNull { it.module == module }
}

enum class OptimizerGoal(
    val cliName: String,
    val defaultInstructionsPath: String,
    val branchPrefix: String,
) {
    ARCADE(
        cliName = "arcade",
        defaultInstructionsPath = "instructions/arcade-optimizer/v2.md",
        branchPrefix = "auto/arcade-",
    ),
    PERFORMANCE(
        cliName = "performance",
        defaultInstructionsPath = "instructions/performance-optimizer/v1.md",
        branchPrefix = "auto/perf-",
    ),
    JAVA_MODERNIZE(
        cliName = "java-modern",
        defaultInstructionsPath = "instructions/java-modernizer/v1.md",
        branchPrefix = "auto/java-",
    ),
    ;

    companion object {
        fun parse(raw: String?): OptimizerGoal {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return when (normalized) {
                "", "arcade" -> ARCADE
                "performance", "perf" -> PERFORMANCE
                "java-modern", "java-modernize", "java", "modern-java", "java-latest" -> JAVA_MODERNIZE
                else -> throw IllegalArgumentException(
                    "Unsupported optimizer goal '$raw' (expected: arcade | performance | java-modern)",
                )
            }
        }
    }
}

data class JavaModernSignalEntry(
    val category: String,
    val relativePath: String,
    val packageName: String,
    val lineNumber: Int,
    val excerpt: String,
)

data class JavaModernSignalSummary(
    val module: String,
    val entries: List<JavaModernSignalEntry>,
) {
    val totalCount: Int get() = entries.size
    val countsByCategory: Map<String, Int>
        get() = entries.groupingBy { it.category }.eachCount()
    val roiScore: Int
        get() = entries.sumOf { ArcadeTaskDiscovery.javaModernWeight(it.category) }

    fun entriesForPackages(packages: Set<String>): List<JavaModernSignalEntry> =
        if (packages.isEmpty()) entries else entries.filter { it.packageName in packages }

    fun countForPackages(packages: Set<String>): Int = entriesForPackages(packages).size

    fun roiScoreForPackages(packages: Set<String>): Int =
        entriesForPackages(packages).sumOf { ArcadeTaskDiscovery.javaModernWeight(it.category) }

    fun countsByCategoryForPackages(packages: Set<String>): Map<String, Int> =
        entriesForPackages(packages).groupingBy { it.category }.eachCount()
}

data class JavaInfraBaseline(
    val pomJavaVersion: Int?,
    val ciJavaVersions: List<Int>,
    val targetLatest: Int = 27,
    val targetLts: Int = 25,
) {
    val effectiveMajor: Int? get() = pomJavaVersion ?: ciJavaVersions.minOrNull()
    val upgradeReady: Boolean get() = effectiveMajor?.let { it < targetLatest } == true

    fun formatSummary(): String {
        val pomPart = pomJavaVersion?.toString() ?: "inherited/unspecified"
        val ciPart = if (ciJavaVersions.isEmpty()) "none" else ciJavaVersions.distinct().sorted().joinToString(",")
        val advisory = when {
            upgradeReady -> "upgrade-ready (JDK $effectiveMajor -> JDK $targetLatest latest GA; LTS=$targetLts)"
            effectiveMajor != null -> "on JDK $effectiveMajor (latest GA=$targetLatest)"
            else -> "unknown (check parent POM)"
        }
        return "pom=$pomPart, ci=[$ciPart], status=$advisory"
    }
}

data class PerformanceHotspotEntry(
    val category: String,
    val relativePath: String,
    val packageName: String,
    val lineNumber: Int,
    val excerpt: String,
)

data class PerformanceHotspotSummary(
    val module: String,
    val entries: List<PerformanceHotspotEntry>,
) {
    val totalCount: Int get() = entries.size
    val countsByCategory: Map<String, Int>
        get() = entries.groupingBy { it.category }.eachCount()
    val roiScore: Int
        get() = entries.sumOf { ArcadeTaskDiscovery.hotspotWeight(it.category) }

    fun entriesForPackages(packages: Set<String>): List<PerformanceHotspotEntry> =
        if (packages.isEmpty()) entries else entries.filter { it.packageName in packages }

    fun countForPackages(packages: Set<String>): Int = entriesForPackages(packages).size

    fun roiScoreForPackages(packages: Set<String>): Int =
        entriesForPackages(packages).sumOf { ArcadeTaskDiscovery.hotspotWeight(it.category) }

    fun countsByCategoryForPackages(packages: Set<String>): Map<String, Int> =
        entriesForPackages(packages).groupingBy { it.category }.eachCount()
}

data class OptimizationTask(
    val taskId: String,
    val taskType: String, // "cycle" | "high_smell" | "medium_smell" | "performance"
    val module: String,
    val targetPackages: List<String>,
    val description: String,
    val branchName: String,
    val prTitle: String,
    val edgeSummary: String,
)

/**
 * Runs deterministic 2-Level ARCADE FQN analysis on a target repository and discovers
 * the highest-ROI tractable architectural optimization task (Level-2 cycles first, then high smells).
 */
object ArcadeTaskDiscovery {
    private val mapper: JsonMapper = JsonMapper.builder().build()

    /**
     * Module-level lock: when an open auto/arcade-* PR branch belongs to a task in module M,
     * every task in M is blocked (same-module PRs conflict after one of them merges, e.g. #35 -> #36).
     */
    fun blockedModulesByOpenBranches(
        allTasks: List<OptimizationTask>,
        openBranches: Set<String>,
    ): Set<String> = allTasks.filter { it.branchName in openBranches }.map { it.module }.toSet()
    private val PACKAGE_REGEX = Regex("^\\s*package\\s+([A-Za-z0-9_.]+)", RegexOption.MULTILINE)
    private val IMPORT_REGEX = Regex("^\\s*import\\s+([A-Za-z0-9_.]+)", RegexOption.MULTILINE)

    fun runArcadeSnapshot(repoDir: Path, timeoutSeconds: Long = 120): ArcadeRepoSnapshot {
        val script = repoDir.resolve("scripts/arcade_check.py")
        require(Files.exists(script)) { "Missing ARCADE checker script: $script" }

        val tmpOut = Files.createTempFile("arcade-snapshot-", ".json")
        try {
            val pb = ProcessBuilder(
                "uv",
                "run",
                "--with",
                "arcade-agent==0.4.2",
                "--with",
                "tree-sitter-kotlin",
                "--python",
                "3.12",
                "python3",
                "scripts/arcade_check.py",
                "--levels",
                "both",
                "--json-out",
                tmpOut.toAbsolutePath().toString(),
            )
            pb.directory(repoDir.toFile())
            val patchDir = repoDir.resolve("scripts/arcade_agent_patch")
            if (Files.isDirectory(patchDir)) {
                pb.environment()["PYTHONPATH"] = patchDir.toAbsolutePath().toString()
            }
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val output = proc.inputStream.bufferedReader().readText()
            val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                throw IllegalStateException("arcade_check.py timed out after ${timeoutSeconds}s")
            }
            if (proc.exitValue() != 0 || !Files.exists(tmpOut) || Files.size(tmpOut) == 0L) {
                throw IllegalStateException(
                    "arcade_check.py failed (exit=${proc.exitValue()}): ${output.takeLast(600)}",
                )
            }
            return parseArcadeJson(Files.readString(tmpOut))
        } finally {
            Files.deleteIfExists(tmpOut)
        }
    }

    fun parseArcadeJson(rawJson: String): ArcadeRepoSnapshot {
        val root = mapper.readTree(rawJson)
        val errors = root.path("errors").asInt(0)
        val warnings = root.path("warnings").asInt(0)
        val unmapped = root.path("unmapped_entities").asInt(0)
        val modules = mutableListOf<ArcadeModuleMetrics>()
        val pm = root.path("per_module")
        if (pm.isArray) {
            for (m in pm) {
                val modName = m.path("module").asString("").trim()
                if (modName.isEmpty()) continue
                val numEntities = m.path("num_entities").asInt(0)
                val smells = mutableListOf<ArcadeSmellEntry>()
                val smellsNode = m.path("smells")
                if (smellsNode.isArray) {
                    for (s in smellsNode) {
                        val comps = mutableListOf<String>()
                        val compNode = s.path("affected_components")
                        if (compNode.isArray) {
                            for (c in compNode) {
                                c.asString("").trim().takeIf { it.isNotEmpty() }?.let { comps += it }
                            }
                        }
                        smells += ArcadeSmellEntry(
                            smellType = s.path("smell_type").asString(""),
                            severity = s.path("severity").asString("medium"),
                            affectedComponents = comps,
                            description = s.path("description").asString(""),
                        )
                    }
                }
                modules += ArcadeModuleMetrics(modName, numEntities, smells)
            }
        }
        return ArcadeRepoSnapshot(
            specErrors = errors,
            specWarnings = warnings,
            unmappedEntities = unmapped,
            modules = modules,
        )
    }

    /**
     * Discovers candidate optimization tasks sorted by highest ROI:
     * 1. Tractable Level-2 Dependency Cycles (2..8 packages, smallest first).
     * 2. High-severity smells in compact modules (15..220 entities).
     * 3. High-severity single-package `Concern Overload` smells in mid-sized modules (221..800 entities)
     *    with per-package task IDs so one failing package cannot block siblings.
     * 4. Medium-severity single-package `Concern Overload` smells in compact modules (15..220 entities)
     *    to keep total smells dropping cleanly when higher-priority tasks are in cooldown.
     * 5a. Medium-severity single-package `Concern Overload` smells in mid-sized modules (221..800 entities).
     * 5b. High-severity single-package `Concern Overload` smells in large modules (801..2500 entities,
     *     sorted smallest entity count first) so the optimizer never stalls at 0 eligible tasks while
     *     high/total smells remain.
     */
    fun discoverTasks(
        repoDir: Path,
        snapshot: ArcadeRepoSnapshot,
        openBranches: Set<String> = emptySet(),
        cooldownTaskIds: Set<String> = emptySet(),
        branchPrefix: String = "auto/arcade-",
    ): List<OptimizationTask> {
        val cycleCandidates = mutableListOf<Triple<Int, ArcadeModuleMetrics, ArcadeSmellEntry>>()
        val smellCandidates = mutableListOf<Triple<Int, ArcadeModuleMetrics, ArcadeSmellEntry>>()
        val expandedHighCandidates = mutableListOf<Triple<Int, ArcadeModuleMetrics, ArcadeSmellEntry>>()
        val mediumSmellCandidates = mutableListOf<Triple<Int, ArcadeModuleMetrics, ArcadeSmellEntry>>()
        val tier5aMediumMidCandidates = mutableListOf<Triple<Int, ArcadeModuleMetrics, ArcadeSmellEntry>>()
        val tier5bHighLargeCandidates = mutableListOf<Triple<Int, ArcadeModuleMetrics, ArcadeSmellEntry>>()

        for (mod in snapshot.modules) {
            for (smell in mod.smells) {
                val isConcernOverload = smell.smellType.equals("Concern Overload", ignoreCase = true)
                when {
                    smell.smellType.equals("Dependency Cycle", ignoreCase = true) -> {
                        if (smell.affectedComponents.size in 2..8) {
                            cycleCandidates += Triple(smell.affectedComponents.size, mod, smell)
                        }
                    }
                    smell.severity.equals("high", ignoreCase = true) && mod.numEntities in 15..220 -> {
                        smellCandidates += Triple(mod.numEntities, mod, smell)
                    }
                    smell.severity.equals("high", ignoreCase = true) &&
                        isConcernOverload &&
                        smell.affectedComponents.size == 1 &&
                        mod.numEntities in 221..800 -> {
                        expandedHighCandidates += Triple(mod.numEntities, mod, smell)
                    }
                    smell.severity.equals("medium", ignoreCase = true) &&
                        isConcernOverload &&
                        smell.affectedComponents.size == 1 &&
                        mod.numEntities in 15..220 -> {
                        mediumSmellCandidates += Triple(mod.numEntities, mod, smell)
                    }
                    smell.severity.equals("medium", ignoreCase = true) &&
                        isConcernOverload &&
                        smell.affectedComponents.size == 1 &&
                        mod.numEntities in 221..800 -> {
                        tier5aMediumMidCandidates += Triple(mod.numEntities, mod, smell)
                    }
                    smell.severity.equals("high", ignoreCase = true) &&
                        isConcernOverload &&
                        smell.affectedComponents.size == 1 &&
                        mod.numEntities in 801..2500 -> {
                        tier5bHighLargeCandidates += Triple(mod.numEntities, mod, smell)
                    }
                }
            }
        }

        val tasks = mutableListOf<OptimizationTask>()
        val seenIds = mutableSetOf<String>()

        for ((_, mod, smell) in cycleCandidates.sortedWith(compareBy<Triple<Int, ArcadeModuleMetrics, ArcadeSmellEntry>> { it.first }.thenBy { it.second.numEntities })) {
            val slug = slugify(mod.module.substringAfterLast('/'))
            val taskId = "cycle-$slug"
            val branch = "$branchPrefix$taskId"
            if (taskId in seenIds || taskId in cooldownTaskIds || branch in openBranches) continue
            seenIds += taskId
            val edgeSummary = buildPackageEdgeSummary(repoDir, mod.module, smell.affectedComponents.toSet())
            val pkgListShort = smell.affectedComponents.joinToString(" <-> ") { it.substringAfterLast('.') }
            tasks += OptimizationTask(
                taskId = taskId,
                taskType = "cycle",
                module = mod.module,
                targetPackages = smell.affectedComponents,
                description = smell.description.ifBlank { "Dependency Cycle: ${smell.affectedComponents.joinToString(" <-> ")}" },
                branchName = branch,
                prTitle = "refactor(${mod.module.substringAfterLast('/')}): break Level-2 FQN cycle ($pkgListShort)",
                edgeSummary = edgeSummary,
            )
        }

        for ((_, mod, smell) in smellCandidates.sortedWith(compareBy<Triple<Int, ArcadeModuleMetrics, ArcadeSmellEntry>> { it.first }.thenBy { it.second.module })) {
            val slug = slugify(mod.module.substringAfterLast('/'))
            val kindSlug = slugify(smell.smellType).take(18)
            val taskId = "smell-$slug-$kindSlug"
            val branch = "$branchPrefix$taskId"
            if (taskId in seenIds || taskId in cooldownTaskIds || branch in openBranches) continue
            seenIds += taskId
            val pkgSummary = buildSmellFileSummary(repoDir, mod.module, smell.affectedComponents.toSet())
            tasks += OptimizationTask(
                taskId = taskId,
                taskType = "high_smell",
                module = mod.module,
                targetPackages = smell.affectedComponents,
                description = "${smell.smellType} [${smell.severity}]: ${smell.affectedComponents.joinToString(", ")}",
                branchName = branch,
                prTitle = "refactor(${mod.module.substringAfterLast('/')}): reduce ARCADE ${smell.smellType} smell",
                edgeSummary = pkgSummary,
            )
        }

        for ((_, mod, smell) in expandedHighCandidates.sortedWith(
            compareBy<Triple<Int, ArcadeModuleMetrics, ArcadeSmellEntry>> { it.first }
                .thenBy { it.second.module }
                .thenBy { it.third.affectedComponents.firstOrNull().orEmpty() },
        )) {
            val slug = slugify(mod.module.substringAfterLast('/'))
            val kindSlug = slugify(smell.smellType).take(18)
            val pkgSlug = slugify(smell.affectedComponents.firstOrNull().orEmpty().substringAfterLast('.')).take(16)
            val taskId = if (pkgSlug.isEmpty()) "smell-$slug-$kindSlug" else "smell-$slug-$kindSlug-$pkgSlug"
            val branch = "$branchPrefix$taskId"
            if (taskId in seenIds || taskId in cooldownTaskIds || branch in openBranches) continue
            seenIds += taskId
            val pkgSummary = buildSmellFileSummary(repoDir, mod.module, smell.affectedComponents.toSet())
            tasks += OptimizationTask(
                taskId = taskId,
                taskType = "high_smell",
                module = mod.module,
                targetPackages = smell.affectedComponents,
                description = "${smell.smellType} [${smell.severity}]: ${smell.affectedComponents.joinToString(", ")}",
                branchName = branch,
                prTitle = "refactor(${mod.module.substringAfterLast('/')}): reduce ARCADE ${smell.smellType} smell ($pkgSlug)",
                edgeSummary = pkgSummary,
            )
        }

        for ((_, mod, smell) in mediumSmellCandidates.sortedWith(
            compareBy<Triple<Int, ArcadeModuleMetrics, ArcadeSmellEntry>> { it.first }
                .thenBy { it.second.module }
                .thenBy { it.third.affectedComponents.firstOrNull().orEmpty() },
        ) + tier5aMediumMidCandidates.sortedWith(
            compareBy<Triple<Int, ArcadeModuleMetrics, ArcadeSmellEntry>> { it.first }
                .thenBy { it.second.module }
                .thenBy { it.third.affectedComponents.firstOrNull().orEmpty() },
        )) {
            val slug = slugify(mod.module.substringAfterLast('/'))
            val pkgSlug = slugify(smell.affectedComponents.firstOrNull().orEmpty().substringAfterLast('.')).take(16)
            val taskId = if (pkgSlug.isEmpty()) "med-$slug-concern" else "med-$slug-$pkgSlug"
            val branch = "$branchPrefix$taskId"
            if (taskId in seenIds || taskId in cooldownTaskIds || branch in openBranches) continue
            seenIds += taskId
            val pkgSummary = buildSmellFileSummary(repoDir, mod.module, smell.affectedComponents.toSet())
            tasks += OptimizationTask(
                taskId = taskId,
                taskType = "medium_smell",
                module = mod.module,
                targetPackages = smell.affectedComponents,
                description = "${smell.smellType} [${smell.severity}]: ${smell.affectedComponents.joinToString(", ")}",
                branchName = branch,
                prTitle = "refactor(${mod.module.substringAfterLast('/')}): reduce medium ARCADE ${smell.smellType} smell ($pkgSlug)",
                edgeSummary = pkgSummary,
            )
        }

        for ((_, mod, smell) in tier5bHighLargeCandidates.sortedWith(
            compareBy<Triple<Int, ArcadeModuleMetrics, ArcadeSmellEntry>> { it.first }
                .thenBy { it.second.module }
                .thenBy { it.third.affectedComponents.firstOrNull().orEmpty() },
        )) {
            val slug = slugify(mod.module.substringAfterLast('/'))
            val kindSlug = slugify(smell.smellType).take(18)
            val pkgSlug = slugify(smell.affectedComponents.firstOrNull().orEmpty().substringAfterLast('.')).take(16)
            val taskId = if (pkgSlug.isEmpty()) "smell-$slug-$kindSlug" else "smell-$slug-$kindSlug-$pkgSlug"
            val branch = "$branchPrefix$taskId"
            if (taskId in seenIds || taskId in cooldownTaskIds || branch in openBranches) continue
            seenIds += taskId
            val pkgSummary = buildSmellFileSummary(repoDir, mod.module, smell.affectedComponents.toSet())
            tasks += OptimizationTask(
                taskId = taskId,
                taskType = "high_smell",
                module = mod.module,
                targetPackages = smell.affectedComponents,
                description = "${smell.smellType} [${smell.severity}]: ${smell.affectedComponents.joinToString(", ")}",
                branchName = branch,
                prTitle = "refactor(${mod.module.substringAfterLast('/')}): reduce ARCADE ${smell.smellType} smell ($pkgSlug)",
                edgeSummary = pkgSummary,
            )
        }

        return tasks
    }

    internal fun buildPackageEdgeSummary(repoDir: Path, module: String, packages: Set<String>): String {
        val srcMain = repoDir.resolve(module).resolve("src/main")
        if (!Files.isDirectory(srcMain)) return "(no src/main directory found)"
        val edges = linkedMapOf<Pair<String, String>, MutableList<String>>()
        Files.walk(srcMain).use { stream ->
            stream.filter { it.isRegularFile() && (it.extension == "kt" || it.extension == "java") }
                .sorted()
                .forEach { file ->
                    val content = Files.readString(file)
                    val pkg = PACKAGE_REGEX.find(content)?.groupValues?.getOrNull(1) ?: return@forEach
                    if (pkg !in packages) return@forEach
                    val rel = repoDir.relativize(file).toString().replace('\\', '/')
                    for (m in IMPORT_REGEX.findAll(content)) {
                        val imp = m.groupValues[1]
                        for (target in packages) {
                            if (target != pkg && (imp == target || imp.startsWith("$target."))) {
                                edges.computeIfAbsent(pkg to target) { mutableListOf() } += "$rel imports $imp"
                            }
                        }
                    }
                }
        }
        if (edges.isEmpty()) return "(no direct import edges found)"
        return buildString {
            edges.entries.sortedBy { it.value.size }.forEach { (pair, list) ->
                appendLine("- `${pair.first}` -> `${pair.second}` (${list.size} import(s)):")
                list.take(8).forEach { appendLine("  - $it") }
                if (list.size > 8) appendLine("  - ... (+${list.size - 8} more)")
            }
        }.trim()
    }

    private fun buildSmellFileSummary(repoDir: Path, module: String, packages: Set<String>): String {
        val srcMain = repoDir.resolve(module).resolve("src/main")
        if (!Files.isDirectory(srcMain)) return "(no src/main directory found)"
        val matched = mutableListOf<String>()
        Files.walk(srcMain).use { stream ->
            stream.filter { it.isRegularFile() && (it.extension == "kt" || it.extension == "java") }
                .sorted()
                .forEach { file ->
                    val content = Files.readString(file)
                    val pkg = PACKAGE_REGEX.find(content)?.groupValues?.getOrNull(1) ?: return@forEach
                    if (packages.isEmpty() || pkg in packages) {
                        val rel = repoDir.relativize(file).toString().replace('\\', '/')
                        val lines = content.lineSequence().count()
                        matched += "- `$rel` (`$pkg`, $lines lines)"
                    }
                }
        }
        return if (matched.isEmpty()) "(no matching files)" else matched.take(25).joinToString("\n")
    }

    private val PERF_CHAINED_COLLECTION_REGEX =
        Regex("""\.(?:filter|map|flatMap)\s*\{[^\n]{1,120}\}\s*\.(?:filter|map|flatMap|firstOrNull|any|count|toList|toSet)\s*[({]""")
    private val PERF_REFLECTION_HOTPATH_REGEX =
        Regex("""\.(?:declaredMemberProperties|declaredFunctions|declaredFields|memberProperties)\b""")
    private val PERF_STRING_LOOP_CONCAT_REGEX =
        Regex("""(?:for\s*\(|while\s*\()[^\n]*\n(?:[^\n]*\n){0,4}[^\n]*\b\w+\s*\+=\s*(?:"|\$)""")

    /**
     * Deterministic, zero-dependency scanner for concrete JVM/Kotlin hot-path performance bottlenecks
     * inside a single Maven module's `src/main` tree.
     */
    fun scanModulePerformanceHotspots(repoDir: Path, module: String): PerformanceHotspotSummary {
        val srcMain = repoDir.resolve(module).resolve("src/main")
        if (!Files.isDirectory(srcMain)) return PerformanceHotspotSummary(module, emptyList())
        val findings = mutableListOf<PerformanceHotspotEntry>()
        Files.walk(srcMain).use { stream ->
            stream.filter { it.isRegularFile() && (it.extension == "kt" || it.extension == "java") }
                .sorted()
                .forEach { file ->
                    val content = runCatching { Files.readString(file) }.getOrNull() ?: return@forEach
                    val pkg = PACKAGE_REGEX.find(content)?.groupValues?.getOrNull(1) ?: module.substringAfterLast('/')
                    val rel = repoDir.relativize(file).toString().replace('\\', '/')
                    val lines = content.lines()
                    var inFunctionBody = false
                    var fnIndent = 0
                    lines.forEachIndexed { idx, rawLine ->
                        val s = rawLine.trim()
                        if (s.isEmpty() || s.startsWith("//") || s.startsWith("*") || s.startsWith("/*")) return@forEachIndexed
                        val indent = rawLine.takeWhile { it == ' ' || it == '\t' }.length
                        if (s.startsWith("companion object") || s.startsWith("object ") || s.startsWith("class ") || s.startsWith("interface ")) {
                            if (indent <= fnIndent) inFunctionBody = false
                        }
                        if (inFunctionBody && indent <= fnIndent && s.startsWith("}")) {
                            inFunctionBody = false
                        }
                        val isMethodDecl = (s.startsWith("fun ") || s.contains(" fun ")) && s.contains("(")
                        val isJavaMethodDecl = !isMethodDecl &&
                            (s.startsWith("public ") || s.startsWith("private ") || s.startsWith("protected ")) &&
                            s.contains("(") && !s.startsWith("private val ") && !s.startsWith("val ") &&
                            !s.contains(" class ") && !s.contains(" interface ")
                        if (isMethodDecl || isJavaMethodDecl) {
                            inFunctionBody = true
                            fnIndent = indent
                        }
                        val isClassConstant = s.startsWith("private val ") ||
                            s.startsWith("internal val ") ||
                            s.startsWith("private static final ") ||
                            s.startsWith("static final ") ||
                            (s.startsWith("val ") && (!inFunctionBody || indent <= fnIndent))
                        if (inFunctionBody &&
                            !isClassConstant &&
                            (s.contains("Regex(") || s.contains("Pattern.compile("))
                        ) {
                            findings += PerformanceHotspotEntry("regex_recompilation", rel, pkg, idx + 1, s.take(120))
                        }
                        if (inFunctionBody &&
                            !isClassConstant &&
                            (s.contains("ObjectMapper()") || s.contains("JsonMapper.builder()"))
                        ) {
                            findings += PerformanceHotspotEntry("mapper_allocation", rel, pkg, idx + 1, s.take(120))
                        }
                        if (PERF_CHAINED_COLLECTION_REGEX.containsMatchIn(rawLine)) {
                            findings += PerformanceHotspotEntry("chained_collection_alloc", rel, pkg, idx + 1, s.take(120))
                        }
                        if (PERF_REFLECTION_HOTPATH_REGEX.containsMatchIn(rawLine)) {
                            findings += PerformanceHotspotEntry("reflection_hotpath", rel, pkg, idx + 1, s.take(120))
                        }
                    }
                    for (m in PERF_STRING_LOOP_CONCAT_REGEX.findAll(content)) {
                        val lineNum = content.substring(0, m.range.first).count { it == '\n' } + 1
                        findings += PerformanceHotspotEntry(
                            "string_loop_concat",
                            rel,
                            pkg,
                            lineNum,
                            m.value.lineSequence().firstOrNull().orEmpty().trim().take(120),
                        )
                    }
                }
        }
        return PerformanceHotspotSummary(module, findings)
    }

    /** Minimum weighted ROI score required for a `(module, package)` candidate to enter the perf lane. */
    const val MIN_PERF_ROI_SCORE = 4

    /**
     * Weighted ROI score per JVM/Kotlin hotspot category so the performance lane prioritizes
     * high-cost allocations/reflection/regex/quadratic loops over low-impact collection chains.
     */
    fun hotspotWeight(category: String): Int = when (category) {
        "mapper_allocation" -> 10
        "reflection_hotpath" -> 8
        "regex_recompilation" -> 6
        "string_loop_concat" -> 5
        "chained_collection_alloc" -> 2
        else -> 1
    }

    /**
     * Discovers highest-ROI performance optimization tasks across modules in [snapshot], grouped by
     * `(module, package)`, filtered by [minRoiScore], and ranked by weighted ROI score and
     * high-impact hotspot count before tractable module size.
     */
    fun discoverPerformanceTasks(
        repoDir: Path,
        snapshot: ArcadeRepoSnapshot,
        openBranches: Set<String> = emptySet(),
        cooldownTaskIds: Set<String> = emptySet(),
        branchPrefix: String = OptimizerGoal.PERFORMANCE.branchPrefix,
        minRoiScore: Int = MIN_PERF_ROI_SCORE,
    ): List<OptimizationTask> {
        data class Candidate(
            val module: ArcadeModuleMetrics,
            val packageName: String,
            val entries: List<PerformanceHotspotEntry>,
            val roiScore: Int,
            val highImpactCount: Int,
        )

        val candidates = mutableListOf<Candidate>()
        for (mod in snapshot.modules) {
            val summary = scanModulePerformanceHotspots(repoDir, mod.module)
            if (summary.entries.isEmpty()) continue
            val byPkg = summary.entries.groupBy { it.packageName }
            for ((pkg, pkgEntries) in byPkg) {
                val roi = pkgEntries.sumOf { hotspotWeight(it.category) }
                if (roi < minRoiScore) continue
                val highImpact = pkgEntries.count { it.category != "chained_collection_alloc" }
                candidates += Candidate(mod, pkg, pkgEntries, roi, highImpact)
            }
        }

        // Prioritize highest weighted ROI and high-impact hotspots (mapper/reflection/regex/loop concat),
        // breaking ties toward tractable modules first.
        val sorted = candidates.sortedWith(
            compareByDescending<Candidate> { it.roiScore }
                .thenByDescending { it.highImpactCount }
                .thenBy { it.module.numEntities }
                .thenBy { it.module.module }
                .thenBy { it.packageName },
        )

        val tasks = mutableListOf<OptimizationTask>()
        val seenIds = mutableSetOf<String>()
        for (cand in sorted) {
            val modSlug = slugify(cand.module.module.substringAfterLast('/'))
            val pkgSlug = slugify(cand.packageName.substringAfterLast('.'))
            val taskId = "perf-$modSlug-$pkgSlug"
            val branch = "$branchPrefix$modSlug-$pkgSlug"
            if (taskId in seenIds || taskId in cooldownTaskIds || branch in openBranches) continue
            seenIds += taskId

            val catCounts = cand.entries.groupingBy { it.category }.eachCount()
            val topCategory = catCounts.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value * hotspotWeight(it.key) }.thenBy { it.key })
                .firstOrNull()?.key ?: "hotpath"
            val catSummary = catCounts.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value * hotspotWeight(it.key) }.thenBy { it.key })
                .joinToString(", ") { "${it.key}=${it.value}" }
            val hotspotList = buildString {
                cand.entries
                    .sortedByDescending { hotspotWeight(it.category) }
                    .take(20)
                    .forEach { e ->
                        appendLine("- [${e.category}, w=${hotspotWeight(e.category)}] `${e.relativePath}:${e.lineNumber}` — `${e.excerpt}`")
                    }
                if (cand.entries.size > 20) {
                    appendLine("- ... (+${cand.entries.size - 20} more hotspot(s) in package)")
                }
            }.trim()

            tasks += OptimizationTask(
                taskId = taskId,
                taskType = "performance",
                module = cand.module.module,
                targetPackages = listOf(cand.packageName),
                description = "Performance hot-path optimization (roi=${cand.roiScore}, ${cand.entries.size} signal(s): $catSummary) in `${cand.packageName}`",
                branchName = branch,
                prTitle = "perf(${cand.module.module.substringAfterLast('/')}): optimize $topCategory hot path ($pkgSlug)",
                edgeSummary = hotspotList,
            )
        }
        return tasks
    }

    private val JAVA_BLOCKING_EXECUTOR_REGEX =
        Regex("""Executors\.(?:newFixedThreadPool|newCachedThreadPool|newSingleThreadExecutor)\s*\(""")
    private val JAVA_LEGACY_JACKSON_V2_REGEX =
        Regex("""com\.fasterxml\.jackson\.(?:databind|core|module|dataformat)\.""")
    private val JAVA_JEP500_REFLECTION_REGEX =
        Regex("""\.setAccessible\s*\(\s*true\s*\)""")
    private val JAVA_LEGACY_HTTP_CLIENT_REGEX =
        Regex("""\bHttpURLConnection\b|\bRestTemplate\b|\bnew\s+URL\s*\(""")
    private val JAVA_RAW_THREAD_SPAWN_REGEX =
        Regex("""\bnew\s+Thread\s*\(|(?<![A-Za-z0-9_.])Thread\s*\(""")
    private val JAVA_VT_PINNING_REGEX =
        Regex("""\bsynchronized\s*\(|@Synchronized\b""")
    private val JAVA_THREAD_LOCAL_REGEX =
        Regex("""\bThreadLocal\b""")
    private val JAVA_LEGACY_DATE_TIME_REGEX =
        Regex("""\bSimpleDateFormat\b|\bjava\.util\.Calendar\b|\bnew\s+Date\s*\(""")
    private val JAVA_LEGACY_STRING_BUFFER_REGEX =
        Regex("""\bStringBuffer\b|\bStringTokenizer\b|\bVector\s*<|\bHashtable\s*<""")
    private val JAVA_COLLECT_TO_LIST_REGEX =
        Regex("""\.collect\s*\(\s*Collectors\.(?:toList|toUnmodifiableList)\s*\(\s*\)\s*\)""")
    private val JAVA_LEGACY_COLLECTIONS_WRAPPER_REGEX =
        Regex("""Collections\.(?:unmodifiableList|unmodifiableSet|unmodifiableMap|singletonList|emptyList)\s*\(""")
    private val POM_JAVA_VERSION_REGEX =
        Regex("""<(?:java\.version|maven\.compiler\.release|maven\.compiler\.target)>\s*(\d+)\s*</""")
    private val CI_JAVA_VERSION_REGEX =
        Regex("""java-version:\s*['"]?(\d+)['"]?""")

    private val HIGH_PRIORITY_JAVA_INFRA_CATEGORIES = setOf(
        "blocking_executor_pool",
        "legacy_jackson_v2",
        "jep500_set_accessible",
        "legacy_http_client",
        "raw_thread_spawn",
    )

    /** Minimum weighted ROI score required for a `(module, package)` candidate to enter the java-modern lane. */
    const val MIN_JAVA_MODERN_ROI_SCORE = 5

    /**
     * Weighted ROI score per modern-Java category, prioritizing infra/virtual threads,
     * native Jackson 3 JSON, JDK 26/27 JEP 500 reflection readiness, modern HTTP clients,
     * and VT-safety ahead of minor syntax polish.
     */
    fun javaModernWeight(category: String): Int = when (category) {
        "blocking_executor_pool" -> 15
        "legacy_jackson_v2" -> 12
        "jep500_set_accessible" -> 11
        "legacy_http_client" -> 10
        "raw_thread_spawn" -> 9
        "virtual_thread_pinning" -> 8
        "thread_local" -> 6
        "legacy_date_time" -> 5
        "legacy_string_buffer" -> 5
        "collect_to_list" -> 3
        "legacy_collections_wrapper" -> 3
        else -> 1
    }

    /**
     * Read-only inspection of target repository JDK baseline from root `pom.xml` and `.github/workflows` YAML files.
     * Dynamically reads `latest_ga` and `lts` from [checkpointPath] (default `triage-state/latest-checkpoint.json`)
     * when present, falling back to JDK 27 latest GA / JDK 25 LTS. Never modifies build/workflow files.
     */
    fun detectRepoJavaBaseline(
        repoDir: Path,
        checkpointPath: Path? = Path.of("triage-state/latest-checkpoint.json"),
    ): JavaInfraBaseline {
        val pomPath = repoDir.resolve("pom.xml")
        val pomVer = if (Files.isRegularFile(pomPath)) {
            val content = runCatching { Files.readString(pomPath) }.getOrNull().orEmpty()
            POM_JAVA_VERSION_REGEX.find(content)?.groupValues?.getOrNull(1)?.toIntOrNull()
        } else {
            null
        }
        val ciVersions = mutableListOf<Int>()
        val wfDir = repoDir.resolve(".github/workflows")
        if (Files.isDirectory(wfDir)) {
            Files.list(wfDir).use { stream ->
                stream.filter { it.isRegularFile() && (it.extension == "yml" || it.extension == "yaml") }
                    .sorted()
                    .forEach { wf ->
                        val text = runCatching { Files.readString(wf) }.getOrNull().orEmpty()
                        for (m in CI_JAVA_VERSION_REGEX.findAll(text)) {
                            m.groupValues[1].toIntOrNull()?.let { ciVersions += it }
                        }
                    }
            }
        }
        var targetLatest = 27
        var targetLts = 25
        if (checkpointPath != null && Files.isRegularFile(checkpointPath)) {
            runCatching {
                val node = mapper.readTree(Files.readString(checkpointPath))
                    .path("components")
                    .path("jdk_latest_ga")
                val lat = node.path("latest_ga").asInt(0)
                val lts = node.path("lts").asInt(0)
                if (lat >= 21) targetLatest = lat
                if (lts >= 21) targetLts = lts
            }
        }
        return JavaInfraBaseline(
            pomJavaVersion = pomVer,
            ciJavaVersions = ciVersions.distinct().sorted(),
            targetLatest = targetLatest,
            targetLts = targetLts,
        )
    }

    /**
     * Deterministic, zero-dependency scanner for modern-Java / virtual-thread / Jackson-3
     * modernization opportunities inside a single Maven module's `src/main` tree.
     * Note: intentionally leaves `com.fasterxml.jackson.annotation.*` untouched (retained in Jackson 3).
     */
    fun scanModuleJavaModernizationSignals(repoDir: Path, module: String): JavaModernSignalSummary {
        val srcMain = repoDir.resolve(module).resolve("src/main")
        if (!Files.isDirectory(srcMain)) return JavaModernSignalSummary(module, emptyList())
        val findings = mutableListOf<JavaModernSignalEntry>()
        Files.walk(srcMain).use { stream ->
            stream.filter { it.isRegularFile() && (it.extension == "kt" || it.extension == "java") }
                .sorted()
                .forEach { file ->
                    val content = runCatching { Files.readString(file) }.getOrNull() ?: return@forEach
                    val pkg = PACKAGE_REGEX.find(content)?.groupValues?.getOrNull(1) ?: module.substringAfterLast('/')
                    val rel = repoDir.relativize(file).toString().replace('\\', '/')
                    content.lines().forEachIndexed { idx, rawLine ->
                        val s = rawLine.trim()
                        if (s.isEmpty() || s.startsWith("//") || s.startsWith("*") || s.startsWith("/*")) return@forEachIndexed
                        val lineNo = idx + 1
                        val excerpt = s.take(120)
                        if (JAVA_BLOCKING_EXECUTOR_REGEX.containsMatchIn(s) &&
                            !s.contains("ofVirtual") &&
                            !s.contains("newVirtualThreadPerTaskExecutor")
                        ) {
                            findings += JavaModernSignalEntry("blocking_executor_pool", rel, pkg, lineNo, excerpt)
                        }
                        if (JAVA_LEGACY_JACKSON_V2_REGEX.containsMatchIn(s)) {
                            findings += JavaModernSignalEntry("legacy_jackson_v2", rel, pkg, lineNo, excerpt)
                        }
                        if (JAVA_JEP500_REFLECTION_REGEX.containsMatchIn(s)) {
                            findings += JavaModernSignalEntry("jep500_set_accessible", rel, pkg, lineNo, excerpt)
                        }
                        if (JAVA_LEGACY_HTTP_CLIENT_REGEX.containsMatchIn(s)) {
                            findings += JavaModernSignalEntry("legacy_http_client", rel, pkg, lineNo, excerpt)
                        }
                        val isThreadDecl = s.startsWith("class ") || s.startsWith("interface ") ||
                            s.startsWith("fun ") || s.contains(" fun ") || s.contains("class Thread")
                        if (!isThreadDecl && JAVA_RAW_THREAD_SPAWN_REGEX.containsMatchIn(s) &&
                            !s.contains("ofVirtual") &&
                            !s.contains("ofPlatform")
                        ) {
                            findings += JavaModernSignalEntry("raw_thread_spawn", rel, pkg, lineNo, excerpt)
                        }
                        if (JAVA_VT_PINNING_REGEX.containsMatchIn(s)) {
                            findings += JavaModernSignalEntry("virtual_thread_pinning", rel, pkg, lineNo, excerpt)
                        }
                        if (JAVA_THREAD_LOCAL_REGEX.containsMatchIn(s)) {
                            findings += JavaModernSignalEntry("thread_local", rel, pkg, lineNo, excerpt)
                        }
                        if (JAVA_LEGACY_DATE_TIME_REGEX.containsMatchIn(s)) {
                            findings += JavaModernSignalEntry("legacy_date_time", rel, pkg, lineNo, excerpt)
                        }
                        if (JAVA_LEGACY_STRING_BUFFER_REGEX.containsMatchIn(s)) {
                            findings += JavaModernSignalEntry("legacy_string_buffer", rel, pkg, lineNo, excerpt)
                        }
                        if (JAVA_COLLECT_TO_LIST_REGEX.containsMatchIn(s)) {
                            findings += JavaModernSignalEntry("collect_to_list", rel, pkg, lineNo, excerpt)
                        }
                        if (JAVA_LEGACY_COLLECTIONS_WRAPPER_REGEX.containsMatchIn(s)) {
                            findings += JavaModernSignalEntry("legacy_collections_wrapper", rel, pkg, lineNo, excerpt)
                        }
                    }
                }
        }
        return JavaModernSignalSummary(module, findings)
    }

    /**
     * Discovers highest-ROI modern Java tasks across modules in [snapshot], grouped by
     * `(module, package)`, filtered by [minRoiScore], and ranked by weighted ROI score and
     * infra/virtual-thread/JSON count before tractable module size.
     */
    fun discoverJavaModernizationTasks(
        repoDir: Path,
        snapshot: ArcadeRepoSnapshot,
        openBranches: Set<String> = emptySet(),
        cooldownTaskIds: Set<String> = emptySet(),
        branchPrefix: String = OptimizerGoal.JAVA_MODERNIZE.branchPrefix,
        minRoiScore: Int = MIN_JAVA_MODERN_ROI_SCORE,
    ): List<OptimizationTask> {
        data class Candidate(
            val module: ArcadeModuleMetrics,
            val packageName: String,
            val entries: List<JavaModernSignalEntry>,
            val roiScore: Int,
            val infraCount: Int,
        )

        val candidates = mutableListOf<Candidate>()
        for (mod in snapshot.modules) {
            val summary = scanModuleJavaModernizationSignals(repoDir, mod.module)
            if (summary.entries.isEmpty()) continue
            val byPkg = summary.entries.groupBy { it.packageName }
            for ((pkg, pkgEntries) in byPkg) {
                val roi = pkgEntries.sumOf { javaModernWeight(it.category) }
                if (roi < minRoiScore) continue
                val infraCount = pkgEntries.count { it.category in HIGH_PRIORITY_JAVA_INFRA_CATEGORIES }
                candidates += Candidate(mod, pkg, pkgEntries, roi, infraCount)
            }
        }

        // Prioritize packages with true infra/concurrency/native-JSON/HTTP signals first,
        // then weighted ROI score and infra count, breaking ties toward tractable modules.
        val sorted = candidates.sortedWith(
            compareByDescending<Candidate> { it.infraCount > 0 }
                .thenByDescending { it.roiScore }
                .thenByDescending { it.infraCount }
                .thenBy { it.module.numEntities }
                .thenBy { it.module.module }
                .thenBy { it.packageName },
        )

        val tasks = mutableListOf<OptimizationTask>()
        val seenIds = mutableSetOf<String>()
        for (cand in sorted) {
            val modSlug = slugify(cand.module.module.substringAfterLast('/'))
            val pkgSlug = slugify(cand.packageName.substringAfterLast('.'))
            val taskId = "java-$modSlug-$pkgSlug"
            val branch = "$branchPrefix$modSlug-$pkgSlug"
            if (taskId in seenIds || taskId in cooldownTaskIds || branch in openBranches) continue
            seenIds += taskId

            val catCounts = cand.entries.groupingBy { it.category }.eachCount()
            val topCategory = catCounts.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value * javaModernWeight(it.key) }.thenBy { it.key })
                .firstOrNull()?.key ?: "java_modern"
            val catSummary = catCounts.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value * javaModernWeight(it.key) }.thenBy { it.key })
                .joinToString(", ") { "${it.key}=${it.value}" }
            val signalList = buildString {
                cand.entries
                    .sortedByDescending { javaModernWeight(it.category) }
                    .take(20)
                    .forEach { e ->
                        appendLine("- [${e.category}, w=${javaModernWeight(e.category)}] `${e.relativePath}:${e.lineNumber}` — `${e.excerpt}`")
                    }
                if (cand.entries.size > 20) {
                    appendLine("- ... (+${cand.entries.size - 20} more signal(s) in package)")
                }
            }.trim()

            tasks += OptimizationTask(
                taskId = taskId,
                taskType = "java_modern",
                module = cand.module.module,
                targetPackages = listOf(cand.packageName),
                description = "Modern Java / VT / native JSON upgrade (roi=${cand.roiScore}, ${cand.entries.size} signal(s): $catSummary) in `${cand.packageName}`",
                branchName = branch,
                prTitle = "chore(${cand.module.module.substringAfterLast('/')}): modernize $topCategory ($pkgSlug)",
                edgeSummary = signalList,
            )
        }
        return tasks
    }

    private fun slugify(raw: String): String =
        raw.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
}
