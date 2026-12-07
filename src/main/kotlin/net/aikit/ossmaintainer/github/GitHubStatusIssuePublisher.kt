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
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

class GitHubPublishException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Opt-in, strictly target-locked publisher for GitHub visibility on [RepoRef.AGENT_REPO] ONLY.
 *
 * Guardrails:
 * - Every write must pass [WriteGuard.authorize] (`dryRun` must be false, kill switch off,
 *   and target MUST equal [RepoRef.AGENT_REPO] — never upstream, never the fork).
 * - Every HTTP call passes [OutboundGate] (`OutboundKind.GITHUB`).
 * - Outgoing body text passes [Redactor.redact] and is capped at [MAX_BODY_CHARS].
 * - Credentials are read ONLY from `OSM_GITHUB_STATUS_TOKEN` (least-privilege fine-grained token
 *   scoped to `issues:write` on `AIKitLLC/oss-maintainer-agent` only).
 */
class GitHubStatusIssuePublisher(
    private val writeGuard: WriteGuard,
    private val gate: OutboundGate,
    private val baseUrl: String = GitHubRestReadPort.DEFAULT_BASE_URL,
    private val env: (String) -> String? = System::getenv,
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
    private val requestTimeout: Duration = Duration.ofSeconds(15),
    private val tokenProvider: ((RepoRef) -> String?)? = null,
) {
    private val mapper: JsonMapper = JsonMapper.builder().build()
    private val normalizedBaseUrl: String = baseUrl.trimEnd('/')

    init {
        val uri = URI.create(normalizedBaseUrl)
        require(uri.scheme == "https" || uri.scheme == "http") { "baseUrl must use http or https scheme" }
    }

    fun updateStatusIssue(target: RepoRef, issueNumber: Int, markdownBody: String) {
        require(issueNumber > 0) { "issueNumber must be positive" }
        writeGuard.authorize(WriteOp.UPDATE_AGENT_STATUS_ISSUE, target)
        val safeBody = sanitizeBody(markdownBody)
        val uri = URI.create("$normalizedBaseUrl/repos/${target.owner}/${target.name}/issues/$issueNumber")
        val token = resolveStatusToken(target, uri)
        gate.call(OutboundKind.GITHUB) {
            sendJson("PATCH", uri, token, mapOf("body" to safeBody))
        }
    }

    fun postStatusComment(target: RepoRef, issueNumber: Int, markdownComment: String) {
        require(issueNumber > 0) { "issueNumber must be positive" }
        writeGuard.authorize(WriteOp.POST_AGENT_STATUS_COMMENT, target)
        val safeBody = sanitizeBody(markdownComment)
        val uri = URI.create("$normalizedBaseUrl/repos/${target.owner}/${target.name}/issues/$issueNumber/comments")
        val token = resolveStatusToken(target, uri)
        gate.call(OutboundKind.GITHUB) {
            sendJson("POST", uri, token, mapOf("body" to safeBody))
        }
    }

    private fun sanitizeBody(text: String): String =
        Redactor.redact(text).take(MAX_BODY_CHARS)

    private fun resolveStatusToken(target: RepoRef, uri: URI): String =
        tokenProvider?.invoke(target)?.takeIf { it.isNotBlank() }
            ?: env(STATUS_TOKEN_ENV)?.takeIf { it.isNotBlank() }
            ?: throw GitHubPublishException(
                "Neither GitHub App credentials nor $STATUS_TOKEN_ENV are set; refusing to publish to ${uri.path}",
            )

    private fun sendJson(method: String, uri: URI, token: String, payload: Map<String, String>) {

        val bodyBytes = mapper.writeValueAsString(payload).toByteArray(StandardCharsets.UTF_8)
        val request = HttpRequest.newBuilder(uri)
            .method(method, HttpRequest.BodyPublishers.ofByteArray(bodyBytes))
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
            throw GitHubPublishException(
                "GitHub $method ${uri.path} failed: ${Redactor.redact(e.message ?: e.javaClass.simpleName)}",
                e,
            )
        }
        if (response.statusCode() !in 200..299) {
            throw GitHubPublishException(
                "GitHub $method ${uri.path} returned HTTP ${response.statusCode()}: ${Redactor.excerpt(response.body(), 160)}",
            )
        }
    }

    companion object {
        const val STATUS_TOKEN_ENV = "OSM_GITHUB_STATUS_TOKEN"
        const val MAX_BODY_CHARS = 60_000
    }
}
