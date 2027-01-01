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
package net.aikit.ossmaintainer.github

import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.OutboundKind
import net.aikit.ossmaintainer.guard.Redactor
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.guard.WriteOp
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.Base64

class GitHubStateBranchException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** A UTF-8 file read from the `triage-state` branch along with its Git blob SHA for optimistic updates. */
data class RemoteStateFile(
    val content: String,
    val sha: String,
)

/**
 * GitHub-native persistent state store backed by the orphan [DEFAULT_STATE_BRANCH] (`triage-state`)
 * branch on [RepoRef.AGENT_REPO] ONLY.
 *
 * Security & operational guardrails:
 * - Hard-locked to branch `triage-state` (refuses `main`, `master`, or any other branch at construction).
 * - Hard-locked to relative paths under `cache/` or `history/` (no traversal, no arbitrary repo files).
 * - Every write must pass [WriteGuard.authorize] (`WriteOp.UPDATE_AGENT_STATE_BRANCH`, `RepoRef.AGENT_REPO` only,
 *   `dryRun == false`, kill switch off).
 * - Every HTTP call passes [OutboundGate] (`OutboundKind.GITHUB`).
 * - Every written payload passes [Redactor.redact] and is capped at [MAX_FILE_BYTES] before base64 upload.
 * - Tokens are resolved prior to entering [OutboundGate] to avoid nested gate calls.
 */
class GitHubStateBranchStore(
    private val writeGuard: WriteGuard,
    private val gate: OutboundGate,
    val branch: String = DEFAULT_STATE_BRANCH,
    private val baseUrl: String = GitHubRestReadPort.DEFAULT_BASE_URL,
    private val env: (String) -> String? = System::getenv,
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
    private val requestTimeout: Duration = Duration.ofSeconds(15),
    private val readTokenProvider: (() -> String?)? = null,
    private val writeTokenProvider: ((RepoRef) -> String?)? = null,
    private val sleepFn: (Long) -> Unit = Thread::sleep,
) {
    private val mapper: JsonMapper = JsonMapper.builder().build()
    private val normalizedBaseUrl: String = baseUrl.trimEnd('/')

    init {
        require(branch == DEFAULT_STATE_BRANCH) {
            "State store is strictly locked to branch '$DEFAULT_STATE_BRANCH' (refused '$branch')"
        }
        val uri = URI.create(normalizedBaseUrl)
        require(uri.scheme == "https" || uri.scheme == "http") { "baseUrl must use http or https scheme" }
    }

    /** Reads a file from `triage-state`. Returns `null` if the file does not exist yet (HTTP 404). */
    fun readFile(target: RepoRef, path: String): RemoteStateFile? {
        validatePath(path)
        require(target == RepoRef.AGENT_REPO) {
            "State branch reads are restricted to ${RepoRef.AGENT_REPO}, not $target"
        }
        val uri = contentsUri(target, path, includeRef = true)
        val token = resolveReadToken(target)
        return gate.call(OutboundKind.GITHUB) {
            val builder = HttpRequest.newBuilder(uri)
                .GET()
                .timeout(requestTimeout)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", GitHubRestReadPort.API_VERSION)
                .header("User-Agent", GitHubRestReadPort.USER_AGENT)
            if (!token.isNullOrBlank()) {
                builder.header("Authorization", "Bearer $token")
            }
            val response = try {
                sendWithTransient5xxRetry(
                    statusOf = { it.statusCode() },
                    sleepFn = sleepFn,
                ) {
                    httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                }
            } catch (e: Exception) {
                throw GitHubStateBranchException(
                    "GitHub GET ${uri.path} failed: ${Redactor.redact(e.message ?: e.javaClass.simpleName)}",
                    e,
                )
            }
            if (response.statusCode() == 404) return@call null
            if (response.statusCode() !in 200..299) {
                throw GitHubStateBranchException(
                    "GitHub GET ${uri.path} returned HTTP ${response.statusCode()}: ${Redactor.excerpt(response.body(), 160)}",
                )
            }
            val root = try {
                mapper.readTree(response.body())
            } catch (e: Exception) {
                throw GitHubStateBranchException("Invalid JSON from GitHub Contents GET ${uri.path}", e)
            }
            val sha = root.path("sha").asString("").takeIf { it.isNotBlank() }
                ?: throw GitHubStateBranchException("GitHub Contents GET ${uri.path} missing sha")
            val encoded = root.path("content").asString("").replace("\n", "").replace("\r", "")
            val decoded = try {
                String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8)
            } catch (e: Exception) {
                throw GitHubStateBranchException("Invalid base64 content from GitHub Contents GET ${uri.path}", e)
            }
            RemoteStateFile(content = decoded, sha = sha)
        }
    }

    /**
     * Writes (creates or updates) a redacted UTF-8 file on `triage-state`.
     * Retries once on HTTP 409 by refreshing the current blob SHA.
     */
    fun writeFile(
        target: RepoRef,
        path: String,
        content: String,
        commitMessage: String,
        existingSha: String? = null,
    ): String {
        validatePath(path)
        writeGuard.authorize(WriteOp.UPDATE_AGENT_STATE_BRANCH, target)
        val safeContent = Redactor.redact(content)
        val contentBytes = safeContent.toByteArray(StandardCharsets.UTF_8)
        require(contentBytes.size <= MAX_FILE_BYTES) {
            "State file '$path' exceeds MAX_FILE_BYTES (${contentBytes.size} > $MAX_FILE_BYTES)"
        }
        val safeMessage = Redactor.excerpt(commitMessage, 140).ifBlank { "chore(state): update $path" }
        val encoded = Base64.getEncoder().encodeToString(contentBytes)
        val uri = contentsUri(target, path, includeRef = false)
        val token = resolveWriteToken(target, uri)

        val firstAttempt = putContents(uri, token, safeMessage, encoded, existingSha)
        if (firstAttempt.statusCode == 409) {
            val refreshedSha = readFile(target, path)?.sha
            val retryAttempt = putContents(uri, token, safeMessage, encoded, refreshedSha)
            return extractWrittenSha(uri, retryAttempt)
        }
        return extractWrittenSha(uri, firstAttempt)
    }

    /**
     * Optimistically updates a redacted UTF-8 file on `triage-state`, re-reading the latest remote
     * snapshot and re-running [transform] on HTTP 409 so concurrent lanes merge instead of clobbering.
     */
    fun updateFile(
        target: RepoRef,
        path: String,
        commitMessage: String,
        existingFile: RemoteStateFile? = null,
        maxRetries: Int = 3,
        transform: (RemoteStateFile?) -> String,
    ): String {
        require(maxRetries >= 0) { "maxRetries must be >= 0" }
        validatePath(path)
        writeGuard.authorize(WriteOp.UPDATE_AGENT_STATE_BRANCH, target)
        val safeMessage = Redactor.excerpt(commitMessage, 140).ifBlank { "chore(state): update $path" }
        val uri = contentsUri(target, path, includeRef = false)
        val token = resolveWriteToken(target, uri)

        var currentRemote = existingFile ?: readFile(target, path)
        var attempt = 0
        while (true) {
            val safeContent = Redactor.redact(transform(currentRemote))
            val contentBytes = safeContent.toByteArray(StandardCharsets.UTF_8)
            require(contentBytes.size <= MAX_FILE_BYTES) {
                "State file '$path' exceeds MAX_FILE_BYTES (${contentBytes.size} > $MAX_FILE_BYTES)"
            }
            val encoded = Base64.getEncoder().encodeToString(contentBytes)
            val outcome = putContents(uri, token, safeMessage, encoded, currentRemote?.sha)
            if (outcome.statusCode == 409 && attempt < maxRetries) {
                attempt++
                currentRemote = readFile(target, path)
                continue
            }
            return extractWrittenSha(uri, outcome)
        }
    }

    /**
     * Appends a single redacted JSON line to a bounded JSONL file on `triage-state`.
     * Pass [existingFile] when already read earlier in the run to avoid a redundant GET.
     */
    fun appendJsonLine(
        target: RepoRef,
        path: String,
        jsonLine: String,
        commitMessage: String,
        maxLines: Int = DEFAULT_MAX_HISTORY_LINES,
        existingFile: RemoteStateFile? = null,
        existingFileLoaded: Boolean = false,
    ): String {
        require(maxLines in 1..HARD_MAX_HISTORY_LINES) { "maxLines must be 1..$HARD_MAX_HISTORY_LINES" }
        validatePath(path)
        writeGuard.authorize(WriteOp.UPDATE_AGENT_STATE_BRANCH, target)

        val sanitizedLine = Redactor.redact(jsonLine)
            .replace("\r", " ")
            .replace("\n", " ")
            .trim()
        require(sanitizedLine.isNotEmpty()) { "jsonLine must not be blank" }

        val existing = if (existingFileLoaded || existingFile != null) existingFile else readFile(target, path)
        val existingLines = existing?.content
            ?.lineSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toMutableList()
            ?: mutableListOf()
        existingLines.add(sanitizedLine)
        val bounded = if (existingLines.size > maxLines) {
            existingLines.takeLast(maxLines)
        } else {
            existingLines
        }
        val updatedContent = bounded.joinToString("\n") + "\n"
        return writeFile(
            target = target,
            path = path,
            content = updatedContent,
            commitMessage = commitMessage,
            existingSha = existing?.sha,
        )
    }

    private data class PutOutcome(val statusCode: Int, val body: String)

    private fun putContents(
        uri: URI,
        token: String,
        message: String,
        base64Content: String,
        sha: String?,
    ): PutOutcome {
        val payload = linkedMapOf<String, Any>(
            "message" to message,
            "content" to base64Content,
            "branch" to branch,
        )
        if (!sha.isNullOrBlank()) {
            payload["sha"] = sha
        }
        val bodyBytes = mapper.writeValueAsString(payload).toByteArray(StandardCharsets.UTF_8)
        return gate.call(OutboundKind.GITHUB) {
            val request = HttpRequest.newBuilder(uri)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bodyBytes))
                .timeout(requestTimeout)
                .header("Accept", "application/vnd.github+json")
                .header("Content-Type", "application/json")
                .header("X-GitHub-Api-Version", GitHubRestReadPort.API_VERSION)
                .header("User-Agent", GitHubRestReadPort.USER_AGENT)
                .header("Authorization", "Bearer $token")
                .build()
            val response = try {
                httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            } catch (e: Exception) {
                throw GitHubStateBranchException(
                    "GitHub PUT ${uri.path} failed: ${Redactor.redact(e.message ?: e.javaClass.simpleName)}",
                    e,
                )
            }
            PutOutcome(response.statusCode(), response.body())
        }
    }

    private fun extractWrittenSha(uri: URI, outcome: PutOutcome): String {
        if (outcome.statusCode !in 200..299) {
            throw GitHubStateBranchException(
                "GitHub PUT ${uri.path} returned HTTP ${outcome.statusCode}: ${Redactor.excerpt(outcome.body, 160)}",
            )
        }
        val root = try {
            mapper.readTree(outcome.body)
        } catch (e: Exception) {
            throw GitHubStateBranchException("Invalid JSON from GitHub Contents PUT ${uri.path}", e)
        }
        return root.path("content").path("sha").asString("").takeIf { it.isNotBlank() }
            ?: throw GitHubStateBranchException("GitHub Contents PUT ${uri.path} missing content.sha")
    }

    private fun contentsUri(target: RepoRef, path: String, includeRef: Boolean): URI {
        val encodedPath = path.split('/').joinToString("/") { URLEncoder.encode(it, StandardCharsets.UTF_8) }
        val suffix = if (includeRef) "?ref=${URLEncoder.encode(branch, StandardCharsets.UTF_8)}" else ""
        return URI.create("$normalizedBaseUrl/repos/${target.owner}/${target.name}/contents/$encodedPath$suffix")
    }

    private fun resolveReadToken(target: RepoRef): String? =
        readTokenProvider?.invoke()?.takeIf { it.isNotBlank() }
            ?: writeTokenProvider?.invoke(target)?.takeIf { it.isNotBlank() }
            ?: env(STATE_TOKEN_ENV)?.takeIf { it.isNotBlank() }
            ?: env(GitHubRestReadPort.READ_TOKEN_ENV)?.takeIf { it.isNotBlank() }

    private fun resolveWriteToken(target: RepoRef, uri: URI): String =
        writeTokenProvider?.invoke(target)?.takeIf { it.isNotBlank() }
            ?: env(STATE_TOKEN_ENV)?.takeIf { it.isNotBlank() }
            ?: throw GitHubStateBranchException(
                "Neither GitHub App credentials nor $STATE_TOKEN_ENV are set; refusing to write ${uri.path}",
            )

    private fun validatePath(path: String) {
        require(ALLOWED_PATH_REGEX.matches(path) && !path.contains("..")) {
            "State branch path must live under cache/, history/, benchmarks/, or harness/ without traversal: '$path'"
        }
    }

    companion object {
        const val DEFAULT_STATE_BRANCH = "triage-state"
        const val STATE_TOKEN_ENV = "OSM_GITHUB_STATE_TOKEN"
        const val CACHE_FILE_PATH = "cache/classifications.json"
        const val FIXPLAN_CACHE_FILE_PATH = "cache/fixplans.json"
        const val LATEST_HISTORY_PATH = "history/latest.json"
        const val RUNS_HISTORY_PATH = "history/runs.jsonl"
        const val FIX_ATTEMPTS_HISTORY_PATH = "history/fix-attempts.jsonl"
        const val ARCADE_LATEST_PATH = "benchmarks/latest.json"
        const val ARCADE_UPSTREAM_BASELINE_PATH = "benchmarks/upstream-baseline.json"
        const val ARCADE_HISTORY_PATH = "benchmarks/arcade-history.jsonl"
        const val HARNESS_METRICS_PATH = "harness/metrics.jsonl"
        const val HARNESS_LESSONS_PATH = "harness/lessons.json"
        const val MAX_FILE_BYTES = 512 * 1024 // 512 KiB safety cap
        const val DEFAULT_MAX_HISTORY_LINES = 500
        const val HARD_MAX_HISTORY_LINES = 2_000

        private val ALLOWED_PATH_REGEX = Regex("^(cache|history|benchmarks|harness)/[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$")
    }
}
