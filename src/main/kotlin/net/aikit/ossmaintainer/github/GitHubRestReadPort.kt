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
import net.aikit.ossmaintainer.domain.SyncLag
import net.aikit.ossmaintainer.domain.UpstreamItem
import net.aikit.ossmaintainer.guard.Redactor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant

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
            httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofInputStream())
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
        env(READ_TOKEN_ENV)?.takeIf { it.isNotBlank() }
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
        return UpstreamItem(
            number = number,
            title = title,
            body = body,
            labels = labels,
            isPullRequest = isPr,
            updatedAt = updatedAt,
            url = url,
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
        const val DEFAULT_MAX_RESPONSE_BYTES = 5 * 1024 * 1024
        const val HARD_MAX_RESPONSE_BYTES = 10 * 1024 * 1024

        private val SEGMENT_PATTERN = Regex("^[A-Za-z0-9._-]+$")
        private val BRANCH_PATTERN = Regex("^[A-Za-z0-9._/-]+$")
    }
}
