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
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant

data class ForkPrDetail(
    val number: Int,
    val nodeId: String,
    val title: String,
    val body: String,
    val draft: Boolean,
    val state: String,
    val headRef: String,
    val headSha: String,
    val headRepoFullName: String,
    val baseRef: String,
    val authorLogin: String,
    val mergeable: Boolean?,
    val mergeableState: String?,
    val url: String,
    val updatedAt: Instant,
)

data class ForkPrFile(
    val filename: String,
    val status: String,
    val additions: Int,
    val deletions: Int,
    val changes: Int,
    val patch: String?,
)

data class ForkCiJob(
    val name: String,
    val status: String,
    val conclusion: String?,
    val workflowName: String,
    val htmlUrl: String,
)

data class CreatedForkPr(
    val number: Int,
    val url: String,
    val headBranch: String,
    val baseBranch: String,
    val draft: Boolean,
)

/** Full new content of one file in a fork fix commit. */
data class ForkFileChange(val path: String, val content: String)

/** A commit and the tree it points at; equal [treeSha] means identical file content. */
data class ForkCommit(val sha: String, val treeSha: String)

class GitHubForkPrException(
    message: String,
    cause: Throwable? = null,
    val statusCode: Int? = null,
) : RuntimeException(message, cause)

/**
 * Target-locked GitHub port for inspecting, reviewing, marking ready, and squash-merging
 * eligible automated pull requests on [RepoRef.FORK] only.
 */
interface GitHubForkPrPort {
    fun listOpenPullRequests(repo: RepoRef, limit: Int = 20): List<ForkPrDetail>
    fun pullRequestDetail(repo: RepoRef, prNumber: Int): ForkPrDetail
    fun pullRequestFiles(repo: RepoRef, prNumber: Int): List<ForkPrFile>
    fun workflowJobsForHeadSha(repo: RepoRef, headSha: String): List<ForkCiJob>
    fun existingAuditCommentMarkers(repo: RepoRef, prNumber: Int): Set<String>
    fun postPrReview(repo: RepoRef, prNumber: Int, headSha: String, body: String, approve: Boolean)
    fun markPrReadyForReview(repo: RepoRef, prNodeId: String)
    fun squashMergePr(repo: RepoRef, prNumber: Int, headSha: String, commitTitle: String)
    fun closePr(repo: RepoRef, prNumber: Int, commentBody: String)
    fun deleteBranch(repo: RepoRef, branchName: String, allowedPrefix: String)
}

/**
 * Target-locked CP3 port for creating fix branches and opening pull requests strictly inside [RepoRef.FORK].
 * Upstream writes do not exist and are rejected by [WriteGuard].
 */
interface GitHubForkBranchPrPort {
    /** Head commit of [branchName], or `null` when the branch does not exist. */
    fun branchHead(repo: RepoRef, branchName: String = "main"): ForkCommit?

    /**
     * Creates a commit on top of [base] holding [files], without moving any branch.
     * Fails when the files do not change anything, because GitHub rejects a PR without commits.
     */
    fun commitFiles(repo: RepoRef, base: ForkCommit, message: String, files: List<ForkFileChange>): ForkCommit
    fun createBranch(repo: RepoRef, branchName: String, fromSha: String)
    fun findOpenPullRequest(repo: RepoRef, headBranch: String): CreatedForkPr?
    fun openPullRequest(
        repo: RepoRef,
        title: String,
        headBranch: String,
        baseBranch: String = "main",
        body: String,
        draft: Boolean = false,
    ): CreatedForkPr
}

/**
 * REST + GraphQL implementation of [GitHubForkPrPort] and [GitHubForkBranchPrPort].
 *
 * Security invariants:
 * - Read operations use least-privilege read tokens (`tokenForRead()`).
 * - Write operations require [WriteGuard.authorize] (strictly [RepoRef.FORK] only) and use
 *   downscoped fork tokens (`tokenForForkPr(repo)`).
 * - Every outbound HTTP call passes [OutboundGate] (`OutboundKind.GITHUB`).
 * - Merge passes the exact audited `headSha` so GitHub atomically rejects stale merges (`409`).
 */
class GitHubRestForkPrPort(
    private val writeGuard: WriteGuard,
    private val gate: OutboundGate,
    private val readTokenProvider: (() -> String?)? = null,
    private val forkWriteTokenProvider: ((RepoRef) -> String?)? = null,
    private val baseUrl: String = GitHubRestReadPort.DEFAULT_BASE_URL,
    private val env: (String) -> String? = System::getenv,
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
    private val requestTimeout: Duration = Duration.ofSeconds(20),
    private val sleepFn: (Long) -> Unit = Thread::sleep,
) : GitHubForkPrPort, GitHubForkBranchPrPort {

    private val mapper: JsonMapper = JsonMapper.builder().build()
    private val normalizedBaseUrl: String = baseUrl.trimEnd('/')

    init {
        val uri = URI.create(normalizedBaseUrl)
        require(uri.scheme == "https" || uri.scheme == "http") { "baseUrl must use http or https scheme" }
    }

    override fun listOpenPullRequests(repo: RepoRef, limit: Int): List<ForkPrDetail> {
        val perPage = limit.coerceIn(1, 50)
        val uri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/pulls?state=open&sort=updated&direction=desc&per_page=$perPage")
        val root = getJson(uri)
        if (!root.isArray) return emptyList()
        val results = mutableListOf<ForkPrDetail>()
        for (node in root) {
            parsePrDetail(node)?.let { results += it }
        }
        return results
    }

    override fun pullRequestDetail(repo: RepoRef, prNumber: Int): ForkPrDetail {
        val uri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/pulls/$prNumber")
        val root = getJson(uri)
        return parsePrDetail(root)
            ?: throw GitHubForkPrException("Could not parse pull request #$prNumber from ${repo.fullName}")
    }

    override fun pullRequestFiles(repo: RepoRef, prNumber: Int): List<ForkPrFile> {
        val uri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/pulls/$prNumber/files?per_page=100")
        val root = getJson(uri)
        if (!root.isArray) return emptyList()
        val files = mutableListOf<ForkPrFile>()
        for (node in root) {
            files += ForkPrFile(
                filename = node.path("filename").asString(""),
                status = node.path("status").asString(""),
                additions = node.path("additions").asInt(0),
                deletions = node.path("deletions").asInt(0),
                changes = node.path("changes").asInt(0),
                patch = node.path("patch").takeIf { !it.isMissingNode && !it.isNull }?.asString(""),
            )
        }
        return files
    }

    override fun workflowJobsForHeadSha(repo: RepoRef, headSha: String): List<ForkCiJob> {
        val encSha = URLEncoder.encode(headSha, StandardCharsets.UTF_8)
        val runsUri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/actions/runs?head_sha=$encSha&per_page=50")
        val runsRoot = getJson(runsUri)
        val runs = runsRoot.path("workflow_runs")
        if (!runs.isArray) return emptyList()

        val allJobs = mutableListOf<ForkCiJob>()
        for (run in runs) {
            val runId = run.path("id").asLong(0L)
            if (runId <= 0L) continue
            val runConclusion = run.path("conclusion").asString("")
            if (runConclusion.equals("skipped", ignoreCase = true)) continue
            val wfName = run.path("name").asString("")
            val jobsUri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/actions/runs/$runId/jobs?per_page=100")
            val jobsRoot = getJson(jobsUri)
            val jobs = jobsRoot.path("jobs")
            if (!jobs.isArray) continue
            for (job in jobs) {
                val conclusionNode = job.path("conclusion")
                allJobs += ForkCiJob(
                    name = job.path("name").asString(""),
                    status = job.path("status").asString(""),
                    conclusion = if (conclusionNode.isMissingNode || conclusionNode.isNull) null else conclusionNode.asString(""),
                    workflowName = wfName,
                    htmlUrl = job.path("html_url").asString(""),
                )
            }
        }
        return allJobs
    }

    override fun existingAuditCommentMarkers(repo: RepoRef, prNumber: Int): Set<String> {
        val markers = mutableSetOf<String>()
        val reviewsUri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/pulls/$prNumber/reviews?per_page=50")
        val reviewsRoot = getJson(reviewsUri)
        if (reviewsRoot.isArray) {
            for (review in reviewsRoot) {
                AUDIT_MARKER_REGEX.findAll(review.path("body").asString("")).forEach { markers += it.value }
            }
        }
        val commentsUri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/issues/$prNumber/comments?per_page=50")
        val commentsRoot = getJson(commentsUri)
        if (commentsRoot.isArray) {
            for (comment in commentsRoot) {
                AUDIT_MARKER_REGEX.findAll(comment.path("body").asString("")).forEach { markers += it.value }
            }
        }
        return markers
    }

    override fun postPrReview(repo: RepoRef, prNumber: Int, headSha: String, body: String, approve: Boolean) {
        writeGuard.authorize(WriteOp.REVIEW_FORK_PR, repo)
        val safeBody = Redactor.redact(body).take(MAX_BODY_CHARS)
        val uri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/pulls/$prNumber/reviews")
        val token = resolveWriteToken(repo)
        val desiredEvent = if (approve) "APPROVE" else "COMMENT"
        val status = sendJsonStatus(
            method = "POST",
            uri = uri,
            token = token,
            payload = mapOf(
                "commit_id" to headSha,
                "event" to desiredEvent,
                "body" to safeBody,
            ),
        )
        if (status == 422 && approve) {
            // Gracefully fall back to COMMENT if GitHub disallows self-approval for the acting identity.
            sendJsonChecked(
                method = "POST",
                uri = uri,
                token = token,
                payload = mapOf(
                    "commit_id" to headSha,
                    "event" to "COMMENT",
                    "body" to safeBody,
                ),
            )
        } else if (status !in 200..299) {
            throw GitHubForkPrException("GitHub POST ${uri.path} returned HTTP $status")
        }
    }

    override fun markPrReadyForReview(repo: RepoRef, prNodeId: String) {
        require(prNodeId.isNotBlank()) { "prNodeId must not be blank" }
        writeGuard.authorize(WriteOp.MARK_FORK_PR_READY, repo)
        val uri = URI.create("$normalizedBaseUrl/graphql")
        val token = resolveWriteToken(repo)
        val query = """
            mutation(${'$'}id: ID!) {
              markPullRequestReadyForReview(input: { pullRequestId: ${'$'}id }) {
                pullRequest {
                  id
                  isDraft
                }
              }
            }
        """.trimIndent()
        val responseBody = sendJsonChecked(
            method = "POST",
            uri = uri,
            token = token,
            payload = mapOf(
                "query" to query,
                "variables" to mapOf("id" to prNodeId),
            ),
        )
        val root = mapper.readTree(responseBody)
        val errors = root.path("errors")
        if (errors.isArray && errors.size() > 0) {
            throw GitHubForkPrException("GraphQL markPullRequestReadyForReview error: ${Redactor.excerpt(errors.toString(), 200)}")
        }
    }

    override fun squashMergePr(repo: RepoRef, prNumber: Int, headSha: String, commitTitle: String) {
        writeGuard.authorize(WriteOp.MERGE_FORK_PR, repo)
        val uri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/pulls/$prNumber/merge")
        val token = resolveWriteToken(repo)
        val safeTitle = Redactor.redact(commitTitle).take(200)
        sendJsonChecked(
            method = "PUT",
            uri = uri,
            token = token,
            payload = mapOf(
                "commit_title" to safeTitle,
                "sha" to headSha,
                "merge_method" to "squash",
            ),
        )
    }

    override fun closePr(repo: RepoRef, prNumber: Int, commentBody: String) {
        writeGuard.authorize(WriteOp.CLOSE_STALE_FORK_PR, repo)
        val token = resolveWriteToken(repo)
        val safeBody = Redactor.redact(commentBody).take(MAX_BODY_CHARS)
        val commentUri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/issues/$prNumber/comments")
        sendJsonChecked(
            method = "POST",
            uri = commentUri,
            token = token,
            payload = mapOf("body" to safeBody),
        )
        val prUri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/pulls/$prNumber")
        sendJsonChecked(
            method = "PATCH",
            uri = prUri,
            token = token,
            payload = mapOf("state" to "closed"),
        )
    }

    override fun deleteBranch(repo: RepoRef, branchName: String, allowedPrefix: String) {
        require(allowedPrefix.isNotBlank()) { "allowedPrefix must not be blank" }
        require(branchName != "main" && branchName != "master" && branchName.startsWith(allowedPrefix)) {
            "Refusing to delete branch '$branchName' outside allowed prefix '$allowedPrefix'"
        }
        writeGuard.authorize(WriteOp.MERGE_FORK_PR, repo)
        val encodedBranch = branchName.split('/').joinToString("/") { URLEncoder.encode(it, StandardCharsets.UTF_8) }
        val uri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/git/refs/heads/$encodedBranch")
        val token = resolveWriteToken(repo)
        gate.call(OutboundKind.GITHUB) {
            val request = HttpRequest.newBuilder(uri)
                .DELETE()
                .timeout(requestTimeout)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", GitHubRestReadPort.API_VERSION)
                .header("User-Agent", GitHubRestReadPort.USER_AGENT)
                .header("Authorization", "Bearer $token")
                .build()
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            if (response.statusCode() !in 200..299 && response.statusCode() != 422 && response.statusCode() != 404) {
                throw GitHubForkPrException(
                    "GitHub DELETE ${uri.path} returned HTTP ${response.statusCode()}: ${Redactor.excerpt(response.body(), 160)}",
                )
            }
        }
    }

    override fun branchHead(repo: RepoRef, branchName: String): ForkCommit? {
        require(branchName.isNotBlank() && !branchName.contains("..")) { "Invalid branchName: '$branchName'" }
        val encodedBranch = branchName.split('/').joinToString("/") { URLEncoder.encode(it, StandardCharsets.UTF_8) }
        val refUri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/git/ref/heads/$encodedBranch")
        val ref = try {
            getJson(refUri)
        } catch (e: GitHubForkPrException) {
            if (e.statusCode == 404) return null
            throw e
        }
        val sha = requiredText(ref.path("object").path("sha"), "object.sha", refUri)
        val commitUri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/git/commits/$sha")
        return ForkCommit(sha, requiredText(getJson(commitUri).path("tree").path("sha"), "tree.sha", commitUri))
    }

    override fun commitFiles(repo: RepoRef, base: ForkCommit, message: String, files: List<ForkFileChange>): ForkCommit {
        require(files.size in 1..MAX_FIX_FILES) { "A fix commit must change 1..$MAX_FIX_FILES files (got ${files.size})" }
        files.forEach { validateFixFile(it) }
        writeGuard.authorize(WriteOp.CREATE_FORK_BRANCH, repo)
        val token = resolveWriteToken(repo)
        val gitUrl = "$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/git"

        val treeUri = URI.create("$gitUrl/trees")
        val treeSha = postForSha(
            treeUri,
            token,
            mapOf(
                "base_tree" to base.treeSha,
                "tree" to files.map { mapOf("path" to it.path, "mode" to "100644", "type" to "blob", "content" to it.content) },
            ),
        )
        if (treeSha == base.treeSha) {
            throw GitHubForkPrException("Fix files are identical to base ${base.sha.take(9)}; refusing to create an empty commit")
        }
        val commitSha = postForSha(
            URI.create("$gitUrl/commits"),
            token,
            mapOf("message" to Redactor.redact(message), "tree" to treeSha, "parents" to listOf(base.sha)),
        )
        return ForkCommit(commitSha, treeSha)
    }

    private fun validateFixFile(file: ForkFileChange) {
        val segments = file.path.split('/')
        require(file.path.isNotBlank() && !file.path.contains('\\') && segments.none { it.isBlank() || it == "." || it == ".." }) {
            "Unsafe fix file path: '${Redactor.excerpt(file.path, 120)}'"
        }
        require(segments.first().lowercase() !in setOf(".git", ".github")) {
            "Fix commits must not touch '${segments.first()}'"
        }
        // Source is never silently rewritten by redaction, so secret-like content is refused instead.
        require(Redactor.redact(file.content) == file.content) {
            "Fix file '${Redactor.excerpt(file.path, 120)}' contains secret-like content"
        }
    }

    private fun postForSha(uri: URI, token: String, payload: Map<String, Any>): String {
        val body = sendJsonChecked(method = "POST", uri = uri, token = token, payload = payload)
        val root = try {
            mapper.readTree(body)
        } catch (e: Exception) {
            throw GitHubForkPrException("Invalid JSON returned from POST ${uri.path}", e)
        }
        return requiredText(root.path("sha"), "sha", uri)
    }

    private fun requiredText(node: JsonNode, field: String, uri: URI): String =
        node.asString("").trim().takeIf { it.isNotBlank() }
            ?: throw GitHubForkPrException("GitHub response from ${uri.path} missing $field")

    override fun findOpenPullRequest(repo: RepoRef, headBranch: String): CreatedForkPr? {
        val head = URLEncoder.encode("${repo.owner}:$headBranch", StandardCharsets.UTF_8)
        val uri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/pulls?state=open&head=$head&per_page=10")
        return getJson(uri).mapNotNull { parsePrDetail(it) }
            .firstOrNull { it.headRef == headBranch && it.headRepoFullName.equals(repo.fullName, ignoreCase = true) }
            ?.let { CreatedForkPr(it.number, it.url, it.headRef, it.baseRef, it.draft) }
    }

    override fun createBranch(repo: RepoRef, branchName: String, fromSha: String) {
        require(branchName.isNotBlank() && branchName != "main" && branchName != "master" && !branchName.contains("..")) {
            "Refusing to create protected or invalid branch '$branchName'"
        }
        require(ALLOWED_FIX_BRANCH_REGEX.matches(branchName)) {
            "Branch '$branchName' must start with 'fix/issue-' or 'auto/fix-' using safe characters"
        }
        require(SHA_REGEX.matches(fromSha)) { "Invalid base commit SHA: '$fromSha'" }
        writeGuard.authorize(WriteOp.CREATE_FORK_BRANCH, repo)
        val uri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/git/refs")
        val token = resolveWriteToken(repo)
        val status = sendJsonStatus(
            method = "POST",
            uri = uri,
            token = token,
            payload = mapOf(
                "ref" to "refs/heads/$branchName",
                "sha" to fromSha,
            ),
        )
        if (status !in 200..299) {
            throw GitHubForkPrException("GitHub POST ${uri.path} returned HTTP $status while creating branch '$branchName'")
        }
    }

    override fun openPullRequest(
        repo: RepoRef,
        title: String,
        headBranch: String,
        baseBranch: String,
        body: String,
        draft: Boolean,
    ): CreatedForkPr {
        require(headBranch.isNotBlank() && headBranch != "main" && headBranch != "master" && !headBranch.contains("..")) {
            "Invalid headBranch '$headBranch'"
        }
        require(ALLOWED_FIX_BRANCH_REGEX.matches(headBranch)) {
            "headBranch '$headBranch' must start with 'fix/issue-' or 'auto/fix-'"
        }
        require(baseBranch.isNotBlank() && !baseBranch.contains("..")) { "Invalid baseBranch '$baseBranch'" }
        writeGuard.authorize(WriteOp.OPEN_FORK_PR, repo)
        val safeTitle = Redactor.excerpt(title, 200)
        require(safeTitle.isNotBlank()) { "PR title must not be blank" }
        val safeBody = Redactor.redact(body).take(MAX_BODY_CHARS)
        val uri = URI.create("$normalizedBaseUrl/repos/${repo.owner}/${repo.name}/pulls")
        val token = resolveWriteToken(repo)
        val responseBody = sendJsonChecked(
            method = "POST",
            uri = uri,
            token = token,
            payload = mapOf(
                "title" to safeTitle,
                "head" to headBranch,
                "base" to baseBranch,
                "body" to safeBody,
                "draft" to draft,
            ),
        )
        val root = try {
            mapper.readTree(responseBody)
        } catch (e: Exception) {
            throw GitHubForkPrException("Invalid JSON returned from POST ${uri.path}", e)
        }
        val number = root.path("number").asInt(0)
        val url = root.path("html_url").asString("")
        if (number <= 0 || url.isBlank()) {
            throw GitHubForkPrException("GitHub POST ${uri.path} response missing number or html_url")
        }
        return CreatedForkPr(
            number = number,
            url = url,
            headBranch = headBranch,
            baseBranch = baseBranch,
            draft = root.path("draft").asBoolean(draft),
        )
    }

    private fun parsePrDetail(node: JsonNode): ForkPrDetail? {
        val number = node.path("number").asInt(0)
        if (number <= 0) return null
        val head = node.path("head")
        val base = node.path("base")
        val mergeableNode = node.path("mergeable")
        val mergeableStateNode = node.path("mergeable_state")
        val updatedRaw = node.path("updated_at").asString("")
        val updatedAt = try {
            if (updatedRaw.isNotBlank()) Instant.parse(updatedRaw) else Instant.EPOCH
        } catch (_: Exception) {
            Instant.EPOCH
        }
        return ForkPrDetail(
            number = number,
            nodeId = node.path("node_id").asString(""),
            title = node.path("title").asString(""),
            body = node.path("body").asString(""),
            draft = node.path("draft").asBoolean(false),
            state = node.path("state").asString(""),
            headRef = head.path("ref").asString(""),
            headSha = head.path("sha").asString(""),
            headRepoFullName = head.path("repo").path("full_name").asString(""),
            baseRef = base.path("ref").asString(""),
            authorLogin = node.path("user").path("login").asString(""),
            mergeable = if (mergeableNode.isMissingNode || mergeableNode.isNull) null else mergeableNode.asBoolean(),
            mergeableState = if (mergeableStateNode.isMissingNode || mergeableStateNode.isNull) null else mergeableStateNode.asString(""),
            url = node.path("html_url").asString(""),
            updatedAt = updatedAt,
        )
    }

    private fun getJson(uri: URI): JsonNode = gate.call(OutboundKind.GITHUB) {
        val token = resolveReadToken()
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
            throw GitHubForkPrException(
                "GitHub GET ${uri.path} failed: ${Redactor.redact(e.message ?: e.javaClass.simpleName)}",
                e,
            )
        }
        if (response.statusCode() !in 200..299) {
            throw GitHubForkPrException(
                "GitHub GET ${uri.path} returned HTTP ${response.statusCode()}: ${Redactor.excerpt(response.body(), 160)}",
                statusCode = response.statusCode(),
            )
        }
        mapper.readTree(response.body())
    }

    private fun sendJsonStatus(method: String, uri: URI, token: String, payload: Map<String, Any>): Int =
        gate.call(OutboundKind.GITHUB) {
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
                throw GitHubForkPrException(
                    "GitHub $method ${uri.path} failed: ${Redactor.redact(e.message ?: e.javaClass.simpleName)}",
                    e,
                )
            }
            response.statusCode()
        }

    private fun sendJsonChecked(method: String, uri: URI, token: String, payload: Map<String, Any>): String =
        gate.call(OutboundKind.GITHUB) {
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
                throw GitHubForkPrException(
                    "GitHub $method ${uri.path} failed: ${Redactor.redact(e.message ?: e.javaClass.simpleName)}",
                    e,
                )
            }
            if (response.statusCode() !in 200..299) {
                throw GitHubForkPrException(
                    "GitHub $method ${uri.path} returned HTTP ${response.statusCode()}: ${Redactor.excerpt(response.body(), 160)}",
                )
            }
            response.body()
        }

    private fun resolveReadToken(): String? =
        readTokenProvider?.invoke()?.takeIf { it.isNotBlank() }
            ?: env(GitHubRestReadPort.READ_TOKEN_ENV)?.takeIf { it.isNotBlank() }
            ?: env("GITHUB_TOKEN")?.takeIf { it.isNotBlank() }

    private fun resolveWriteToken(target: RepoRef): String =
        forkWriteTokenProvider?.invoke(target)?.takeIf { it.isNotBlank() }
            ?: env(FORK_PR_TOKEN_ENV)?.takeIf { it.isNotBlank() }
            ?: throw GitHubForkPrException(
                "Neither GitHub App fork-PR credentials nor $FORK_PR_TOKEN_ENV are set; refusing to mutate ${target.fullName}",
            )

    companion object {
        const val FORK_PR_TOKEN_ENV = "OSM_GITHUB_FORK_PR_TOKEN"
        private const val MAX_BODY_CHARS = 60_000
        const val MAX_FIX_FILES = 50
        private val AUDIT_MARKER_REGEX = Regex("<!--\\s*osm-pr-audit:[a-f0-9]{7,40}(?::[A-Z_]+)?\\s*-->")
        private val ALLOWED_FIX_BRANCH_REGEX = Regex("^(fix/issue-|auto/fix-)[A-Za-z0-9._/-]{1,80}$")
        private val SHA_REGEX = Regex("^[a-fA-F0-9]{40}$")
    }
}
