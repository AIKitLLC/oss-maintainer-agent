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

import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import net.aikit.ossmaintainer.guard.Redactor
import net.aikit.ossmaintainer.rulite.RuliteKnowledgeEngine
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile

data class ToolResult(
    val ok: Boolean,
    val output: String,
    val isCompileError: Boolean = false,
    val isSpotlessError: Boolean = false,
)

data class DiffStats(
    val changedFiles: List<String>,
    val addedLines: Int,
    val deletedLines: Int,
) {
    val totalChangedLines: Int get() = addedLines + deletedLines
}

/**
 * Sandboxed tool executor operating strictly inside a target repository worktree.
 * Enforces path jailing, source-only edits, Apache-2.0 headers, zero secrets, and zero net-new
 * forbidden patterns so the LLM agent can iterate safely with real compiler + ARCADE feedback.
 */
class CodingWorkspaceTools(
    val repoRoot: Path,
    val allowedModulePrefix: String,
    private val env: Map<String, String> = System.getenv(),
    private val rulite: RuliteKnowledgeEngine? = null,
    private val codeGraphHandle: String? = null,
) {
    private val normalizedRoot: Path = repoRoot.toAbsolutePath().normalize()
    private val normalizedModulePrefix: String = allowedModulePrefix.trim('/').let { if (it.isEmpty()) "" else "$it/" }

    fun hasCodeGraph(): Boolean = rulite != null && codeGraphHandle != null

    fun graphLookup(name: String, exact: Boolean = false): ToolResult {
        val engine = rulite
        val handle = codeGraphHandle
        if (engine == null || handle == null) {
            return ToolResult(false, "rul-sqlite codegraph sidecar is not active; use search_code instead.")
        }
        val q = name.trim()
        if (q.length < 2) return ToolResult(false, "ERROR: name must be at least 2 characters")
        return try {
            val hits = engine.lookupSymbols(handle, q, exact = exact)
            if (hits.isEmpty()) {
                ToolResult(true, "No codegraph symbols matching '$q'")
            } else {
                val lines = hits.take(40).joinToString("\n") { h ->
                    val where = if (h.line > 0) "${h.path}:${h.line}" else h.path
                    "[${h.kind}] ${h.name} ($where) fan_in=${h.fanIn} fan_out=${h.fanOut}"
                }
                ToolResult(true, lines)
            }
        } catch (e: KillSwitchEngaged) {
            throw e
        } catch (e: Exception) {
            ToolResult(false, "ERROR in graph_lookup: ${Redactor.excerpt(e.message ?: e.javaClass.simpleName, 160)}")
        }
    }

    fun graphBlastRadius(query: String, k: Int = 5, hops: Int = 2): ToolResult {
        val engine = rulite
        val handle = codeGraphHandle
        if (engine == null || handle == null) {
            return ToolResult(false, "rul-sqlite codegraph sidecar is not active; use search_code instead.")
        }
        val q = query.trim()
        if (q.length < 2) return ToolResult(false, "ERROR: query must be at least 2 characters")
        return try {
            val res = engine.blastRadius(handle, q, k = k.coerceIn(1, 20), hops = hops.coerceIn(0, 4))
            if (res.nodes.isEmpty()) {
                ToolResult(true, "No codegraph blast radius hits for '$q'")
            } else {
                val header = "Affected=${res.affectedNodeCount} (seeds=${res.seedCount}):"
                val lines = res.nodes.take(35).joinToString("\n") { h ->
                    val where = if (h.line > 0) "${h.path}:${h.line}" else h.path
                    "[${h.kind}] ${h.name} ($where)"
                }
                ToolResult(true, "$header\n$lines")
            }
        } catch (e: KillSwitchEngaged) {
            throw e
        } catch (e: Exception) {
            ToolResult(false, "ERROR in graph_blast_radius: ${Redactor.excerpt(e.message ?: e.javaClass.simpleName, 160)}")
        }
    }

    fun semanticCodeSearch(query: String, k: Int = 8, kinds: List<String>? = null): ToolResult {
        val engine = rulite
        val handle = codeGraphHandle
        if (engine == null || handle == null) {
            return ToolResult(false, "rul-sqlite codegraph sidecar is not active; use search_code instead.")
        }
        val q = query.trim()
        if (q.length < 2) return ToolResult(false, "ERROR: query must be at least 2 characters")
        return try {
            val hits = engine.semanticCodeSearch(handle, q, k = k.coerceIn(1, 25), kinds = kinds)
            if (hits.isEmpty()) {
                ToolResult(true, "No semantic code matches for '$q'")
            } else {
                val lines = hits.joinToString("\n") { h ->
                    val where = if (h.line > 0) "${h.path}:${h.line}" else h.path
                    "[${h.kind}] ${h.name} ($where)"
                }
                ToolResult(true, lines)
            }
        } catch (e: KillSwitchEngaged) {
            throw e
        } catch (e: Exception) {
            ToolResult(false, "ERROR in semantic_search: ${Redactor.excerpt(e.message ?: e.javaClass.simpleName, 160)}")
        }
    }

    fun listFiles(relDir: String, maxResults: Int = 60): ToolResult {
        val dir = resolveReadPath(relDir) ?: return ToolResult(false, "ERROR: Invalid or out-of-bounds directory '$relDir'")
        if (!Files.isDirectory(dir)) return ToolResult(false, "ERROR: Not a directory: '$relDir'")
        val limit = maxResults.coerceIn(1, 120)
        val out = mutableListOf<String>()
        Files.walk(dir).use { stream ->
            stream.filter { it.isRegularFile() && !isIgnoredPath(it) }
                .sorted()
                .limit(limit.toLong())
                .forEach { p ->
                    out += normalizedRoot.relativize(p).toString().replace('\\', '/')
                }
        }
        return ToolResult(true, if (out.isEmpty()) "(empty)" else out.joinToString("\n"))
    }

    fun searchCode(query: String, pathPrefix: String = ""): ToolResult {
        val q = query.trim()
        if (q.length < 2) return ToolResult(false, "ERROR: query must be at least 2 characters")
        val base = if (pathPrefix.isBlank()) normalizedRoot else {
            resolveReadPath(pathPrefix) ?: return ToolResult(false, "ERROR: Invalid pathPrefix '$pathPrefix'")
        }
        if (!Files.exists(base)) return ToolResult(false, "ERROR: Path not found: '$pathPrefix'")

        val matches = mutableListOf<String>()
        Files.walk(base).use { stream ->
            for (p in stream) {
                if (matches.size >= 45) break
                if (!p.isRegularFile() || isIgnoredPath(p)) continue
                val ext = p.extension.lowercase()
                if (ext !in setOf("kt", "java", "xml", "yml", "yaml", "properties")) continue
                val rel = normalizedRoot.relativize(p).toString().replace('\\', '/')
                val lines = try {
                    Files.readAllLines(p)
                } catch (_: Exception) {
                    continue
                }
                lines.forEachIndexed { idx, line ->
                    if (matches.size < 45 && line.contains(q)) {
                        matches += "$rel:${idx + 1}: ${line.trim().take(160)}"
                    }
                }
            }
        }
        return ToolResult(
            true,
            if (matches.isEmpty()) "No matches for '$q'" else matches.joinToString("\n"),
        )
    }

    fun readFile(relPath: String, startLine: Int = 1, endLine: Int = 160): ToolResult {
        val target = resolveReadPath(relPath) ?: return ToolResult(false, "ERROR: Invalid path '$relPath'")
        if (!Files.isRegularFile(target)) return ToolResult(false, "ERROR: File not found: '$relPath'")
        val allLines = Files.readAllLines(target)
        val total = allLines.size
        val s = startLine.coerceIn(1, maxOf(1, total))
        val e = endLine.coerceIn(s, minOf(total, s + 199))
        val body = buildString {
            appendLine("FILE: $relPath (lines $s..$e of $total)")
            for (i in s..e) {
                appendLine("${i.toString().padStart(4)}: ${allLines[i - 1]}")
            }
        }
        return ToolResult(true, body.trimEnd())
    }

    fun editFile(relPath: String, search: String, replace: String): ToolResult {
        val target = resolveWriteSourcePath(relPath)
            ?: return ToolResult(false, "ERROR: Write disallowed for '$relPath' (must be Kotlin/Java inside module '$allowedModulePrefix')")
        if (!Files.isRegularFile(target)) return ToolResult(false, "ERROR: File does not exist: '$relPath'")
        if (search.isEmpty()) return ToolResult(false, "ERROR: search string must not be empty")
        if (Redactor.redact(replace) != replace) {
            return ToolResult(false, "ERROR: Potential secret pattern detected in replacement")
        }

        val current = Files.readString(target)
        val firstIdx = current.indexOf(search)
        if (firstIdx < 0) return ToolResult(false, "ERROR: Exact search block not found in '$relPath'. Call read_file to inspect exact text.")
        if (current.indexOf(search, firstIdx + 1) >= 0) {
            return ToolResult(false, "ERROR: search block matched multiple times in '$relPath'. Include more surrounding context.")
        }

        val netNewBlockers = checkNetNewForbiddenPatterns(removedText = search, addedText = replace)
        if (netNewBlockers.isNotEmpty()) {
            return ToolResult(false, "ERROR: Blocked net-new forbidden pattern(s): ${netNewBlockers.joinToString(", ")}")
        }

        val updated = current.replaceFirst(search, replace)
        val imports = updated.lineSequence().map { it.trim() }.filter { it.startsWith("import ") }.toList()
        if (imports.size != imports.toSet().size) {
            return ToolResult(false, "ERROR: Edit would introduce duplicate import lines in '$relPath'")
        }

        Files.writeString(target, updated)
        return ToolResult(true, "OK: Updated '$relPath' (${updated.lineSequence().count()} lines)")
    }

    fun createFile(relPath: String, content: String): ToolResult {
        val target = resolveWriteSourcePath(relPath)
            ?: return ToolResult(false, "ERROR: Write disallowed for '$relPath' (must be Kotlin/Java inside module '$allowedModulePrefix')")
        if (content.isBlank()) return ToolResult(false, "ERROR: content must not be blank")
        if (Redactor.redact(content) != content) {
            return ToolResult(false, "ERROR: Potential secret pattern detected in new file content")
        }
        if (relPath.endsWith(".kt") && !content.contains("Apache License, Version 2.0")) {
            return ToolResult(false, "ERROR: New Kotlin file '$relPath' must include Apache License, Version 2.0 header")
        }
        val imports = content.lineSequence().map { it.trim() }.filter { it.startsWith("import ") }.toList()
        if (imports.size != imports.toSet().size) {
            return ToolResult(false, "ERROR: New file '$relPath' contains duplicate import lines")
        }
        Files.createDirectories(target.parent)
        Files.writeString(target, content)
        return ToolResult(true, "OK: Created '$relPath' (${content.lineSequence().count()} lines)")
    }

    fun deleteFile(relPath: String): ToolResult {
        val target = resolveWriteSourcePath(relPath)
            ?: return ToolResult(false, "ERROR: Delete disallowed for '$relPath'")
        if (relPath.contains("/src/test/")) {
            return ToolResult(false, "ERROR: Deleting test files is strictly prohibited: '$relPath'")
        }
        if (!Files.isRegularFile(target)) return ToolResult(false, "ERROR: File not found: '$relPath'")
        Files.delete(target)
        return ToolResult(true, "OK: Deleted '$relPath'")
    }

    private fun mavenBaseCommand(): List<String> {
        val cmd = mutableListOf("mvn", "-B", "-ntp")
        if (System.getenv("OSM_MAVEN_OFFLINE")?.equals("true", ignoreCase = true) == true) {
            cmd += "-o"
        }
        val settingsPath = System.getenv("OSM_MAVEN_SETTINGS")?.trim().orEmpty()
        if (settingsPath.isNotEmpty() && Files.isRegularFile(Path.of(settingsPath))) {
            cmd += listOf("-s", settingsPath)
        }
        return cmd
    }

    fun runSpotlessApply(module: String): ToolResult {
        val safeMod = allowedModulePrefix.trim().ifEmpty { module.trim() }
        if (!isValidMavenModule(safeMod)) return ToolResult(false, "ERROR: Invalid module '$safeMod'")
        val res = runProcess(
            mavenBaseCommand() + listOf("-pl", safeMod, "spotless:apply", "-Dmaven.gitcommitid.skip=true"),
            timeoutSec = 180,
        )
        return ToolResult(
            ok = res.first == 0,
            output = if (res.first == 0) "OK: spotless:apply succeeded for $safeMod" else "spotless:apply failed (exit=${res.first}):\n${tailLines(res.second, 35)}",
        )
    }

    fun runMavenVerify(module: String): ToolResult {
        val safeMod = allowedModulePrefix.trim().ifEmpty { module.trim() }
        if (!isValidMavenModule(safeMod)) return ToolResult(false, "ERROR: Invalid module '$safeMod'")
        val res = runProcess(
            mavenBaseCommand() + listOf(
                "-pl",
                safeMod,
                "clean",
                "test",
                "spotless:check",
                "-DfailIfNoTests=false",
                "-Dmaven.gitcommitid.skip=true",
            ),
            timeoutSec = 360,
        )
        if (res.first == 0) {
            val summary = res.second.lineSequence()
                .filter { it.contains("Tests run:") || it.contains("BUILD SUCCESS") || it.contains("Spotless") }
                .toList()
                .takeLast(8)
                .joinToString("\n")
            return ToolResult(true, "PASS: Maven test + spotless:check succeeded for $safeMod\n$summary")
        }
        val isSpotless = res.second.contains("spotless", ignoreCase = true) && !res.second.contains("COMPILATION ERROR")
        val errorLines = res.second.lineSequence()
            .filter {
                it.startsWith("[ERROR]") || it.contains("error:") || it.contains("Unresolved reference") ||
                    it.contains("Failures:") || it.contains("spotless", ignoreCase = true)
            }
            .toList()
            .takeLast(45)
            .joinToString("\n")
            .ifBlank { tailLines(res.second, 45) }
        return ToolResult(
            ok = false,
            output = "FAIL (exit=${res.first}) on $safeMod:\n$errorLines",
            isCompileError = !isSpotless,
            isSpotlessError = isSpotless,
        )
    }

    /**
     * Compiles all downstream Maven modules that depend on [module] (`-pl <module> -amd test-compile`)
     * to guarantee moving/aliasing Kotlin/Java types breaks ZERO cross-module callers before PR creation.
     */
    fun runDownstreamCompileCheck(module: String): ToolResult {
        val safeMod = allowedModulePrefix.trim().ifEmpty { module.trim() }
        if (!isValidMavenModule(safeMod)) return ToolResult(false, "ERROR: Invalid module '$safeMod'")
        val res = runProcess(
            mavenBaseCommand() + listOf(
                "-pl",
                safeMod,
                "-amd",
                "clean",
                "test-compile",
                "-Dmaven.gitcommitid.skip=true",
            ),
            timeoutSec = 420,
        )
        if (res.first == 0) {
            return ToolResult(true, "PASS: Downstream dependent modules compiled cleanly (-pl $safeMod -amd test-compile)")
        }
        val errorLines = res.second.lineSequence()
            .filter { it.startsWith("[ERROR]") || it.contains("error:") || it.contains("Unresolved reference") || it.contains("cannot find symbol") }
            .toList()
            .takeLast(45)
            .joinToString("\n")
            .ifBlank { tailLines(res.second, 45) }
        return ToolResult(
            ok = false,
            output = "FAIL (exit=${res.first}) downstream compile (-pl $safeMod -amd test-compile):\n$errorLines",
            isCompileError = true,
        )
    }

    fun runArcadeCheck(baseline: ArcadeRepoSnapshot, targetModule: String): Pair<ToolResult, ArcadeRepoSnapshot?> = try {
        val snap = ArcadeTaskDiscovery.runArcadeSnapshot(normalizedRoot)
        val beforeMod = baseline.moduleMetrics(targetModule)
        val afterMod = snap.moduleMetrics(targetModule)
        val improved = isStrictArcadeImprovement(baseline, snap)
        val msg = buildString {
            appendLine("ARCADE Check: ${if (improved) "IMPROVED & PASS" else "NO_IMPROVEMENT_OR_REGRESSION"}")
            appendLine("- Spec errors: ${snap.specErrors} (must be 0), warnings: ${snap.specWarnings}, unmapped: ${snap.unmappedEntities} (must be 0)")
            appendLine("- Repo Level-2 Cycles: ${baseline.totalCycles} -> ${snap.totalCycles}")
            appendLine("- Repo Level-2 High Smells: ${baseline.totalHighSmells} -> ${snap.totalHighSmells}")
            appendLine("- Repo Level-2 Total Smells: ${baseline.totalSmells} -> ${snap.totalSmells}")
            if (beforeMod != null && afterMod != null) {
                appendLine("- Target module `$targetModule`: cycles ${beforeMod.cycleCount}->${afterMod.cycleCount}, high ${beforeMod.highSmellCount}->${afterMod.highSmellCount}, total ${beforeMod.totalSmellCount}->${afterMod.totalSmellCount}")
                afterMod.smells.forEach { s ->
                    appendLine("  - [${s.severity}] ${s.smellType}: ${s.affectedComponents.joinToString(", ")}")
                }
            }
        }
        ToolResult(improved, msg.trim()) to snap
    } catch (e: Exception) {
        ToolResult(false, "ERROR running ARCADE check: ${Redactor.excerpt(e.message ?: e.javaClass.simpleName, 240)}") to null
    }

    fun gitDiffStats(): DiffStats {
        val statusRes = runProcess(listOf("git", "status", "--porcelain"), timeoutSec = 15)
        val files = statusRes.second.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { line -> line.substring(2).trim().substringAfter(" -> ") }
            .toList()
        val numstat = runProcess(listOf("git", "diff", "--numstat"), timeoutSec = 15).second
        var added = 0
        var deleted = 0
        for (line in numstat.lineSequence()) {
            val parts = line.split('\t')
            if (parts.size >= 2) {
                added += parts[0].toIntOrNull() ?: 0
                deleted += parts[1].toIntOrNull() ?: 0
            }
        }
        // Also count untracked created files
        for (line in statusRes.second.lineSequence()) {
            if (line.startsWith("?? ")) {
                val rel = line.removePrefix("?? ").trim()
                val p = normalizedRoot.resolve(rel)
                if (Files.isRegularFile(p)) {
                    added += Files.readAllLines(p).size
                }
            }
        }
        return DiffStats(files, added, deleted)
    }

    fun gitDiffSummary(): ToolResult {
        val stats = gitDiffStats()
        return ToolResult(
            true,
            "Changed files (${stats.changedFiles.size}): ${stats.changedFiles.joinToString(", ")} | +${stats.addedLines}/-${stats.deletedLines} (total ${stats.totalChangedLines} lines)",
        )
    }

    private fun resolveReadPath(relPath: String): Path? {
        if (relPath.contains("..") || relPath.startsWith("/")) return null
        val candidate = normalizedRoot.resolve(relPath).normalize()
        if (!candidate.startsWith(normalizedRoot)) return null
        val rel = normalizedRoot.relativize(candidate).toString().replace('\\', '/')
        if (rel.startsWith(".git/") || rel == ".git") return null
        return candidate
    }

    private fun resolveWriteSourcePath(relPath: String): Path? {
        val p = resolveReadPath(relPath) ?: return null
        val normRel = normalizedRoot.relativize(p).toString().replace('\\', '/')
        if (normalizedModulePrefix.isNotEmpty() && !normRel.startsWith(normalizedModulePrefix)) return null
        if (!ALLOWED_SOURCE_PATH.matches(normRel)) return null
        return p
    }

    private fun isIgnoredPath(path: Path): Boolean {
        val rel = normalizedRoot.relativize(path).toString().replace('\\', '/')
        return rel.startsWith(".git/") || rel.contains("/target/") || rel.startsWith("target/") ||
            rel.contains("/node_modules/") || rel.startsWith(".arcade")
    }

    private fun isValidMavenModule(module: String): Boolean =
        Regex("^[A-Za-z0-9._/-]+$").matches(module) && !module.contains("..")

    private fun runProcess(cmd: List<String>, timeoutSec: Long): Pair<Int, String> {
        val pb = ProcessBuilder(cmd)
        pb.directory(normalizedRoot.toFile())
        pb.redirectErrorStream(true)
        resolveJava21Home()?.let { jh ->
            pb.environment()["JAVA_HOME"] = jh
            pb.environment()["PATH"] = "$jh/bin:${pb.environment()["PATH"].orEmpty()}"
        }
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().readText()
        val ok = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!ok) {
            proc.destroyForcibly()
            return -1 to "Process timed out after ${timeoutSec}s:\n${tailLines(out, 25)}"
        }
        return proc.exitValue() to out
    }

    private fun resolveJava21Home(): String? {
        val existing = env["JAVA_HOME"]?.trim().orEmpty()
        if (existing.contains("21")) return existing
        val javaHomeExec = Path.of("/usr/libexec/java_home")
        if (Files.isExecutable(javaHomeExec)) {
            return try {
                val p = ProcessBuilder("/usr/libexec/java_home", "-v", "21").start()
                val res = p.inputStream.bufferedReader().readText().trim()
                if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0 && res.isNotEmpty()) res else null
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    private fun tailLines(text: String, n: Int): String =
        text.lineSequence().toList().takeLast(n).joinToString("\n")

    companion object {
        private val ALLOWED_SOURCE_PATH =
            Regex("^([A-Za-z0-9._-]+/)*src/(main|test)/(kotlin|java)/[A-Za-z0-9._/-]+\\.(kt|java)$")

        private val FORBIDDEN_PATTERNS: List<Pair<String, Regex>> = listOf(
            "@Disabled/@Ignore" to Regex("@(Disabled|Ignore)\\b"),
            "TODO/FIXME" to Regex("\\b(TODO|FIXME)\\b"),
            "System.exit" to Regex("\\bSystem\\.exit\\s*\\("),
            "Runtime.getRuntime" to Regex("\\bRuntime\\.getRuntime\\s*\\("),
            "ProcessBuilder" to Regex("\\bProcessBuilder\\s*\\("),
        )

        fun isStrictArcadeImprovement(before: ArcadeRepoSnapshot, after: ArcadeRepoSnapshot): Boolean {
            if (after.specErrors > 0 || after.unmappedEntities > 0) return false
            if (after.specWarnings > before.specWarnings) return false
            if (after.totalCycles > before.totalCycles) return false
            if (after.totalHighSmells > before.totalHighSmells) return false
            if (after.totalSmells > before.totalSmells) return false
            // Zero per-module regression across the entire repository
            val beforeByMod = before.modules.associateBy { it.module }
            for (afterMod in after.modules) {
                val prev = beforeByMod[afterMod.module] ?: continue
                if (afterMod.cycleCount > prev.cycleCount) return false
                if (afterMod.highSmellCount > prev.highSmellCount) return false
                if (afterMod.totalSmellCount > prev.totalSmellCount) return false
            }
            return after.totalCycles < before.totalCycles ||
                after.totalHighSmells < before.totalHighSmells ||
                after.totalSmells < before.totalSmells
        }

        fun checkNetNewForbiddenPatterns(removedText: String, addedText: String): List<String> {
            val removedCounts = mutableMapOf<String, Int>()
            removedText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
                removedCounts[line] = (removedCounts[line] ?: 0) + 1
            }
            val found = mutableListOf<String>()
            for (rawLine in addedText.lineSequence()) {
                val trimmed = rawLine.trim()
                val prev = removedCounts[trimmed] ?: 0
                if (prev > 0) {
                    removedCounts[trimmed] = prev - 1
                    continue
                }
                for ((label, regex) in FORBIDDEN_PATTERNS) {
                    if (regex.containsMatchIn(rawLine)) {
                        found += label
                    }
                }
            }
            return found.distinct()
        }
    }
}
