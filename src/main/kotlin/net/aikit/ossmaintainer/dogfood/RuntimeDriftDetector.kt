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
package net.aikit.ossmaintainer.dogfood

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.TreeSet
import kotlin.io.path.isRegularFile

enum class DriftReason {
    UNBUILT_GENERATION_0,
    FORK_HEAD_ADVANCED,
    WORKING_TREE_PATCHED,
    UPSTREAM_SYNC_APPLIED,
    FORCED_REBUILD,
    UP_TO_DATE,
}

data class RuntimeManifest(
    val schemaVersion: String = SCHEMA_VERSION,
    val project: String,
    val runtimeName: String,
    val generation: Int = 0,
    val installedForkSha: String? = null,
    val installedSourceHash: String? = null,
    val upstreamHeadSha: String? = null,
    val lastBuiltAt: String? = null,
    val status: String = STATUS_UNBUILT,
    val lastKnownGoodSha: String? = null,
    val lastKnownGoodGeneration: Int = 0,
) {
    init {
        require(schemaVersion == SCHEMA_VERSION) {
            "runtime-manifest schema_version must be '$SCHEMA_VERSION', got '$schemaVersion'"
        }
        require(generation >= 0) { "generation must be >= 0, got $generation" }
        require(lastKnownGoodGeneration >= 0) { "last_known_good_generation must be >= 0, got $lastKnownGoodGeneration" }
        require(status in VALID_STATUSES) { "Invalid runtime-manifest status '$status', expected one of $VALID_STATUSES" }
    }

    companion object {
        const val SCHEMA_VERSION = "1.0"
        const val STATUS_UNBUILT = "unbuilt"
        const val STATUS_READY = "ready"
        const val STATUS_REBUILDING = "rebuilding"
        const val STATUS_FAILED = "failed"
        const val STATUS_ROLLED_BACK = "rolled-back"

        val VALID_STATUSES: Set<String> = sortedSetOf(
            STATUS_UNBUILT,
            STATUS_READY,
            STATUS_REBUILDING,
            STATUS_FAILED,
            STATUS_ROLLED_BACK,
        )

        fun unbuilt(project: String, runtimeName: String): RuntimeManifest =
            RuntimeManifest(
                schemaVersion = SCHEMA_VERSION,
                project = project,
                runtimeName = runtimeName,
                generation = 0,
                installedForkSha = null,
                installedSourceHash = null,
                upstreamHeadSha = null,
                lastBuiltAt = null,
                status = STATUS_UNBUILT,
                lastKnownGoodSha = null,
                lastKnownGoodGeneration = 0,
            )
    }
}

data class DriftReport(
    val project: String,
    val runtimeName: String,
    val hasDrift: Boolean,
    val primaryReason: DriftReason,
    val reasons: List<DriftReason>,
    val currentGeneration: Int,
    val installedForkSha: String?,
    val liveForkSha: String?,
    val installedSourceHash: String?,
    val liveSourceHash: String?,
    val installedUpstreamSha: String?,
    val liveUpstreamSha: String?,
)

/**
 * Detects runtime staleness by comparing `triage-state/<project>/runtime-manifest.json`
 * against the live fork checkout HEAD SHA, deterministic SHA-256 tree digest of
 * `watched_paths`, and optional upstream HEAD SHA.
 */
object RuntimeDriftDetector {
    private val jsonMapper: JsonMapper = JsonMapper.builder().build()

    private val IGNORED_DIR_NAMES: Set<String> = setOf(
        ".git",
        "target",
        "node_modules",
        "__pycache__",
        ".pytest_cache",
        ".dogfood-venv",
        ".runtime-cache",
        ".arcade-cache",
        "dist",
        "build",
    )

    fun loadManifest(path: Path, project: String, runtimeName: String): RuntimeManifest {
        if (!Files.isRegularFile(path)) {
            return RuntimeManifest.unbuilt(project = project, runtimeName = runtimeName)
        }
        val root = jsonMapper.readTree(Files.readString(path, StandardCharsets.UTF_8))
        return RuntimeManifest(
            schemaVersion = root.path("schema_version").asString(RuntimeManifest.SCHEMA_VERSION),
            project = root.path("project").asString(project),
            runtimeName = root.path("runtime_name").asString(runtimeName),
            generation = root.path("generation").asInt(0),
            installedForkSha = root.nullableText("installed_fork_sha"),
            installedSourceHash = root.nullableText("installed_source_hash"),
            upstreamHeadSha = root.nullableText("upstream_head_sha"),
            lastBuiltAt = root.nullableText("last_built_at"),
            status = root.path("status").asString(RuntimeManifest.STATUS_UNBUILT),
            lastKnownGoodSha = root.nullableText("last_known_good_sha"),
            lastKnownGoodGeneration = root.path("last_known_good_generation").asInt(0),
        )
    }

    fun renderManifestJson(manifest: RuntimeManifest): String {
        val map = linkedMapOf<String, Any?>(
            "schema_version" to manifest.schemaVersion,
            "project" to manifest.project,
            "runtime_name" to manifest.runtimeName,
            "generation" to manifest.generation,
            "installed_fork_sha" to manifest.installedForkSha,
            "installed_source_hash" to manifest.installedSourceHash,
            "upstream_head_sha" to manifest.upstreamHeadSha,
            "last_built_at" to manifest.lastBuiltAt,
            "status" to manifest.status,
            "last_known_good_sha" to manifest.lastKnownGoodSha,
            "last_known_good_generation" to manifest.lastKnownGoodGeneration,
        )
        return jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(map) + "\n"
    }

    fun saveManifest(path: Path, manifest: RuntimeManifest) {
        val abs = path.toAbsolutePath()
        val parent = abs.parent
        if (parent != null) {
            Files.createDirectories(parent)
        }
        val json = renderManifestJson(manifest)
        val tmp = abs.resolveSibling("${abs.fileName}.tmp")
        Files.writeString(tmp, json, StandardCharsets.UTF_8)
        try {
            Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /**
     * Computes a deterministic SHA-256 digest (`sha256:<hex>`) over all regular files
     * covered by [watchedPaths] inside [forkDir], sorted lexicographically by POSIX relative path.
     * Build/cache directories (`.git`, `target`, `node_modules`, `__pycache__`, etc.) are excluded.
     */
    fun computeTreeHash(forkDir: Path, watchedPaths: List<String>): String? {
        if (!Files.isDirectory(forkDir)) return null
        val normalizedRoot = forkDir.toAbsolutePath().normalize()
        val matchedFiles = TreeSet<String>()

        for (rawPattern in watchedPaths) {
            val pattern = rawPattern.trim().removePrefix("./").removeSuffix("/")
            if (pattern.isEmpty()) continue
            if (pattern == "." || pattern == "**") {
                collectFilesRecursively(normalizedRoot, normalizedRoot, matchedFiles)
                continue
            }
            val directPath = normalizedRoot.resolve(pattern).normalize()
            if (!directPath.startsWith(normalizedRoot)) {
                throw IllegalArgumentException("watched_path '$rawPattern' escapes fork directory '$forkDir'")
            }
            when {
                Files.isRegularFile(directPath) -> {
                    matchedFiles += toPosixRelative(normalizedRoot, directPath)
                }

                Files.isDirectory(directPath) -> {
                    collectFilesRecursively(normalizedRoot, directPath, matchedFiles)
                }

                pattern.contains('*') || pattern.contains('?') -> {
                    val regex = globToRegex(pattern)
                    val allFiles = TreeSet<String>()
                    collectFilesRecursively(normalizedRoot, normalizedRoot, allFiles)
                    allFiles.filterTo(matchedFiles) { regex.matches(it) }
                }
            }
        }

        val digest = MessageDigest.getInstance("SHA-256")
        if (matchedFiles.isEmpty()) {
            digest.update("EMPTY_TREE\n".toByteArray(StandardCharsets.UTF_8))
        } else {
            for (relPath in matchedFiles) {
                val file = normalizedRoot.resolve(relPath)
                if (!file.isRegularFile()) continue
                val bytes = Files.readAllBytes(file)
                digest.update(relPath.toByteArray(StandardCharsets.UTF_8))
                digest.update(0)
                digest.update(bytes.size.toString().toByteArray(StandardCharsets.UTF_8))
                digest.update(0)
                digest.update(bytes)
                digest.update('\n'.code.toByte())
            }
        }
        return "sha256:" + digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun readGitHeadSha(
        forkDir: Path?,
        runner: DogfoodCommandRunner,
        timeout: Duration = Duration.ofSeconds(10),
    ): String? {
        if (forkDir == null || !Files.isDirectory(forkDir)) return null
        val result = runner.run(
            command = "git rev-parse HEAD",
            workingDir = forkDir,
            env = emptyMap(),
            timeout = timeout,
        )
        if (result.exitCode != 0) return null
        val sha = result.stdout.trim().lineSequence().firstOrNull()?.trim().orEmpty()
        return sha.takeIf { it.isNotEmpty() && GIT_SHA_REGEX.matches(it) }
    }

    fun readUpstreamHeadSha(
        forkDir: Path?,
        runner: DogfoodCommandRunner,
        timeout: Duration = Duration.ofSeconds(10),
    ): String? {
        if (forkDir == null || !Files.isDirectory(forkDir)) return null
        val result = runner.run(
            command = "git rev-parse --verify upstream/main 2>/dev/null || git rev-parse --verify refs/remotes/upstream/HEAD 2>/dev/null",
            workingDir = forkDir,
            env = emptyMap(),
            timeout = timeout,
        )
        if (result.exitCode != 0) return null
        val sha = result.stdout.trim().lineSequence().firstOrNull()?.trim().orEmpty()
        return sha.takeIf { it.isNotEmpty() && GIT_SHA_REGEX.matches(it) }
    }

    fun detect(
        config: MaintainerConfig,
        manifest: RuntimeManifest,
        liveForkSha: String?,
        liveSourceHash: String?,
        liveUpstreamSha: String? = null,
        forceRebuild: Boolean = false,
    ): DriftReport {
        val reasons = mutableListOf<DriftReason>()
        val policy = config.dogfood.driftDetection

        if (forceRebuild) {
            reasons += DriftReason.FORCED_REBUILD
        }

        val isUnbuilt = manifest.generation == 0 ||
            manifest.status == RuntimeManifest.STATUS_UNBUILT ||
            manifest.installedForkSha.isNullOrBlank() ||
            manifest.installedSourceHash.isNullOrBlank()
        if (isUnbuilt) {
            reasons += DriftReason.UNBUILT_GENERATION_0
        } else {
            if (policy.checkGitHeadSha &&
                !liveForkSha.isNullOrBlank() &&
                liveForkSha != manifest.installedForkSha
            ) {
                reasons += DriftReason.FORK_HEAD_ADVANCED
            }
            if (policy.checkSourceTreeHash &&
                !liveSourceHash.isNullOrBlank() &&
                liveSourceHash != manifest.installedSourceHash
            ) {
                reasons += DriftReason.WORKING_TREE_PATCHED
            }
            if (policy.checkUpstreamLag &&
                !liveUpstreamSha.isNullOrBlank() &&
                !manifest.upstreamHeadSha.isNullOrBlank() &&
                liveUpstreamSha != manifest.upstreamHeadSha
            ) {
                reasons += DriftReason.UPSTREAM_SYNC_APPLIED
            }
        }

        val finalReasons = if (reasons.isEmpty()) listOf(DriftReason.UP_TO_DATE) else reasons.toList()
        val hasDrift = finalReasons.any { it != DriftReason.UP_TO_DATE }

        return DriftReport(
            project = config.project,
            runtimeName = config.dogfood.runtimeName,
            hasDrift = hasDrift,
            primaryReason = finalReasons.first(),
            reasons = finalReasons,
            currentGeneration = manifest.generation,
            installedForkSha = manifest.installedForkSha,
            liveForkSha = liveForkSha,
            installedSourceHash = manifest.installedSourceHash,
            liveSourceHash = liveSourceHash,
            installedUpstreamSha = manifest.upstreamHeadSha,
            liveUpstreamSha = liveUpstreamSha,
        )
    }

    private fun collectFilesRecursively(root: Path, current: Path, out: MutableSet<String>) {
        Files.newDirectoryStream(current).use { stream ->
            val entries = stream.toList().sortedBy { it.fileName.toString() }
            for (entry in entries) {
                val name = entry.fileName.toString()
                if (Files.isSymbolicLink(entry)) continue
                if (Files.isDirectory(entry)) {
                    if (name !in IGNORED_DIR_NAMES) {
                        collectFilesRecursively(root, entry, out)
                    }
                } else if (Files.isRegularFile(entry)) {
                    out += toPosixRelative(root, entry)
                }
            }
        }
    }

    private fun toPosixRelative(root: Path, file: Path): String =
        root.relativize(file).toString().replace('\\', '/')

    private fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            val ch = glob[i]
            when (ch) {
                '*' -> {
                    if (i + 1 < glob.length && glob[i + 1] == '*') {
                        if (i + 2 < glob.length && glob[i + 2] == '/') {
                            sb.append("(?:.*/)?")
                            i += 3
                        } else {
                            sb.append(".*")
                            i += 2
                        }
                    } else {
                        sb.append("[^/]*")
                        i++
                    }
                }

                '?' -> {
                    sb.append("[^/]")
                    i++
                }

                '.', '(', ')', '+', '|', '^', '$', '@', '%', '[', ']', '{', '}', '\\' -> {
                    sb.append('\\').append(ch)
                    i++
                }

                else -> {
                    sb.append(ch)
                    i++
                }
            }
        }
        sb.append('$')
        return Regex(sb.toString())
    }

    private fun JsonNode.nullableText(field: String): String? {
        val node = get(field) ?: return null
        if (node.isNull || node.isMissingNode) return null
        val text = node.asString("")
        return text.takeIf { it.isNotBlank() }
    }

    private val GIT_SHA_REGEX = Regex("^[0-9a-fA-F]{7,64}$")
}
