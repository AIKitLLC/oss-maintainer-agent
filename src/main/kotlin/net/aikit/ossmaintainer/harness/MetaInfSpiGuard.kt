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

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile

/**
 * Protects reflective Spring Boot (`META-INF/spring.factories`, `META-INF/spring/AutoConfiguration.imports`)
 * and Java `ServiceLoader` (`META-INF/services/<spi>`) class contracts from package relocation,
 * class deletion, renaming, or replacement with Kotlin `typealias`es during refactoring.
 */
internal object MetaInfSpiGuard {
    private val META_INF_FQN_REGEX =
        Regex("^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_$]*)+$")

    fun discoverInModuleRegistrations(
        normalizedRoot: Path,
        allowedModulePrefix: String,
        isIgnoredPath: (Path) -> Boolean,
        extractSymbols: (String) -> List<String>,
    ): Map<String, String> {
        val trimmedPrefix = allowedModulePrefix.trim('/')
        val searchRoot = if (trimmedPrefix.isEmpty()) {
            normalizedRoot
        } else {
            normalizedRoot.resolve(trimmedPrefix).normalize()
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
                    if (isDeclaredInModuleSources(modDir, fqn, extractSymbols)) {
                        out.putIfAbsent(fqn, rel)
                    }
                }
            }
        }
        return out
    }

    fun findRegisteredSymbol(
        registrations: Map<String, String>,
        srcPath: Path,
        pkg: String?,
        content: String,
        extractSymbols: (String) -> List<String>,
    ): Pair<String, String>? {
        if (registrations.isEmpty() || pkg == null) return null
        val stem = srcPath.fileName.toString().substringBeforeLast('.')
        val declared = (extractSymbols(content) + listOfNotNull(stem.takeIf { it.isNotEmpty() })).distinct()
        for (sym in declared) {
            val fqn = "$pkg.$sym"
            registrations[fqn]?.let { return fqn to it }
            registrations.entries.firstOrNull { it.key.startsWith("$fqn$") }?.let { return it.key to it.value }
        }
        return null
    }

    fun verifyCompiledClasses(
        normalizedRoot: Path,
        registrations: Map<String, String>,
        safeMod: String,
    ): ToolResult? {
        if (registrations.isEmpty()) return null
        val modDir = if (safeMod.isBlank() || safeMod == ".") {
            normalizedRoot
        } else {
            normalizedRoot.resolve(safeMod.trim('/')).normalize()
        }
        val classesDir = modDir.resolve("target/classes")
        if (!Files.isDirectory(classesDir)) return null
        for ((fqn, descRel) in registrations) {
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

    private fun isDeclaredInModuleSources(
        modDir: Path,
        fqn: String,
        extractSymbols: (String) -> List<String>,
    ): Boolean {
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
                    if (simpleName in extractSymbols(body)) return true
                }
            }
        }
        return false
    }
}
