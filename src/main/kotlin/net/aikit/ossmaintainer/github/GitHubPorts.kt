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
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.OutboundKind

/**
 * Read-only GitHub access. Implemented in CP2 over the official GitHub MCP server (via the
 * Spring AI MCP client shipped with embabel-agent-api) with a read-only tool allowlist, or a thin REST client.
 * Always reach implementations through [GuardedGitHubReadPort], which applies the kill switch and rate cap per request.
 */
interface GitHubReadPort {
    fun openItems(repo: RepoRef, limit: Int): List<UpstreamItem>
    fun compare(fork: RepoRef, upstream: RepoRef): SyncLag
    fun recentWorkflowRuns(repo: RepoRef, limit: Int = 5): List<ForkCiRun> = emptyList()
    fun pullRequests(repo: RepoRef, limit: Int = 10): List<ForkPrSummary> = emptyList()
    fun downloadWorkflowArtifactJson(
        repo: RepoRef,
        workflowRunId: Long,
        artifactNames: List<String>,
        jsonEntryNames: List<String>,
    ): String? = null
}

/**
 * Decorator that sends every [GitHubReadPort] call through the [OutboundGate] (kill switch, then rate cap, fail-closed).
 * Wrap any raw implementation with this; the agent does so itself, so no unguarded path exists.
 */
class GuardedGitHubReadPort(private val delegate: GitHubReadPort, private val gate: OutboundGate) : GitHubReadPort {
    override fun openItems(repo: RepoRef, limit: Int): List<UpstreamItem> =
        gate.call(OutboundKind.GITHUB) { delegate.openItems(repo, limit) }

    override fun compare(fork: RepoRef, upstream: RepoRef): SyncLag =
        gate.call(OutboundKind.GITHUB) { delegate.compare(fork, upstream) }

    override fun recentWorkflowRuns(repo: RepoRef, limit: Int): List<ForkCiRun> =
        gate.call(OutboundKind.GITHUB) { delegate.recentWorkflowRuns(repo, limit) }

    override fun pullRequests(repo: RepoRef, limit: Int): List<ForkPrSummary> =
        gate.call(OutboundKind.GITHUB) { delegate.pullRequests(repo, limit) }

    override fun downloadWorkflowArtifactJson(
        repo: RepoRef,
        workflowRunId: Long,
        artifactNames: List<String>,
        jsonEntryNames: List<String>,
    ): String? = gate.call(OutboundKind.GITHUB) {
        delegate.downloadWorkflowArtifactJson(repo, workflowRunId, artifactNames, jsonEntryNames)
    }
}

internal val TRANSIENT_GITHUB_HTTP_STATUSES: Set<Int> = setOf(500, 502, 503, 504)
internal val TRANSIENT_GITHUB_BACKOFF_MS: List<Long> = listOf(500L, 1_500L)

/**
 * Retries strictly idempotent GitHub HTTP calls on transient 5xx responses (500, 502, 503, 504)
 * with bounded backoff (1 initial + 2 retries). Never retries 4xx or swallows safety-stop exceptions.
 */
internal fun <T> sendWithTransient5xxRetry(
    statusOf: (T) -> Int,
    onRetry: (T) -> Unit = {},
    backoffMs: List<Long> = TRANSIENT_GITHUB_BACKOFF_MS,
    sleepFn: (Long) -> Unit = Thread::sleep,
    attempt: () -> T,
): T {
    val maxAttempts = backoffMs.size + 1
    var last: T? = null
    for (idx in 0 until maxAttempts) {
        val response = attempt()
        last = response
        if (statusOf(response) !in TRANSIENT_GITHUB_HTTP_STATUSES || idx >= backoffMs.size) {
            return response
        }
        onRetry(response)
        sleepFn(backoffMs[idx])
    }
    return checkNotNull(last)
}
