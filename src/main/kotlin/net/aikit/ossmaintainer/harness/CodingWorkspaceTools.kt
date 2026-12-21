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

import com.embabel.agent.tools.file.PatternSearch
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
    private val inModuleMetaInfFqns: Map<String, String> by lazy { discoverInModuleMetaInfRegistrations() }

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

    fun searchCode(
        query: String,
        pathPrefix: String = "",
        glob: String = "",
        regex: Boolean = false,
        maxResults: Int = DEFAULT_SEARCH_MAX_RESULTS,
    ): ToolResult {
        val q = query.trim()
        if (q.length < 2) return ToolResult(false, "ERROR: query must be at least 2 characters")
        val base = if (pathPrefix.isBlank()) normalizedRoot else {
            resolveReadPath(pathPrefix) ?: return ToolResult(false, "ERROR: Invalid pathPrefix '$pathPrefix'")
        }
        if (!Files.exists(base)) return ToolResult(false, "ERROR: Path not found: '$pathPrefix'")

        val compiledRegex = if (regex) {
            try {
                Regex(q)
            } catch (e: Exception) {
                return ToolResult(false, "ERROR: Invalid regex '$q': ${e.message}")
            }
        } else {
            null
        }
        val cleanGlob = glob.trim().replace('\\', '/')
        val globMatcher = if (cleanGlob.isNotEmpty()) UpstreamGlobMatcher(normalizedRoot.toString()) else null
        val limit = maxResults.coerceIn(1, 200)

        val matches = mutableListOf<String>()
        Files.walk(base).use { stream ->
            for (p in stream) {
                if (matches.size >= limit) break
                if (!p.isRegularFile() || isIgnoredPath(p)) continue
                val ext = p.extension.lowercase()
                if (ext !in setOf("kt", "java", "xml", "yml", "yaml", "properties")) continue
                val rel = normalizedRoot.relativize(p).toString().replace('\\', '/')
                if (globMatcher != null && !globMatcher.matches(rel, cleanGlob)) continue
                val lines = try {
                    Files.readAllLines(p)
                } catch (_: Exception) {
                    continue
                }
                lines.forEachIndexed { idx, line ->
                    val hit = if (compiledRegex != null) compiledRegex.containsMatchIn(line) else line.contains(q)
                    if (matches.size < limit && hit) {
                        matches += "$rel:${idx + 1}: ${line.trim().take(180)}"
                    }
                }
            }
        }
        return ToolResult(
            true,
            if (matches.isEmpty()) "No matches for '$q'" else matches.joinToString("\n"),
        )
    }

    fun readFile(relPath: String, startLine: Int = 1, endLine: Int = DEFAULT_READ_LINES): ToolResult {
        val target = resolveReadPath(relPath) ?: return ToolResult(false, "ERROR: Invalid path '$relPath'")
        if (!Files.isRegularFile(target)) return ToolResult(false, "ERROR: File not found: '$relPath'")
        val allLines = Files.readAllLines(target)
        val total = allLines.size
        val s = startLine.coerceIn(1, maxOf(1, total))
        val e = endLine.coerceIn(s, minOf(total, s + DEFAULT_READ_LINES - 1))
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
        inModuleMetaInfFqns.size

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
        val registered = findRegisteredMetaInfSymbol(target, relPath, Files.readString(target))
        if (registered != null) {
            return ToolResult(
                false,
                "ERROR: Cannot delete '$relPath' because '${registered.first}' is reflectively registered in '${registered.second}' (Spring/ServiceLoader SPI contract).",
            )
        }
        Files.delete(target)
        return ToolResult(true, "OK: Deleted '$relPath'")
    }

    /**
     * Atomically relocates a Kotlin/Java source file inside the allowed module, updates its
     * `package` declaration, rewrites in-module imports (and adds explicit imports to same-package
     * siblings referencing moved symbols), and reports any external-module callers without modifying them.
     */
    fun moveFile(fromPath: String, toPath: String, updateImports: Boolean = true): ToolResult {
        val src = resolveWriteSourcePath(fromPath)
            ?: return ToolResult(false, "ERROR: Source move disallowed for '$fromPath' (must be Kotlin/Java inside module '$allowedModulePrefix')")
        val dst = resolveWriteSourcePath(toPath)
            ?: return ToolResult(false, "ERROR: Destination move disallowed for '$toPath' (must be Kotlin/Java inside module '$allowedModulePrefix')")
        if (fromPath.contains("/src/test/")) {
            return ToolResult(false, "ERROR: Moving test files is strictly prohibited: '$fromPath'")
        }
        if (src == dst) {
            return ToolResult(false, "ERROR: Source and destination paths are identical: '$fromPath'")
        }
        if (!Files.isRegularFile(src)) {
            return ToolResult(false, "ERROR: File not found: '$fromPath'")
        }
        if (Files.exists(dst)) {
            return ToolResult(false, "ERROR: Destination already exists: '$toPath'")
        }

        val originalContent = Files.readString(src)
        val oldPkg = extractPackageName(originalContent) ?: derivePackageFromPath(fromPath)
        val newPkg = derivePackageFromPath(toPath)
        val registered = findRegisteredMetaInfSymbol(src, fromPath, originalContent)
        if (registered != null) {
            val srcStem = src.fileName.toString().substringBeforeLast('.')
            val dstStem = dst.fileName.toString().substringBeforeLast('.')
            val packageChanges = oldPkg != newPkg
            val javaClassRename = fromPath.endsWith(".java") && srcStem != dstStem && registered.first == "$oldPkg.$srcStem"
            if (packageChanges || javaClassRename) {
                return ToolResult(
                    false,
                    "ERROR: Cannot move '$fromPath' to '$toPath' because '${registered.first}' is reflectively registered in '${registered.second}' (Spring/ServiceLoader SPI contract). Keep '${registered.first}' in package '${oldPkg ?: ""}' and extract internal helper classes instead.",
                )
            }
        }
        val isKotlin = fromPath.endsWith(".kt") && toPath.endsWith(".kt")
        val symbols = if (isKotlin) extractTopLevelSymbols(originalContent) else emptyList()

        val movedContent = if (updateImports && oldPkg != null && newPkg != null && oldPkg != newPkg) {
            val pkgUpdated = replacePackageDeclaration(originalContent, oldPkg, newPkg, isKotlin)
            if (symbols.isNotEmpty()) rewriteMovedSymbolImports(pkgUpdated, oldPkg, newPkg, symbols).first else pkgUpdated
        } else {
            originalContent
        }

        Files.createDirectories(dst.parent)
        Files.move(src, dst)
        if (movedContent != originalContent) {
            Files.writeString(dst, movedContent)
        }

        if (!updateImports || oldPkg == null || newPkg == null || oldPkg == newPkg) {
            return ToolResult(true, "OK: Moved '$fromPath' -> '$toPath'")
        }

        val updatedInModule = mutableListOf<String>()
        val externalCallers = mutableListOf<String>()

        if (symbols.isNotEmpty()) {
            val moduleRoot = if (allowedModulePrefix.isBlank()) normalizedRoot else normalizedRoot.resolve(allowedModulePrefix).normalize()
            Files.walk(normalizedRoot).use { stream ->
                for (p in stream) {
                    if (!p.isRegularFile() || p == dst || isIgnoredPath(p)) continue
                    val ext = p.extension.lowercase()
                    if (ext != "kt" && ext != "java") continue
                    val rel = normalizedRoot.relativize(p).toString().replace('\\', '/')
                    val inModule = p.startsWith(moduleRoot)
                    val text = try {
                        Files.readString(p)
                    } catch (_: Exception) {
                        continue
                    }

                    val (rewrittenText, matchedImports) = rewriteMovedSymbolImports(text, oldPkg, newPkg, symbols)
                    val filePkg = extractPackageName(text)
                    val siblingRefs = if (filePkg == oldPkg && ext == "kt") {
                        symbols.filter { sym ->
                            Regex("""\b${Regex.escape(sym)}\b""").containsMatchIn(stripPackageAndImports(text)) &&
                                !rewrittenText.contains("import $newPkg.$sym")
                        }
                    } else {
                        emptyList()
                    }

                    if (matchedImports.isEmpty() && siblingRefs.isEmpty()) continue
                    if (!inModule) {
                        externalCallers += "$rel (${(matchedImports + siblingRefs).distinct().joinToString(", ")})"
                        continue
                    }

                    var nextText = rewrittenText
                    val toAdd = siblingRefs.filter { sym -> !nextText.contains("import $newPkg.$sym") }
                    if (toAdd.isNotEmpty()) {
                        nextText = insertImports(nextText, toAdd.map { "import $newPkg.$it" })
                    }
                    if (nextText != text) {
                        val imports = nextText.lineSequence().map { it.trim() }.filter { it.startsWith("import ") }.toList()
                        if (imports.size == imports.toSet().size) {
                            Files.writeString(p, nextText)
                            updatedInModule += rel
                        }
                    }
                }
            }
        }

        val summary = buildString {
            append("OK: Moved '$fromPath' -> '$toPath' (pkg $oldPkg -> $newPkg)")
            if (symbols.isNotEmpty()) append(", symbols=${symbols.joinToString(",")}")
            append(", updatedInModule=${updatedInModule.size}")
            if (updatedInModule.isNotEmpty()) {
                append(" [${updatedInModule.take(10).joinToString(", ")}${if (updatedInModule.size > 10) ", ..." else ""}]")
            }
            if (externalCallers.isNotEmpty()) {
                append("; EXTERNAL_CALLERS=${externalCallers.take(10).joinToString("; ")}")
            }
        }
        return ToolResult(true, summary)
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
            verifyMetaInfCompiledClasses(safeMod)?.let { return it }
            val summary = res.second.lineSequence()
                .filter { it.contains("Tests run:") || it.contains("BUILD SUCCESS") || it.contains("Spotless") }
                .toList()
                .takeLast(8)
                .joinToString("\n")
            return ToolResult(true, "PASS: Maven test + spotless:check succeeded for $safeMod\n$summary")
        }
        val isSpotless = isSpotlessFailureOutput(res.second)
        val errorLines = extractMavenDiagnostics(res.second).ifBlank { tailLines(res.second, 45) }
        return ToolResult(
            ok = false,
            output = "FAIL (exit=${res.first}) on $safeMod:\n$errorLines",
            isCompileError = !isSpotless,
            isSpotlessError = isSpotless,
        )
    }

    internal fun verifyMetaInfCompiledClasses(safeMod: String = allowedModulePrefix.trim()): ToolResult? {
        if (inModuleMetaInfFqns.isEmpty()) return null
        val modDir = if (safeMod.isBlank() || safeMod == ".") {
            normalizedRoot
        } else {
            normalizedRoot.resolve(safeMod.trim('/')).normalize()
        }
        val classesDir = modDir.resolve("target/classes")
        if (!Files.isDirectory(classesDir)) return null
        for ((fqn, descRel) in inModuleMetaInfFqns) {
            val descPath = normalizedRoot.resolve(descRel).normalize()
            if (!descPath.startsWith(modDir)) continue
            val classFile = classesDir.resolve(fqn.replace('.', '/') + ".class")
            if (!Files.isRegularFile(classFile)) {
                return ToolResult(
                    ok = false,
                    output = "FAIL: Broken META-INF descriptor '$descRel': registered class '$fqn' is missing from '$safeMod/target/classes' (keep SPI/AutoConfiguration classes at their registered FQN; do not relocate, rename, delete, or replace with Kotlin typealias).",
                    isCompileError = true,
                )
            }
        }
        return null
    }

    /**
     * Compiles all downstream Maven modules that depend on [module] (`-T 1C -pl <module> -amd clean test-compile`)
     * to guarantee moving/aliasing Kotlin/Java types breaks ZERO cross-module callers before PR creation.
     */
    fun runDownstreamCompileCheck(module: String): ToolResult {
        val safeMod = allowedModulePrefix.trim().ifEmpty { module.trim() }
        if (!isValidMavenModule(safeMod)) return ToolResult(false, "ERROR: Invalid module '$safeMod'")
        val res = runProcess(
            mavenBaseCommand() + buildDownstreamCompileArgs(safeMod),
            timeoutSec = 420,
        )
        if (res.first == 0) {
            return ToolResult(true, "PASS: Downstream dependent modules compiled cleanly (-T 1C -pl $safeMod -amd test-compile)")
        }
        val errorLines = extractMavenDiagnostics(res.second).ifBlank { tailLines(res.second, 45) }
        return ToolResult(
            ok = false,
            output = "FAIL (exit=${res.first}) downstream compile (-T 1C -pl $safeMod -amd test-compile):\n$errorLines",
            isCompileError = true,
        )
    }

    internal fun buildDownstreamCompileArgs(safeMod: String): List<String> = listOf(
        "-T",
        "1C",
        "-pl",
        safeMod,
        "-amd",
        "clean",
        "test-compile",
        "-Dmaven.gitcommitid.skip=true",
    )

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
        val statusRes = runProcess(listOf("git", "status", "--porcelain", "-uall"), timeoutSec = 15)
        val files = linkedSetOf<String>()
        val untrackedFiles = mutableListOf<String>()
        for (rawLine in statusRes.second.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            if (line.length <= 3) continue
            val status = line.substring(0, 2)
            val relPath = unquoteGitPath(line.substring(3).substringAfter(" -> "))
            if (status == "??") {
                val p = normalizedRoot.resolve(relPath)
                if (Files.isDirectory(p)) {
                    Files.walk(p).use { stream ->
                        stream.filter { Files.isRegularFile(it) && !isIgnoredPath(it) }
                            .forEach { child ->
                                val childRel = normalizedRoot.relativize(child).toString().replace('\\', '/')
                                if (files.add(childRel)) {
                                    untrackedFiles += childRel
                                }
                            }
                    }
                } else if (Files.isRegularFile(p)) {
                    if (files.add(relPath)) {
                        untrackedFiles += relPath
                    }
                } else {
                    files.add(relPath)
                }
            } else {
                files.add(relPath)
            }
        }
        val headDiffRes = runProcess(listOf("git", "diff", "HEAD", "--numstat"), timeoutSec = 15)
        val numstat = if (headDiffRes.first == 0) {
            headDiffRes.second
        } else {
            runProcess(listOf("git", "diff", "--numstat"), timeoutSec = 15).second
        }
        var added = 0
        var deleted = 0
        for (line in numstat.lineSequence()) {
            val parts = line.split('\t')
            if (parts.size >= 2) {
                added += parts[0].toIntOrNull() ?: 0
                deleted += parts[1].toIntOrNull() ?: 0
            }
        }
        // Also count lines in every untracked file (including files inside newly created sub-packages)
        for (rel in untrackedFiles) {
            val p = normalizedRoot.resolve(rel)
            if (Files.isRegularFile(p)) {
                added += Files.readAllLines(p).size
            }
        }
        return DiffStats(files.toList(), added, deleted)
    }

    private fun unquoteGitPath(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.length >= 2 && trimmed.startsWith('"') && trimmed.endsWith('"')) {
            return trimmed.substring(1, trimmed.length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        }
        return trimmed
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

    private fun findRegisteredMetaInfSymbol(srcPath: Path, relPath: String, content: String): Pair<String, String>? {
        if (inModuleMetaInfFqns.isEmpty()) return null
        val pkg = extractPackageName(content) ?: derivePackageFromPath(relPath) ?: return null
        val stem = srcPath.fileName.toString().substringBeforeLast('.')
        val declared = (extractTopLevelSymbols(content) + listOfNotNull(stem.takeIf { it.isNotEmpty() })).distinct()
        for (sym in declared) {
            val fqn = "$pkg.$sym"
            inModuleMetaInfFqns[fqn]?.let { return fqn to it }
            inModuleMetaInfFqns.entries.firstOrNull { it.key.startsWith("$fqn$") }?.let { return it.key to it.value }
        }
        return null
    }

    private fun discoverInModuleMetaInfRegistrations(): Map<String, String> {
        val searchRoot = if (normalizedModulePrefix.isEmpty()) {
            normalizedRoot
        } else {
            normalizedRoot.resolve(allowedModulePrefix.trim('/')).normalize()
        }
        if (!Files.isDirectory(searchRoot)) return emptyMap()
        val out = linkedMapOf<String, String>()
        Files.walk(searchRoot).use { stream ->
            for (p in stream) {
                if (!p.isRegularFile() || isIgnoredPath(p)) continue
                val rel = normalizedRoot.relativize(p).toString().replace('\\', '/')
                if (!isReflectiveMetaInfDescriptor(rel)) continue
                val modPrefix = rel.substringBefore("src/main/resources/META-INF/").trimEnd('/')
                val modDir = if (modPrefix.isEmpty()) normalizedRoot else normalizedRoot.resolve(modPrefix).normalize()
                val text = try {
                    Files.readString(p)
                } catch (_: Exception) {
                    continue
                }
                for (fqn in parseDescriptorFqns(rel, text)) {
                    if (isDeclaredInModuleSources(modDir, fqn)) {
                        out.putIfAbsent(fqn, rel)
                    }
                }
            }
        }
        return out
    }

    private fun isDeclaredInModuleSources(modDir: Path, fqn: String): Boolean {
        val outerFqn = fqn.substringBefore('$')
        val relClassPath = outerFqn.replace('.', '/')
        if (Files.isRegularFile(modDir.resolve("src/main/java/$relClassPath.java")) ||
            Files.isRegularFile(modDir.resolve("src/main/kotlin/$relClassPath.kt"))
        ) {
            return true
        }
        val pkgDirRel = outerFqn.substringBeforeLast('.', "").replace('.', '/')
        val simpleName = outerFqn.substringAfterLast('.')
        for (lang in listOf("kotlin", "java")) {
            val pkgDir = if (pkgDirRel.isEmpty()) {
                modDir.resolve("src/main/$lang")
            } else {
                modDir.resolve("src/main/$lang/$pkgDirRel")
            }
            if (!Files.isDirectory(pkgDir)) continue
            Files.list(pkgDir).use { files ->
                for (f in files) {
                    if (!f.isRegularFile()) continue
                    val ext = f.extension.lowercase()
                    if (ext != "kt" && ext != "java") continue
                    val body = try {
                        Files.readString(f)
                    } catch (_: Exception) {
                        continue
                    }
                    if (simpleName in extractTopLevelSymbols(body)) return true
                }
            }
        }
        return false
    }

    companion object {
        const val DEFAULT_SEARCH_MAX_RESULTS = 120
        const val DEFAULT_READ_LINES = 450

        private val ALLOWED_SOURCE_PATH =
            Regex("^([A-Za-z0-9._-]+/)*src/(main|test)/(kotlin|java)/[A-Za-z0-9._/-]+\\.(kt|java)$")

        private val META_INF_FQN_REGEX =
            Regex("^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_$]*)+$")

        private val PACKAGE_LINE_REGEX = Regex("""(?m)^\s*package\s+([A-Za-z0-9_.]+)\s*;?\s*$""")
        private val TOP_LEVEL_DECL_REGEX = Regex(
            """(?m)^(?:(?:public|protected|private|internal|final|open|abstract|sealed|data|value|enum|annotation|inline|suspend|operator|infix|tailrec|external|override)\s+)*(?:class|interface|@interface|record|object|typealias|fun)\s+(?:<[^>]+>\s+)?(?:[A-Za-z0-9_?.<>]+\.)?([A-Za-z_][A-Za-z0-9_]*)\b""",
        )

        internal fun isReflectiveMetaInfDescriptor(relPath: String): Boolean {
            val norm = relPath.replace('\\', '/')
            val marker = "src/main/resources/META-INF/"
            val idx = norm.indexOf(marker)
            if (idx < 0) return false
            val sub = norm.substring(idx + marker.length)
            return sub == "spring.factories" ||
                (sub.startsWith("spring/") && sub.endsWith(".imports")) ||
                (sub.startsWith("services/") && !sub.endsWith("/"))
        }

        internal fun parseDescriptorFqns(relPath: String, content: String): List<String> {
            val joined = content.replace(Regex("""\\\r?\n"""), "")
            val isSpringFactories = relPath.replace('\\', '/').endsWith("META-INF/spring.factories")
            val fqns = linkedSetOf<String>()
            for (rawLine in joined.lineSequence()) {
                val line = rawLine.substringBefore('#').trim()
                if (line.isEmpty()) continue
                val candidates = if (isSpringFactories && '=' in line) {
                    line.substringAfter('=').split(',')
                } else {
                    listOf(line)
                }
                for (raw in candidates) {
                    val token = raw.trim()
                    if (META_INF_FQN_REGEX.matches(token)) {
                        fqns += token
                    }
                }
            }
            return fqns.toList()
        }

        /**
         * Extracts root-cause Maven/Kotlin/Java compiler and test diagnostics from the START of
         * the error stream so trailing boilerplate (`[Help 1]`, stack traces, `MojoFailureException`)
         * never pushes actual `file://` / `Unresolved reference` compiler errors out of context.
         */
        fun extractMavenDiagnostics(output: String, maxLines: Int = 55): String {
            val all = output.lines()
            val rootCause = mutableListOf<String>()
            val errorSummary = mutableListOf<String>()
            for (line in all) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || isMavenBoilerplate(trimmed)) continue
                val isDiagnostic = trimmed.contains("file://") ||
                    trimmed.startsWith("e: ") ||
                    trimmed.contains("[ERROR] e:") ||
                    trimmed.contains("Unresolved reference") ||
                    trimmed.contains("cannot find symbol") ||
                    trimmed.contains("symbol:") ||
                    trimmed.contains("location:") ||
                    trimmed.contains("Type mismatch") ||
                    trimmed.contains("Argument type mismatch") ||
                    trimmed.contains("Overload resolution ambiguity") ||
                    trimmed.contains("COMPILATION ERROR") ||
                    trimmed.contains("Compilation failure") ||
                    trimmed.contains("<<< FAILURE!") ||
                    trimmed.contains("<<< ERROR!") ||
                    trimmed.contains("AssertionError") ||
                    trimmed.contains("AssertionFailedError") ||
                    trimmed.contains("Failures:") ||
                    trimmed.contains("Failed tests:") ||
                    trimmed.contains("error:", ignoreCase = true) ||
                    (trimmed.contains("spotless", ignoreCase = true) && !trimmed.contains("skipped") && !trimmed.contains("is keeping"))
                if (isDiagnostic) {
                    if (rootCause.lastOrNull() != trimmed) rootCause += trimmed
                } else if (trimmed.startsWith("[ERROR]")) {
                    if (errorSummary.lastOrNull() != trimmed) errorSummary += trimmed
                }
            }
            val head = rootCause.take(45)
            val combined = LinkedHashSet<String>(head)
            for (line in errorSummary) {
                if (combined.size >= maxLines) break
                combined += line
            }
            if (combined.isEmpty()) {
                return all.takeLast(maxLines).joinToString("\n")
            }
            return combined.take(maxLines).joinToString("\n")
        }

        private fun isMavenBoilerplate(trimmed: String): Boolean =
            trimmed.contains("-> [Help ") ||
                trimmed.contains("For more information about the errors and possible solutions") ||
                trimmed.contains("To see the full stack trace of the errors") ||
                trimmed.contains("Re-run Maven using the -X switch") ||
                trimmed.contains("http://cwiki.apache.org/confluence") ||
                trimmed.contains("Spotless check skipped") ||
                trimmed.contains("is keeping ")

        /**
         * Rewrites `import oldPkg.<Symbol>(.Companion.CONST|.Nested|.*)?( as Alias)?(;)?` to `newPkg`,
         * dropping the old line instead of duplicating when the rewritten import already exists.
         */
        fun rewriteMovedSymbolImports(
            content: String,
            oldPkg: String,
            newPkg: String,
            symbols: List<String>,
        ): Pair<String, List<String>> {
            if (symbols.isEmpty()) return content to emptyList()
            val sortedAlternation = symbols.distinct().sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
            val lineRegex = Regex(
                """^(\s*import\s+)${Regex.escape(oldPkg)}\.($sortedAlternation)((?:\.[A-Za-z0-9_*]+)*)(\s+as\s+[A-Za-z0-9_]+)?(\s*;?\s*)$""",
            )
            val existingLines = content.lineSequence().map { it.trim() }.toSet()
            val matched = mutableListOf<String>()
            val out = mutableListOf<String>()
            for (line in content.lines()) {
                val match = lineRegex.matchEntire(line)
                if (match == null) {
                    out += line
                    continue
                }
                val prefix = match.groupValues[1]
                val sym = match.groupValues[2]
                val suffix = match.groupValues[3]
                val alias = match.groupValues[4]
                val tail = match.groupValues[5]
                matched += "$sym$suffix"
                val rewritten = "$prefix$newPkg.$sym$suffix$alias$tail"
                if (rewritten.trim() !in existingLines) {
                    out += rewritten
                }
            }
            return if (matched.isEmpty()) content to emptyList() else out.joinToString("\n") to matched.distinct()
        }

        /**
         * Classifies whether a failed Maven output is a pure Spotless formatting failure vs a
         * Java/Kotlin compilation or test failure.
         */
        fun isSpotlessFailureOutput(output: String): Boolean {
            val hasCompileFailure = output.contains("COMPILATION ERROR") ||
                output.contains("Compilation failure") ||
                output.contains("Unresolved reference") ||
                (output.contains("kotlin-maven-plugin") && output.contains("[ERROR]"))
            return output.contains("spotless", ignoreCase = true) && !hasCompileFailure
        }

        private class UpstreamGlobMatcher(override val root: String) : PatternSearch {
            fun matches(relPath: String, globPattern: String): Boolean {
                val normalized = relPath.replace('\\', '/')
                if (matchesGlob(normalized, globPattern)) return true
                if (globPattern.startsWith("**/")) {
                    val stripped = globPattern.removePrefix("**/")
                    if (!normalized.contains('/') && matchesGlob(normalized, stripped)) return true
                }
                return false
            }
        }

        private fun extractPackageName(content: String): String? =
            PACKAGE_LINE_REGEX.find(content)?.groupValues?.get(1)

        private fun derivePackageFromPath(relPath: String): String? {
            val normalized = relPath.replace('\\', '/')
            val match = Regex("""src/(?:main|test)/(?:kotlin|java)/(.+)/[^/]+\.(?:kt|java)$""").find(normalized)
                ?: return null
            return match.groupValues[1].replace('/', '.')
        }

        private fun replacePackageDeclaration(
            content: String,
            oldPkg: String,
            newPkg: String,
            isKotlin: Boolean,
        ): String {
            val suffix = if (isKotlin) "" else ";"
            val regex = Regex("""(?m)^(\s*package\s+)${Regex.escape(oldPkg)}(\s*;?\s*)$""")
            val match = regex.find(content) ?: return content
            return content.replaceRange(match.range, "${match.groupValues[1]}$newPkg$suffix")
        }

        private fun extractTopLevelSymbols(content: String): List<String> =
            TOP_LEVEL_DECL_REGEX.findAll(content)
                .map { it.groupValues[1] }
                .distinct()
                .toList()

        private fun stripPackageAndImports(content: String): String =
            content.lineSequence()
                .filterNot { line ->
                    val t = line.trim()
                    t.startsWith("package ") || t.startsWith("import ") || t.startsWith("//") || t.startsWith("*")
                }
                .joinToString("\n")

        private fun insertImports(content: String, newImports: List<String>): String {
            val lines = content.lines().toMutableList()
            val lastImportIdx = lines.indexOfLast { it.trim().startsWith("import ") }
            val pkgIdx = lines.indexOfFirst { it.trim().startsWith("package ") }
            val insertAt = when {
                lastImportIdx >= 0 -> lastImportIdx + 1
                pkgIdx >= 0 -> {
                    lines.add(pkgIdx + 1, "")
                    pkgIdx + 2
                }
                else -> 0
            }
            lines.addAll(insertAt, newImports)
            return lines.joinToString("\n")
        }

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
