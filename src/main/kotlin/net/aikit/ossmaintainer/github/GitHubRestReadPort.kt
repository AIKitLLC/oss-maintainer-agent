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

import net.aikit.ossmaintainer.domain.ForkCiRun
import net.aikit.ossmaintainer.domain.ForkPrSummary
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.UpstreamItem
import net.aikit.ossmaintainer.guard.Redactor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.zip.ZipInputStream

class GitHubReadException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Thin, strictly read-only (GET-only) GitHub REST v3 adapter for [GitHubReadPort].
 * Always wrap with [GuardedGitHubReadPort] (done automatically by `UpstreamTriageAgent`).
 *
 * Optional read-only token is read from `OSM_GITHUB_READ_TOKEN` (or `GITHUB_TOKEN`) via [env],
 * never stored in settings, and never logged.
 */
class GitHubRestReadPort(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val env: (String) -> String? = System::getenv,
    private val clock: Clock = Clock.systemUTC(),
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
    private val requestTimeout: Duration = Duration.ofSeconds(15),
    private val maxResponseBytes: Int = DEFAULT_MAX_RESPONSE_BYTES,
    private val defaultBranch: String = "main",
    private val tokenProvider: (() -> String?)? = null,
    private val sleepFn: (Long) -> Unit = Thread::sleep,
) : GitHubReadPort {

    private val mapper: JsonMapper = JsonMapper.builder().build()
    private val normalizedBaseUrl: String = baseUrl.trimEnd('/')

    init {
        val uri = URI.create(normalizedBaseUrl)
        require(uri.scheme == "https" || uri.scheme == "http") {
            "baseUrl must use http or https scheme"
        }
        require(BRANCH_PATTERN.matches(defaultBranch)) {
            "invalid branch name: $defaultBranch"
        }
        require(maxResponseBytes in 1024..HARD_MAX_RESPONSE_BYTES) {
            "maxResponseBytes must be 1024..$HARD_MAX_RESPONSE_BYTES"
        }
    }

    override fun openItems(repo: RepoRef, limit: Int): List<UpstreamItem> {
        validateRepo(repo)
        val boundedLimit = limit.coerceIn(1, MAX_PAGE_SIZE)
        val uri = URI.create(
            "$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/issues" +
                "?state=open&per_page=$boundedLimit&sort=updated&direction=desc",
        )
        val root = getJson(uri)
        if (!root.isArray) {
            throw GitHubReadException("GitHub issues response was not a JSON array for ${repo.fullName}")
        }
        val items = ArrayList<UpstreamItem>(root.size())
        for (node in root) {
            items += parseUpstreamItem(node)
        }
        return items
    }

    override fun compare(fork: RepoRef, upstream: RepoRef): SyncLag {
        validateRepo(fork)
        validateRepo(upstream)
        val uri = URI.create(
            "$normalizedBaseUrl/repos/${fork.owner}/${fork.name}/compare/" +
                "${upstream.owner}:$defaultBranch...${fork.owner}:$defaultBranch",
        )
        val root = getJson(uri)
        val ahead = root.path("ahead_by").asInt(-1)
        val behind = root.path("behind_by").asInt(-1)
        if (ahead < 0 || behind < 0) {
            throw GitHubReadException(
                "GitHub compare response missing ahead_by/behind_by for ${fork.fullName} vs ${upstream.fullName}",
            )
        }
        return SyncLag(ahead = ahead, behind = behind, checkedAt = clock.instant())
    }

    override fun recentWorkflowRuns(repo: RepoRef, limit: Int): List<ForkCiRun> {
        validateRepo(repo)
        val boundedLimit = limit.coerceIn(1, MAX_VISIBILITY_PAGE_SIZE)
        val uri = URI.create(
            "$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/actions/runs?per_page=$boundedLimit",
        )
        val root = getJson(uri)
        val runsNode = root.path("workflow_runs")
        if (!runsNode.isArray) return emptyList()
        val runs = ArrayList<ForkCiRun>(runsNode.size())
        for (node in runsNode) {
            val id = node.path("id").asLong(0L)
            if (id <= 0L) continue
            val name = node.path("name").asString("workflow")
            val status = node.path("status").asString("unknown")
            val conclusionNode = node.path("conclusion")
            val conclusion = if (conclusionNode.isMissingNode || conclusionNode.isNull) null else conclusionNode.asString("")
            val createdAtRaw = node.path("created_at").asString("")
            val createdAt = try {
                Instant.parse(createdAtRaw)
            } catch (e: Exception) {
                throw GitHubReadException("Invalid created_at timestamp for workflow run $id", e)
            }
            val url = node.path("html_url").asString("")
            runs += ForkCiRun(id, name, status, conclusion, createdAt, url)
        }
        return runs
    }

    override fun pullRequests(repo: RepoRef, limit: Int): List<ForkPrSummary> {
        validateRepo(repo)
        val boundedLimit = limit.coerceIn(1, MAX_PAGE_SIZE)
        val uri = URI.create(
            "$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/pulls" +
                "?state=all&sort=updated&direction=desc&per_page=$boundedLimit",
        )
        val root = getJson(uri)
        if (!root.isArray) {
            throw GitHubReadException("GitHub pulls response was not a JSON array for ${repo.fullName}")
        }
        val prs = ArrayList<ForkPrSummary>(root.size())
        for (node in root) {
            val number = node.path("number").asInt(0)
            if (number <= 0) continue
            val title = node.path("title").asString("")
            val state = node.path("state").asString("unknown")
            val mergedAtNode = node.path("merged_at")
            val mergedAtRaw = if (mergedAtNode.isMissingNode || mergedAtNode.isNull) "" else mergedAtNode.asString("")
            val merged = mergedAtRaw.isNotBlank()
            val mergedAt = try {
                if (merged) Instant.parse(mergedAtRaw) else null
            } catch (e: Exception) {
                throw GitHubReadException("Invalid merged_at timestamp for PR #$number", e)
            }
            val headBranch = node.path("head").path("ref").asString("")
            val updatedAtRaw = node.path("updated_at").asString("")
            val updatedAt = try {
                Instant.parse(updatedAtRaw)
            } catch (e: Exception) {
                throw GitHubReadException("Invalid updated_at timestamp for PR #$number", e)
            }
            val url = node.path("html_url").asString("")
            prs += ForkPrSummary(number, title, state, merged, headBranch, updatedAt, url, mergedAt)
        }
        return prs
    }

    /**
     * Downloads a workflow run artifact zip and extracts the first matching JSON entry in memory.
     * Follows at most one validated redirect to external artifact storage WITHOUT forwarding the
     * GitHub Authorization header, and enforces bounded zip decompression size.
     */
    override fun downloadWorkflowArtifactJson(
        repo: RepoRef,
        workflowRunId: Long,
        artifactNames: List<String>,
        jsonEntryNames: List<String>,
    ): String? {
        validateRepo(repo)
        require(workflowRunId > 0) { "workflowRunId must be positive" }
        val artifactsUri = URI.create(
            "$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/actions/runs/$workflowRunId/artifacts?per_page=30",
        )
        val root = getJson(artifactsUri)
        val artifactsNode = root.path("artifacts")
        if (!artifactsNode.isArray) return null

        val matchingArtifactId = artifactNames.firstNotNullOfOrNull { desired ->
            artifactsNode.firstOrNull { node ->
                !node.path("expired").asBoolean(false) &&
                    node.path("name").asString("").equals(desired, ignoreCase = true)
            }?.path("id")?.asLong(0L)?.takeIf { it > 0L }
        } ?: return null

        val zipUri = URI.create(
            "$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/actions/artifacts/$matchingArtifactId/zip",
        )
        val zipBytes = downloadArtifactZipBytes(zipUri) ?: return null
        return extractMatchingJsonFromZip(zipBytes, jsonEntryNames)
    }

    private fun downloadArtifactZipBytes(zipUri: URI): ByteArray? {
        val builder = HttpRequest.newBuilder(zipUri)
            .GET()
            .timeout(requestTimeout)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", API_VERSION)
            .header("User-Agent", USER_AGENT)
        resolveReadToken()?.let { token ->
            builder.header("Authorization", "Bearer $token")
        }
        val response = try {
            httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: Exception) {
            throw GitHubReadException(
                "GitHub artifact GET failed for ${zipUri.path}: ${Redactor.redact(e.message ?: e.javaClass.simpleName)}",
                e,
            )
        }
        val status = response.statusCode()
        if (status in listOf(301, 302, 303, 307, 308)) {
            response.body().close()
            val location = response.headers().firstValue("location").orElse("")
            if (location.isBlank()) return null
            val redirectUri = URI.create(location)
            val isAllowedRedirect = redirectUri.scheme == "https" ||
                (redirectUri.scheme == "http" && redirectUri.host in setOf("127.0.0.1", "localhost"))
            if (!isAllowedRedirect) {
                throw GitHubReadException("Refusing unsafe artifact redirect scheme: ${redirectUri.scheme}")
            }
            // Strip Authorization header when following redirect to external blob storage.
            val redirectReq = HttpRequest.newBuilder(redirectUri)
                .GET()
                .timeout(requestTimeout)
                .header("User-Agent", USER_AGENT)
                .build()
            val redirectResp = try {
                httpClient.send(redirectReq, HttpResponse.BodyHandlers.ofInputStream())
            } catch (e: Exception) {
                throw GitHubReadException(
                    "Artifact redirect download failed: ${Redactor.redact(e.message ?: e.javaClass.simpleName)}",
                    e,
                )
            }
            return redirectResp.body().use { stream ->
                if (redirectResp.statusCode() !in 200..299) return@use null
                readBoundedBytes(stream, "artifact-redirect", MAX_ARTIFACT_ZIP_BYTES)
            }
        }
        return response.body().use { stream ->
            if (status !in 200..299) return@use null
            readBoundedBytes(stream, zipUri.path, MAX_ARTIFACT_ZIP_BYTES)
        }
    }

    private fun extractMatchingJsonFromZip(zipBytes: ByteArray, desiredNames: List<String>): String? {
        val desiredLower = desiredNames.map { it.lowercase() }.toSet()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val fileName = entry.name.substringAfterLast('/').lowercase()
                    if (fileName in desiredLower) {
                        val bytes = readBoundedBytes(zis, entry.name, MAX_ARTIFACT_JSON_BYTES)
                        return String(bytes, StandardCharsets.UTF_8)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return null
    }

    private fun readBoundedBytes(stream: InputStream, path: String, limitBytes: Int): ByteArray {
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read == -1) break
            total += read
            if (total > limitBytes) {
                throw GitHubReadException("GitHub response for $path exceeded max size of $limitBytes bytes")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun getJson(uri: URI): JsonNode {
        val requestBuilder = HttpRequest.newBuilder(uri)
            .GET()
            .timeout(requestTimeout)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", API_VERSION)
            .header("User-Agent", USER_AGENT)

        resolveReadToken()?.let { token ->
            requestBuilder.header("Authorization", "Bearer $token")
        }

        val response = try {
            sendWithTransient5xxRetry(
                statusOf = { it.statusCode() },
                onRetry = { it.body().close() },
                sleepFn = sleepFn,
            ) {
                httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofInputStream())
            }
        } catch (e: Exception) {
            throw GitHubReadException(
                "GitHub GET failed for ${uri.path}: ${Redactor.redact(e.message ?: e.javaClass.simpleName)}",
                e,
            )
        }

        val bodyText = response.body().use { stream -> readBoundedUtf8(stream, uri.path) }
        if (response.statusCode() !in 200..299) {
            val excerpt = Redactor.excerpt(bodyText, 160)
            throw GitHubReadException("GitHub GET ${uri.path} returned HTTP ${response.statusCode()}: $excerpt")
        }

        return try {
            mapper.readTree(bodyText)
        } catch (e: Exception) {
            throw GitHubReadException("Invalid JSON from GitHub GET ${uri.path}", e)
        }
    }

    private fun readBoundedUtf8(stream: InputStream, path: String): String {
        val buffer = ByteArray(8192)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxResponseBytes) {
                throw GitHubReadException("GitHub response for $path exceeded max size of $maxResponseBytes bytes")
            }
            out.write(buffer, 0, read)
        }
        return out.toString(StandardCharsets.UTF_8)
    }

    private fun resolveReadToken(): String? =
        tokenProvider?.invoke()?.takeIf { it.isNotBlank() }
            ?: env(READ_TOKEN_ENV)?.takeIf { it.isNotBlank() }
            ?: env(FALLBACK_TOKEN_ENV)?.takeIf { it.isNotBlank() }

    private fun parseUpstreamItem(node: JsonNode): UpstreamItem {
        val number = node.path("number").asInt(0)
        require(number > 0) { "GitHub issue item missing positive number" }
        val title = node.path("title").asString("")
        val body = if (node.path("body").isMissingNode || node.path("body").isNull) "" else node.path("body").asString("")
        val labelsNode = node.path("labels")
        val labels = buildSet {
            if (labelsNode.isArray) {
                for (label in labelsNode) {
                    val name = label.path("name").asString("")
                    if (name.isNotBlank()) add(name)
                }
            }
        }
        val isPr = node.has("pull_request") && !node.path("pull_request").isNull
        val updatedAtRaw = node.path("updated_at").asString("")
        val updatedAt = try {
            Instant.parse(updatedAtRaw)
        } catch (e: Exception) {
            throw GitHubReadException("Invalid updated_at timestamp for issue #$number", e)
        }
        val url = node.path("html_url").asString("")
        val commentCount = node.path("comments").asInt(0).coerceAtLeast(0)
        return UpstreamItem(
            number = number,
            title = title,
            body = body,
            labels = labels,
            isPullRequest = isPr,
            updatedAt = updatedAt,
            url = url,
            commentCount = commentCount,
        )
    }

    private fun validateRepo(repo: RepoRef) {
        require(SEGMENT_PATTERN.matches(repo.owner) && repo.owner != "." && repo.owner != "..") {
            "Invalid repository owner: ${Redactor.excerpt(repo.owner, 40)}"
        }
        require(SEGMENT_PATTERN.matches(repo.name) && repo.name != "." && repo.name != "..") {
            "Invalid repository name: ${Redactor.excerpt(repo.name, 40)}"
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.github.com"
        const val API_VERSION = "2022-11-28"
        const val USER_AGENT = "oss-maintainer-agent/0.1.0"
        const val READ_TOKEN_ENV = "OSM_GITHUB_READ_TOKEN"
        const val FALLBACK_TOKEN_ENV = "GITHUB_TOKEN"
        const val MAX_PAGE_SIZE = 100
        const val MAX_VISIBILITY_PAGE_SIZE = 30
        const val DEFAULT_MAX_RESPONSE_BYTES = 5 * 1024 * 1024
        const val HARD_MAX_RESPONSE_BYTES = 10 * 1024 * 1024
        const val MAX_ARTIFACT_ZIP_BYTES = 2 * 1024 * 1024
        const val MAX_ARTIFACT_JSON_BYTES = 2 * 1024 * 1024

        private val SEGMENT_PATTERN = Regex("^[A-Za-z0-9._-]+$")
        private val BRANCH_PATTERN = Regex("^[A-Za-z0-9._/-]+$")
    }
}
