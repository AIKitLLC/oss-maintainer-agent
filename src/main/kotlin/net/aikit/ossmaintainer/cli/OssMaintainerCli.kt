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
package net.aikit.ossmaintainer.cli

import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.ForkHealthSnapshot
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.domain.RunTelemetry
import net.aikit.ossmaintainer.domain.SyncCheckRequest
import net.aikit.ossmaintainer.domain.UpstreamTriageRequest
import net.aikit.ossmaintainer.github.GitHubAppTokenProvider
import net.aikit.ossmaintainer.github.GitHubRestForkPrPort
import net.aikit.ossmaintainer.github.GitHubRestReadPort
import net.aikit.ossmaintainer.github.GitHubStateBranchStore
import net.aikit.ossmaintainer.github.GitHubStatusIssuePublisher
import net.aikit.ossmaintainer.github.GuardedGitHubReadPort
import net.aikit.ossmaintainer.github.RemoteStateFile
import net.aikit.ossmaintainer.guard.DailyBudgetGuard
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.Redactor
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.harness.HarnessLesson
import net.aikit.ossmaintainer.harness.InstructionRegistry
import net.aikit.ossmaintainer.llm.FreeLlmProviders
import net.aikit.ossmaintainer.rag.ParadeDbHybridSearchStore
import net.aikit.ossmaintainer.rulite.RuliteDoc
import net.aikit.ossmaintainer.rulite.RuliteKnowledgeEngine
import net.aikit.ossmaintainer.triage.ArcadeBenchmarkTracker
import net.aikit.ossmaintainer.triage.FixPlanCache
import net.aikit.ossmaintainer.triage.FixPlanner
import net.aikit.ossmaintainer.triage.ForkPrReviewBatchReport
import net.aikit.ossmaintainer.triage.ForkPrReviewMergeAgent
import net.aikit.ossmaintainer.triage.ForkPrReviewRequest
import net.aikit.ossmaintainer.triage.ForkWorkDeduplicator
import net.aikit.ossmaintainer.triage.KnowledgeIndexer
import net.aikit.ossmaintainer.triage.RollingOpsAggregator
import net.aikit.ossmaintainer.triage.SemanticTriageClassifier
import net.aikit.ossmaintainer.triage.StoredArcadeBenchmarkState
import net.aikit.ossmaintainer.triage.TriageClassificationCache
import net.aikit.ossmaintainer.triage.UpstreamTriageAgent
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

enum class OutputFormat { MARKDOWN, JSON }

enum class LlmMode { AUTO, OFF }

data class CliOptions(
    val upstream: RepoRef = RepoRef.UPSTREAM,
    val fork: RepoRef = RepoRef.FORK,
    val limit: Int = 25,
    val forkPrLimit: Int = 25,
    val format: OutputFormat = OutputFormat.MARKDOWN,
    val outputPath: Path? = null,
    val jsonOutputPath: Path? = null,
    val skipSync: Boolean = false,
    val llmMode: LlmMode = LlmMode.AUTO,
    val cachePath: Path? = null,
    val maxLlmCallsPerDay: Int = DailyBudgetGuard.DEFAULT_MAX_LLM_CALLS_PER_DAY,
    val maxRequestsPerMinute: Int = 20,
    val rateLimitMaxWaitSeconds: Long = 0,
    val publishStatus: Boolean = false,
    val statusIssueNumber: Int? = null,
    val postStatusComment: Boolean = false,
    val persistState: Boolean = false,
    val stateBranch: String? = null,
    val projectedRunsPerMonth: Int = RollingOpsAggregator.DEFAULT_PROJECTED_RUNS_PER_MONTH,
    val autoReviewForkPrs: Boolean = false,
    val autoMergeForkPrs: Boolean = false,
    val autoMergeBranchPrefix: String = ForkPrReviewRequest.DEFAULT_BRANCH_PREFIX,
    val autoMergeBranchPrefixes: Set<String> = setOf(autoMergeBranchPrefix),
    val prReviewRepos: List<RepoRef> = listOf(fork),
    val prReviewOnly: Boolean = false,
    val precomputedPrReviewsPath: Path? = null,
    val ruliteMode: String = "auto",
    val ruliteMcpBin: Path? = null,
    val targetRepoDir: Path? = null,
    val enableForkPr: Boolean = false,
    val executeFixPath: Path? = null,
) {
    val effectiveStateBranch: String?
        get() = if (persistState) (stateBranch ?: GitHubStateBranchStore.DEFAULT_STATE_BRANCH) else stateBranch

    init {
        require(limit in 1..GitHubRestReadPort.MAX_PAGE_SIZE) {
            "limit must be 1..${GitHubRestReadPort.MAX_PAGE_SIZE}"
        }
        require(forkPrLimit in 1..GitHubRestReadPort.MAX_PAGE_SIZE) {
            "forkPrLimit must be 1..${GitHubRestReadPort.MAX_PAGE_SIZE}"
        }
        require(maxLlmCallsPerDay in 1..DailyBudgetGuard.HARD_MAX_LLM_CALLS_PER_DAY) {
            "maxLlmCallsPerDay must be 1..${DailyBudgetGuard.HARD_MAX_LLM_CALLS_PER_DAY}"
        }
        require(maxRequestsPerMinute in 1..OssMaintainerSettings.HARD_MAX_REQUESTS_PER_MINUTE) {
            "maxRequestsPerMinute must be 1..${OssMaintainerSettings.HARD_MAX_REQUESTS_PER_MINUTE}"
        }
        require(rateLimitMaxWaitSeconds in 0..OssMaintainerSettings.HARD_MAX_RATE_WAIT.seconds) {
            "rateLimitMaxWaitSeconds must be 0..${OssMaintainerSettings.HARD_MAX_RATE_WAIT.seconds}"
        }
        if (statusIssueNumber != null) {
            require(statusIssueNumber > 0) { "statusIssueNumber must be positive" }
        }
        if (publishStatus || postStatusComment) {
            require(statusIssueNumber != null) {
                "statusIssueNumber (OSM_STATUS_ISSUE_NUMBER / --status-issue=N) is required when publishing status"
            }
        }
        if (stateBranch != null) {
            require(stateBranch == GitHubStateBranchStore.DEFAULT_STATE_BRANCH) {
                "stateBranch must equal '${GitHubStateBranchStore.DEFAULT_STATE_BRANCH}' (got '$stateBranch')"
            }
        }
        require(projectedRunsPerMonth in 1..4_500) {
            "projectedRunsPerMonth must be 1..4500"
        }
        require(autoMergeBranchPrefix.isNotBlank()) {
            "autoMergeBranchPrefix must not be blank"
        }
        require(autoMergeBranchPrefixes.isNotEmpty() && autoMergeBranchPrefixes.all { it.isNotBlank() }) {
            "autoMergeBranchPrefixes must be non-empty"
        }
        require(prReviewRepos.isNotEmpty()) {
            "prReviewRepos must not be empty"
        }
        require(ruliteMode in setOf("auto", "off")) {
            "ruliteMode must be auto or off (got '$ruliteMode')"
        }
    }

    companion object {
        fun parse(args: Array<String>): CliOptions = resolve(args, env = { null })

        /**
         * Resolves CLI options from environment defaults, overridden by explicit CLI flags.
         * Dry-run is the default; only opt-in status-dashboard publishing to [RepoRef.AGENT_REPO]
         * can be enabled via `OSM_PUBLISH_STATUS=true` / `--publish-status` + `OSM_STATUS_ISSUE_NUMBER`.
         */
        fun resolve(
            args: Array<String>,
            env: (String) -> String? = System::getenv,
        ): CliOptions {
            var upstream = nonBlank(env, "OSM_UPSTREAM_REPO")?.let { RepoRef.parse(it) } ?: RepoRef.UPSTREAM
            var fork = nonBlank(env, "OSM_FORK_REPO")?.let { RepoRef.parse(it) } ?: RepoRef.FORK
            var limit = nonBlank(env, "OSM_TRIAGE_LIMIT")?.toInt() ?: 25
            var forkPrLimit = nonBlank(env, "OSM_FORK_PR_LIMIT")?.toInt() ?: 25
            var format = nonBlank(env, "OSM_OUTPUT_FORMAT")?.let { parseFormat(it) } ?: OutputFormat.MARKDOWN
            var outputPath = nonBlank(env, "OSM_OUTPUT_PATH")?.let { Path.of(it) }
            var jsonOutputPath = nonBlank(env, "OSM_JSON_OUTPUT_PATH")?.let { Path.of(it) }
            var skipSync = isTruthy(nonBlank(env, "OSM_SKIP_SYNC"))
            var llmMode = nonBlank(env, "OSM_LLM_MODE")?.let { parseLlmMode(it) } ?: LlmMode.AUTO
            var cachePath = nonBlank(env, "OSM_CACHE_PATH")?.let { Path.of(it) }
            var maxLlmCallsPerDay = nonBlank(env, "OSM_MAX_LLM_CALLS_PER_DAY")?.toInt()
                ?: DailyBudgetGuard.DEFAULT_MAX_LLM_CALLS_PER_DAY
            var maxRequestsPerMinute = nonBlank(env, "OSM_MAX_REQUESTS_PER_MINUTE")?.toInt() ?: 20
            var rateLimitMaxWaitSeconds = nonBlank(env, "OSM_RATE_LIMIT_MAX_WAIT_SECONDS")?.toLong() ?: 0L
            var publishStatus = isTruthy(nonBlank(env, "OSM_PUBLISH_STATUS"))
            var statusIssueNumber = nonBlank(env, "OSM_STATUS_ISSUE_NUMBER")?.toInt()
            var postStatusComment = isTruthy(nonBlank(env, "OSM_POST_STATUS_COMMENT"))
            var persistState = isTruthy(nonBlank(env, "OSM_PERSIST_STATE"))
            var stateBranch = nonBlank(env, "OSM_STATE_BRANCH")
            var projectedRunsPerMonth = nonBlank(env, "OSM_PROJECTED_RUNS_PER_MONTH")?.toInt()
                ?: RollingOpsAggregator.DEFAULT_PROJECTED_RUNS_PER_MONTH
            var autoMergeForkPrs = isTruthy(nonBlank(env, "OSM_AUTO_MERGE_FORK_PRS"))
            var autoReviewForkPrs = autoMergeForkPrs || isTruthy(nonBlank(env, "OSM_AUTO_REVIEW_FORK_PRS"))
            var autoMergeBranchPrefix = nonBlank(env, "OSM_AUTO_MERGE_BRANCH_PREFIX")
                ?: ForkPrReviewRequest.DEFAULT_BRANCH_PREFIX
            var autoMergeBranchPrefixes = nonBlank(env, "OSM_AUTO_MERGE_BRANCH_PREFIXES")
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                ?.takeIf { it.isNotEmpty() }
            var prReviewRepos = nonBlank(env, "OSM_PR_REVIEW_REPOS")
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.map { RepoRef.parse(it) }
                ?.takeIf { it.isNotEmpty() }
            var prReviewOnly = isTruthy(nonBlank(env, "OSM_PR_REVIEW_ONLY"))
            var precomputedPrReviewsPath = nonBlank(env, "OSM_PRECOMPUTED_PR_REVIEWS")?.let { Path.of(it) }
            var ruliteMode = nonBlank(env, RuliteKnowledgeEngine.MODE_ENV)?.trim()?.lowercase() ?: "auto"
            var ruliteMcpBin = nonBlank(env, RuliteKnowledgeEngine.BIN_ENV)?.let { Path.of(it) }
            var targetRepoDir = nonBlank(env, RuliteKnowledgeEngine.TARGET_REPO_DIR_ENV)?.let { Path.of(it) }
            var executeFixPath: Path? = null
            var enableForkPr = isTruthy(nonBlank(env, net.aikit.ossmaintainer.triage.FixBranchExecutor.ENABLE_FORK_PR_ENV))

            for (arg in args) {
                when {
                    arg.startsWith("--upstream=") -> upstream = RepoRef.parse(arg.removePrefix("--upstream="))
                    arg.startsWith("--fork=") -> fork = RepoRef.parse(arg.removePrefix("--fork="))
                    arg.startsWith("--limit=") -> limit = arg.removePrefix("--limit=").toInt()
                    arg.startsWith("--fork-pr-limit=") -> forkPrLimit = arg.removePrefix("--fork-pr-limit=").toInt()
                    arg.startsWith("--format=") -> format = parseFormat(arg.removePrefix("--format="))
                    arg.startsWith("--output=") -> outputPath = Path.of(arg.removePrefix("--output="))
                    arg.startsWith("--json-output=") -> jsonOutputPath = Path.of(arg.removePrefix("--json-output="))
                    arg.startsWith("--llm=") -> llmMode = parseLlmMode(arg.removePrefix("--llm="))
                    arg.startsWith("--cache=") -> cachePath = Path.of(arg.removePrefix("--cache="))
                    arg.startsWith("--max-llm-calls=") -> maxLlmCallsPerDay = arg.removePrefix("--max-llm-calls=").toInt()
                    arg.startsWith("--max-rpm=") -> maxRequestsPerMinute = arg.removePrefix("--max-rpm=").toInt()
                    arg.startsWith("--rate-wait-seconds=") -> rateLimitMaxWaitSeconds = arg.removePrefix("--rate-wait-seconds=").toLong()
                    arg.startsWith("--status-issue=") -> statusIssueNumber = arg.removePrefix("--status-issue=").toInt()
                    arg.startsWith("--state-branch=") -> stateBranch = arg.removePrefix("--state-branch=")
                    arg.startsWith("--projected-runs-per-month=") ->
                        projectedRunsPerMonth = arg.removePrefix("--projected-runs-per-month=").toInt()
                    arg == "--publish-status" -> publishStatus = true
                    arg == "--post-status-comment" -> postStatusComment = true
                    arg == "--persist-state" -> persistState = true
                    arg == "--skip-sync" -> skipSync = true
                    arg == "--auto-review-fork-prs" -> autoReviewForkPrs = true
                    arg == "--auto-merge-fork-prs" -> {
                        autoMergeForkPrs = true
                        autoReviewForkPrs = true
                    }
                    arg.startsWith("--auto-merge-branch-prefix=") ->
                        autoMergeBranchPrefix = arg.removePrefix("--auto-merge-branch-prefix=")
                    arg.startsWith("--auto-merge-branch-prefixes=") ->
                        autoMergeBranchPrefixes = arg.removePrefix("--auto-merge-branch-prefixes=")
                            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                    arg.startsWith("--pr-review-repos=") ->
                        prReviewRepos = arg.removePrefix("--pr-review-repos=")
                            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { RepoRef.parse(it) }
                    arg == "--pr-review-only" -> {
                        prReviewOnly = true
                        autoReviewForkPrs = true
                    }
                    arg.startsWith("--precomputed-pr-reviews=") ->
                        precomputedPrReviewsPath = Path.of(arg.removePrefix("--precomputed-pr-reviews="))
                    arg.startsWith("--rulite=") ->
                        ruliteMode = arg.removePrefix("--rulite=").trim().lowercase()
                    arg.startsWith("--rulite-mcp-bin=") ->
                        ruliteMcpBin = Path.of(arg.removePrefix("--rulite-mcp-bin="))
                    arg.startsWith("--target-repo-dir=") ->
                        targetRepoDir = Path.of(arg.removePrefix("--target-repo-dir="))
                    arg == "--enable-fork-pr" -> enableForkPr = true
                    arg.startsWith("--execute-fix=") -> executeFixPath = Path.of(arg.removePrefix("--execute-fix="))
                    else -> throw IllegalArgumentException("Unknown argument: $arg")
                }
            }
            return CliOptions(
                upstream = upstream,
                fork = fork,
                limit = limit,
                forkPrLimit = forkPrLimit,
                format = format,
                outputPath = outputPath,
                jsonOutputPath = jsonOutputPath,
                skipSync = skipSync,
                llmMode = llmMode,
                cachePath = cachePath,
                maxLlmCallsPerDay = maxLlmCallsPerDay,
                maxRequestsPerMinute = maxRequestsPerMinute,
                rateLimitMaxWaitSeconds = rateLimitMaxWaitSeconds,
                publishStatus = publishStatus,
                statusIssueNumber = statusIssueNumber,
                postStatusComment = postStatusComment,
                persistState = persistState,
                stateBranch = stateBranch,
                projectedRunsPerMonth = projectedRunsPerMonth,
                autoReviewForkPrs = autoReviewForkPrs,
                autoMergeForkPrs = autoMergeForkPrs,
                autoMergeBranchPrefix = autoMergeBranchPrefix,
                autoMergeBranchPrefixes = autoMergeBranchPrefixes ?: setOf(autoMergeBranchPrefix),
                prReviewRepos = prReviewRepos ?: listOf(fork),
                prReviewOnly = prReviewOnly,
                precomputedPrReviewsPath = precomputedPrReviewsPath,
                ruliteMode = ruliteMode,
                ruliteMcpBin = ruliteMcpBin,
                targetRepoDir = targetRepoDir,
                enableForkPr = enableForkPr,
                executeFixPath = executeFixPath,
            )
        }

        private fun isTruthy(raw: String?): Boolean = raw?.lowercase() in setOf("1", "true", "yes")

        private fun parseFormat(raw: String): OutputFormat = when (raw.trim().lowercase()) {
            "markdown", "md" -> OutputFormat.MARKDOWN
            "json" -> OutputFormat.JSON
            else -> throw IllegalArgumentException("Unsupported format: $raw (use markdown or json)")
        }

        private fun parseLlmMode(raw: String): LlmMode = when (raw.trim().lowercase()) {
            "auto" -> LlmMode.AUTO
            "off" -> LlmMode.OFF
            else -> throw IllegalArgumentException("Unsupported llm mode: $raw (use auto or off)")
        }

        private fun nonBlank(env: (String) -> String?, key: String): String? =
            env(key)?.takeIf { it.isNotBlank() }
    }
}

/**
 * CLI for CP2 (`ForkSyncAssessed` + Fork Health visibility + `UpstreamTriaged`).
 * Dry-run is default; optional status-dashboard publishing is strictly locked to [RepoRef.AGENT_REPO].
 */
object OssMaintainerCli {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.any { it == "--dispatch-optimizer" }) {
            net.aikit.ossmaintainer.harness.ArcadeOptimizerMain.dispatchViaGitHubApp()
            return
        }
        if (args.any { it == "--dispatch-performance-optimizer" }) {
            net.aikit.ossmaintainer.harness.ArcadeOptimizerMain.dispatchViaGitHubApp(
                eventType = "performance-optimize",
            )
            return
        }
        if (args.any { it == "--dispatch-java-modernizer" }) {
            net.aikit.ossmaintainer.harness.ArcadeOptimizerMain.dispatchViaGitHubApp(
                eventType = "java-modern-optimize",
            )
            return
        }
        if (args.any { it == "--dispatch-speed-loop" }) {
            net.aikit.ossmaintainer.harness.ArcadeOptimizerMain.dispatchViaGitHubApp(
                eventType = net.aikit.ossmaintainer.harness.ArcadeOptimizerMain.ARCADE_SPEED_LOOP_EVENT,
            )
            return
        }
        if (args.any { it == "--generate-weekly-digest" }) {
            WeeklyDigestCli.run(args)
            return
        }
        val options = CliOptions.resolve(args)
        if (options.executeFixPath != null) {
            FixBranchCli.run(options.executeFixPath, options.enableForkPr, options.maxRequestsPerMinute, Clock.systemUTC())
            return
        }
        val publishEnabled = options.publishStatus || options.postStatusComment
        val writeEnabled = publishEnabled || options.persistState || options.autoReviewForkPrs || options.autoMergeForkPrs
        val settings = OssMaintainerSettings(
            dryRun = !writeEnabled,
            maxRequestsPerMinute = options.maxRequestsPerMinute,
            rateLimitMaxWait = Duration.ofSeconds(options.rateLimitMaxWaitSeconds),
        )
        val clock = Clock.systemUTC()
        val startedAt = clock.instant()
        val killSwitch = KillSwitch(settings)
        val allowedPrRepos = options.prReviewRepos.filterNot { it == RepoRef.UPSTREAM }.toSet().ifEmpty { setOf(RepoRef.FORK) }
        val writeGuard = WriteGuard(settings, killSwitch, allowedPrRepos = allowedPrRepos)
        val gate = OutboundGate.from(settings, killSwitch, clock)
        val dailyBudget = DailyBudgetGuard(options.maxLlmCallsPerDay, clock)
        val freeLlm = if (options.llmMode == LlmMode.AUTO) {
            FreeLlmProviders.fromEnv(gate = gate, dailyBudget = dailyBudget)
        } else {
            null
        }
        val classificationCache = TriageClassificationCache(options.cachePath)
        val fixPlanCache = FixPlanCache()
        val classifier = freeLlm?.let { llm ->
            SemanticTriageClassifier(llm = llm, cache = classificationCache)
        }
        val appTokenProvider = GitHubAppTokenProvider.fromEnv(gate = gate, clock = clock)
        val authMode = when {
            appTokenProvider != null -> "github-app"
            !System.getenv(GitHubRestReadPort.READ_TOKEN_ENV).isNullOrBlank() ||
                !System.getenv(GitHubStatusIssuePublisher.STATUS_TOKEN_ENV).isNullOrBlank() -> "token"
            else -> "unauthenticated"
        }
        val installationScope = try {
            appTokenProvider?.inspectInstallationScope()
        } catch (e: KillSwitchEngaged) {
            throw e
        } catch (_: Exception) {
            null
        }
        val stateBranch = options.effectiveStateBranch
        val stateStore = stateBranch?.let { branch ->
            GitHubStateBranchStore(
                writeGuard = writeGuard,
                gate = gate,
                branch = branch,
                readTokenProvider = appTokenProvider?.let { provider -> { provider.tokenForRead() } },
                writeTokenProvider = appTokenProvider?.let { provider -> { target -> provider.tokenForStateBranch(target) } },
            )
        }
        var remoteCacheSha: String? = null
        var remoteFixPlanCacheSha: String? = null
        var remoteRunsHistory: RemoteStateFile? = null
        var remoteRunsLoaded = false
        var remoteArcadeSha: String? = null
        var arcadeState: StoredArcadeBenchmarkState? = null
        var upstreamArcade: net.aikit.ossmaintainer.domain.ArcadeHealthSnapshot? = null
        var remoteLessons: List<HarnessLesson> = emptyList()
        if (stateStore != null) {
            try {
                val remoteCache = stateStore.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.CACHE_FILE_PATH)
                if (remoteCache != null) {
                    remoteCacheSha = remoteCache.sha
                    val loaded = classificationCache.loadFromJson(remoteCache.content)
                    println("Loaded $loaded cached classifications from ${RepoRef.AGENT_REPO.fullName}@$stateBranch")
                }
            } catch (e: KillSwitchEngaged) {
                throw e
            } catch (e: Exception) {
                System.err.println(
                    "Warning: could not load remote cache from $stateBranch: " +
                        Redactor.excerpt(e.message ?: e.javaClass.simpleName, 160),
                )
            }
            try {
                val remoteFixPlans = stateStore.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.FIXPLAN_CACHE_FILE_PATH)
                if (remoteFixPlans != null) {
                    remoteFixPlanCacheSha = remoteFixPlans.sha
                    val loadedPlans = fixPlanCache.loadFromJson(remoteFixPlans.content)
                    println("Loaded $loadedPlans cached fix plans from ${RepoRef.AGENT_REPO.fullName}@$stateBranch")
                }
            } catch (e: KillSwitchEngaged) {
                throw e
            } catch (e: Exception) {
                System.err.println(
                    "Warning: could not load remote fixplan cache from $stateBranch: " +
                        Redactor.excerpt(e.message ?: e.javaClass.simpleName, 160),
                )
            }
            try {
                remoteRunsHistory = stateStore.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.RUNS_HISTORY_PATH)
                remoteRunsLoaded = true
            } catch (e: KillSwitchEngaged) {
                throw e
            } catch (e: Exception) {
                System.err.println(
                    "Warning: could not load remote run history from $stateBranch: " +
                        Redactor.excerpt(e.message ?: e.javaClass.simpleName, 160),
                )
            }
            try {
                val remoteArcade = stateStore.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.ARCADE_LATEST_PATH)
                if (remoteArcade != null) {
                    remoteArcadeSha = remoteArcade.sha
                    arcadeState = ArcadeBenchmarkTracker.parseStoredState(remoteArcade.content)
                }
            } catch (e: KillSwitchEngaged) {
                throw e
            } catch (e: Exception) {
                System.err.println(
                    "Warning: could not load remote ARCADE benchmark state from $stateBranch: " +
                        Redactor.excerpt(e.message ?: e.javaClass.simpleName, 160),
                )
            }
            try {
                val remoteUpstreamArcade = stateStore.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.ARCADE_UPSTREAM_BASELINE_PATH)
                if (remoteUpstreamArcade != null) {
                    upstreamArcade = ArcadeBenchmarkTracker.parseSnapshot(remoteUpstreamArcade.content)
                }
            } catch (e: KillSwitchEngaged) {
                throw e
            } catch (e: Exception) {
                System.err.println(
                    "Warning: could not load upstream ARCADE baseline from $stateBranch: " +
                        Redactor.excerpt(e.message ?: e.javaClass.simpleName, 160),
                )
            }
            try {
                val rawLessons = stateStore.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.HARNESS_LESSONS_PATH)?.content
                remoteLessons = InstructionRegistry.parseLessons(rawLessons)
            } catch (e: KillSwitchEngaged) {
                throw e
            } catch (_: Exception) {
                // Optional lessons file
            }
        }
        val guardedGitHub = GuardedGitHubReadPort(
            GitHubRestReadPort(
                clock = clock,
                tokenProvider = appTokenProvider?.let { provider -> { provider.tokenForRead() } },
            ),
            gate,
        )
        val agent = UpstreamTriageAgent(
            github = guardedGitHub,
            settings = settings,
            killSwitch = killSwitch,
            clock = clock,
            gate = gate,
            semanticClassifier = classifier,
        )

        // Launch independent Embabel ForkPrReviewMergeAgent in parallel with UpstreamTriageAgent across all configured repos
        val precomputedReviews = options.precomputedPrReviewsPath?.let { path ->
            runCatching { ForkPrReviewMergeAgent.loadPrecomputedReviews(path) }
                .onSuccess { if (it.isNotEmpty()) println("Loaded ${it.size} precomputed PR review verdict(s) from $path") }
                .getOrDefault(emptyMap())
        }.orEmpty()
        val runPrReviewer: (RuliteKnowledgeEngine?, String?) -> ForkPrReviewBatchReport = { reviewRulite, reviewGraphHandle ->
            val forkPrPort = GitHubRestForkPrPort(
                writeGuard = writeGuard,
                gate = gate,
                readTokenProvider = appTokenProvider?.let { provider -> { provider.tokenForRead() } },
                forkWriteTokenProvider = appTokenProvider?.let { provider -> { target -> provider.tokenForForkPr(target) } },
            )
            val prReviewerAgent = ForkPrReviewMergeAgent(
                github = forkPrPort,
                killSwitch = killSwitch,
                freeLlm = freeLlm,
                clock = clock,
                precomputedReviews = precomputedReviews,
                rulite = reviewRulite,
                codeGraphHandle = reviewGraphHandle,
            )
            val reports = options.prReviewRepos.map { targetRepo ->
                val requiredJobs = if (targetRepo == RepoRef.FORK) {
                    ForkPrReviewRequest.DEFAULT_REQUIRED_CI_JOBS
                } else {
                    emptyList() // Generic ALL_REPORTED_CI_GREEN mode for other org repos
                }
                prReviewerAgent.reviewAll(
                    ForkPrReviewRequest(
                        fork = targetRepo,
                        allowedRepos = allowedPrRepos,
                        branchPrefix = options.autoMergeBranchPrefix,
                        branchPrefixes = options.autoMergeBranchPrefixes,
                        requiredCiJobs = requiredJobs,
                        markReady = true,
                        autoMerge = options.autoMergeForkPrs,
                    ),
                )
            }
            ForkPrReviewBatchReport(
                fork = options.fork,
                checkedAt = clock.instant(),
                autoMergeEnabled = options.autoMergeForkPrs,
                branchPrefix = options.autoMergeBranchPrefixes.joinToString(","),
                scannedOpenPrs = reports.sumOf { it.scannedOpenPrs },
                outcomes = reports.flatMap { it.outcomes },
            )
        }
        if (options.prReviewOnly) {
            val (reviewRulite, _) = RuliteKnowledgeEngine.openIfAvailable(
                explicitPath = options.ruliteMcpBin,
                killSwitch = killSwitch,
                enabled = options.ruliteMode != "off",
            )
            val rep = try {
                val handle = options.targetRepoDir?.takeIf { reviewRulite != null && Files.isDirectory(it) }?.let { repoDir ->
                    try {
                        reviewRulite!!.ingestJvmCodeGraph(repoDir).first
                    } catch (e: KillSwitchEngaged) {
                        throw e
                    } catch (err: Exception) {
                        System.err.println("Warning: speed-loop rulite-mcp JVM codegraph skipped: ${Redactor.excerpt(err.message ?: err.javaClass.simpleName, 140)}")
                        null
                    }
                }
                runPrReviewer(reviewRulite, handle)
            } finally {
                reviewRulite?.close()
            }
            for (outcome in rep.outcomes) {
                println(
                    "ForkPrReviewMergeAgent PR #${outcome.prNumber} (${outcome.headBranch}): " +
                        "${outcome.auditStatus} -> ${outcome.actionTaken} (${Redactor.excerpt(outcome.summary, 140)})",
                )
            }
            println("PR review-only pass complete: scanned=${rep.scannedOpenPrs}, processed=${rep.outcomes.size}")
            return
        }
        val parallelPrReviewFuture: CompletableFuture<ForkPrReviewBatchReport?>? = if (options.autoReviewForkPrs) {
            CompletableFuture.supplyAsync { runPrReviewer(null, null) }
        } else {
            null
        }

        val syncLag = if (options.skipSync) null else agent.assessSync(SyncCheckRequest(options.fork, options.upstream))
        val forkHealth = if (options.skipSync) {
            null
        } else {
            ForkHealthSnapshot(
                fork = options.fork,
                syncLag = syncLag,
                recentCiRuns = guardedGitHub.recentWorkflowRuns(options.fork, limit = 10),
                pullRequests = guardedGitHub.pullRequests(options.fork, limit = options.forkPrLimit),
                checkedAt = clock.instant(),
            )
        }
        var arcadeUpdated = false
        val latestArcadeRun = forkHealth?.recentCiRuns?.firstOrNull {
            it.conclusion.equals("success", ignoreCase = true) &&
                it.workflowName.contains("arcade", ignoreCase = true)
        }
        if (latestArcadeRun != null &&
            (arcadeState?.latest?.workflowRunId != latestArcadeRun.id || arcadeState?.latest?.level2TotalSmells == null)
        ) {
            try {
                val rawArcadeJson = guardedGitHub.downloadWorkflowArtifactJson(
                    repo = options.fork,
                    workflowRunId = latestArcadeRun.id,
                    artifactNames = ArcadeBenchmarkTracker.PREFERRED_ARTIFACT_NAMES,
                    jsonEntryNames = ArcadeBenchmarkTracker.PREFERRED_JSON_ENTRIES,
                )
                val rawSpecJson = guardedGitHub.downloadWorkflowArtifactJson(
                    repo = options.fork,
                    workflowRunId = latestArcadeRun.id,
                    artifactNames = ArcadeBenchmarkTracker.SPEC_ARTIFACT_NAMES,
                    jsonEntryNames = ArcadeBenchmarkTracker.SPEC_JSON_ENTRIES,
                )
                val parsed = rawArcadeJson?.let {
                    ArcadeBenchmarkTracker.parseArcadeAnalysisJson(
                        rawJson = it,
                        repo = options.fork,
                        workflowRunId = latestArcadeRun.id,
                        workflowRunUrl = latestArcadeRun.url,
                    )
                }?.let { snap ->
                    ArcadeBenchmarkTracker.enrichWithSpecReport(snap, rawSpecJson)
                }
                if (parsed != null) {
                    arcadeState = ArcadeBenchmarkTracker.updateState(arcadeState, parsed)
                    arcadeUpdated = true
                    println("Collected 2-level ARCADE snapshot for ${options.fork.fullName}@${parsed.commitSha.take(9)} (run #${parsed.workflowRunId}, L2 smells=${parsed.level2TotalSmells})")
                }
            } catch (e: KillSwitchEngaged) {
                throw e
            } catch (e: Exception) {
                System.err.println(
                    "Warning: could not download ARCADE artifact for run #${latestArcadeRun.id}: " +
                        Redactor.excerpt(e.message ?: e.javaClass.simpleName, 160),
                )
            }
        }
        val backlog = agent.readBacklog(UpstreamTriageRequest(options.upstream, options.limit))
        val ranking = agent.rank(backlog)
        val (ruliteEngine, initialRuliteTelemetry) = RuliteKnowledgeEngine.openIfAvailable(
            explicitPath = options.ruliteMcpBin,
            killSwitch = killSwitch,
            enabled = options.ruliteMode != "off",
        )
        val (coveredByForkPr, nextFixPlan, finalRuliteTelemetry) = try {
            var docHandle: String? = null
            var codeGraphHandle: String? = null
            if (ruliteEngine != null) {
                val docs = buildList {
                    ranking.items.asSequence()
                        .filterNot { it.injectionSuspected }
                        .map { it.item }
                        .forEach { item ->
                            add(
                                RuliteDoc(
                                    id = "issue:${item.number}",
                                    kind = "issue",
                                    title = item.title,
                                    body = item.body.take(4_000),
                                    meta = "url=${item.url}",
                                ),
                            )
                        }
                    forkHealth?.pullRequests.orEmpty()
                        .filter { it.state.equals("open", ignoreCase = true) || it.merged }
                        .forEach { pr ->
                            add(
                                RuliteDoc(
                                    id = "pr:${pr.number}",
                                    kind = "fork_pr",
                                    title = pr.title,
                                    body = "branch=${pr.headBranch} state=${pr.state}",
                                    meta = "url=${pr.url}",
                                ),
                            )
                        }
                    remoteLessons.forEach { lesson ->
                        add(
                            RuliteDoc(
                                id = "lesson:${lesson.id}",
                                kind = "lesson",
                                title = lesson.rule,
                                body = "category=${lesson.category}",
                            ),
                        )
                    }
                }
                if (docs.isNotEmpty()) {
                    docHandle = try {
                        ruliteEngine.ingestDocs(docs)
                    } catch (e: KillSwitchEngaged) {
                        throw e
                    } catch (err: Exception) {
                        System.err.println("Warning: rul-sqlite doc_ingest skipped: ${Redactor.excerpt(err.message ?: err.javaClass.simpleName, 140)}")
                        null
                    }
                }
                val repoDir = options.targetRepoDir
                if (repoDir != null && Files.isDirectory(repoDir)) {
                    codeGraphHandle = try {
                        ruliteEngine.ingestJvmCodeGraph(repoDir).first
                    } catch (e: KillSwitchEngaged) {
                        throw e
                    } catch (err: Exception) {
                        System.err.println("Warning: rul-sqlite JVM codegraph skipped: ${Redactor.excerpt(err.message ?: err.javaClass.simpleName, 140)}")
                        null
                    }
                }
                if (remoteRunsHistory?.content != null) {
                    try {
                        ruliteEngine.verifyRunsWithSql(remoteRunsHistory.content)
                    } catch (e: KillSwitchEngaged) {
                        throw e
                    } catch (err: Exception) {
                        System.err.println("Warning: rul-sqlite sql_query skipped: ${Redactor.excerpt(err.message ?: err.javaClass.simpleName, 140)}")
                    }
                }
            }

            val hybridSearch = try {
                ParadeDbHybridSearchStore.openIfConfigured(killSwitch)?.also { store ->
                    val items = KnowledgeIndexer.items(
                        ranked = ranking.items,
                        upstream = options.upstream,
                        forkPrs = forkHealth?.pullRequests.orEmpty(),
                        fork = options.fork,
                    )
                    items.forEach { store.upsert(it) }
                    println("Indexed ${items.size} knowledge items in ParadeDB (BM25-only retrieval)")
                }
            } catch (e: KillSwitchEngaged) {
                throw e
            } catch (err: Exception) {
                System.err.println("Warning: ParadeDB retrieval skipped: ${Redactor.excerpt(err.message ?: err.javaClass.simpleName, 140)}")
                null
            }

            val covered = ForkWorkDeduplicator.matchForkPrs(
                ranked = ranking.items,
                forkPrs = forkHealth?.pullRequests.orEmpty(),
                rulite = ruliteEngine,
                docHandle = docHandle,
                hybridSearch = hybridSearch,
                forkRepo = options.fork,
            )
            val fixPlanner = FixPlanner(
                llm = freeLlm,
                cache = fixPlanCache,
                rulite = ruliteEngine,
                docHandle = docHandle,
                codeGraphHandle = codeGraphHandle,
                hybridSearch = hybridSearch,
            )
            val plan = fixPlanner.selectNextCandidate(ranking, covered)?.let { candidate ->
                fixPlanner.planFix(candidate, targetRepo = options.fork, dryRun = true, sourceRepo = options.upstream)
            }
            val tel = ruliteEngine?.telemetrySnapshot() ?: initialRuliteTelemetry
            Triple(covered, plan, tel)
        } finally {
            runCatching { ruliteEngine?.close() }
        }
        val forkPrReviewReport: ForkPrReviewBatchReport? = parallelPrReviewFuture?.let { future ->
            try {
                future.join()?.also { rep ->
                    for (outcome in rep.outcomes) {
                        println(
                            "Parallel ForkPrReviewMergeAgent PR #${outcome.prNumber} (${outcome.headBranch}): " +
                                "${outcome.auditStatus} -> ${outcome.actionTaken} (${Redactor.excerpt(outcome.summary, 120)})",
                        )
                    }
                }
            } catch (e: CompletionException) {
                val cause = e.cause
                if (cause is KillSwitchEngaged) throw cause
                System.err.println(
                    "Warning: parallel ForkPrReviewMergeAgent failed: " +
                        Redactor.excerpt(cause?.message ?: e.message ?: e.javaClass.simpleName, 160),
                )
                null
            } catch (e: KillSwitchEngaged) {
                throw e
            } catch (e: Exception) {
                System.err.println(
                    "Warning: parallel ForkPrReviewMergeAgent failed: " +
                        Redactor.excerpt(e.message ?: e.javaClass.simpleName, 160),
                )
                null
            }
        }

        val completedAt = clock.instant()
        val baseTelemetry = RunTelemetry(
            completedAt = completedAt,
            durationMs = Duration.between(startedAt, completedAt).toMillis().coerceAtLeast(0L),
            cacheHits = classificationCache.hits(),
            cacheMisses = classificationCache.misses(),
            cacheEntries = classificationCache.size(),
            llmCallsUsed = dailyBudget.usedToday(),
            maxLlmCallsPerDay = dailyBudget.maxCallsPerDay,
            authMode = authMode,
            stateBranch = stateBranch,
            fixPlanCacheHit = fixPlanCache.hits() > 0,
            installationScope = installationScope,
            runtimeEmbabelVersion = detectRuntimeEmbabelVersion(),
            rulite = finalRuliteTelemetry,
        )
        val rolling30d = if (stateStore != null) {
            RollingOpsAggregator.summarize(
                runsJsonl = remoteRunsHistory?.content,
                currentRun = baseTelemetry,
                projectedRunsPerMonth = options.projectedRunsPerMonth,
            )
        } else {
            null
        }
        val telemetry = baseTelemetry.copy(rolling30d = rolling30d)

        val arcadeHealth = arcadeState?.latest
        val arcadeDelta = arcadeState?.toDelta()
        val recentRuns = if (stateStore != null) {
            RollingOpsAggregator.recentRuns(
                runsJsonl = remoteRunsHistory?.content,
                currentRun = telemetry,
                ranking = ranking,
                syncLag = syncLag,
                limit = 10,
            )
        } else {
            emptyList()
        }
        val baseMarkdown = TriageReportFormatter.toMarkdown(
            ranking, syncLag, forkHealth, coveredByForkPr, nextFixPlan, telemetry, arcadeHealth, arcadeDelta, upstreamArcade, recentRuns, forkPrReviewReport,
        )
        val harnessScorecardSection = if (stateStore != null) {
            runCatching {
                val hMetrics = InstructionRegistry.parseMetricsJsonl(
                    stateStore.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.HARNESS_METRICS_PATH)?.content,
                )
                val hLessons = InstructionRegistry.parseLessons(
                    stateStore.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.HARNESS_LESSONS_PATH)?.content,
                )
                if (hMetrics.isNotEmpty()) {
                    "\n\n" + InstructionRegistry.formatScorecardMarkdown(
                        InstructionRegistry.computeScorecard(hMetrics, hLessons.size),
                        hMetrics,
                    )
                } else {
                    ""
                }
            }.getOrDefault("")
        } else {
            ""
        }
        val markdown = baseMarkdown + harnessScorecardSection
        val jsonReport = TriageReportFormatter.toJson(
            ranking, syncLag, forkHealth, coveredByForkPr, nextFixPlan, telemetry, arcadeHealth, arcadeDelta, upstreamArcade, recentRuns, forkPrReviewReport,
        )
        val rendered = when (options.format) {
            OutputFormat.MARKDOWN -> markdown
            OutputFormat.JSON -> jsonReport
        }

        if (options.outputPath != null) {
            options.outputPath.parent?.let { Files.createDirectories(it) }
            Files.writeString(options.outputPath, rendered, StandardCharsets.UTF_8)
            println("Wrote triage draft to ${options.outputPath.toAbsolutePath()}")
        } else {
            println(rendered)
        }
        if (options.jsonOutputPath != null) {
            options.jsonOutputPath.parent?.let { Files.createDirectories(it) }
            Files.writeString(options.jsonOutputPath, jsonReport, StandardCharsets.UTF_8)
            println("Wrote structured JSON triage report to ${options.jsonOutputPath.toAbsolutePath()}")
        }

        if (publishEnabled) {
            val issueNumber = requireNotNull(options.statusIssueNumber)
            val publisher = GitHubStatusIssuePublisher(
                writeGuard = writeGuard,
                gate = gate,
                tokenProvider = appTokenProvider?.let { provider -> { target -> provider.tokenForStatusIssue(target) } },
            )
            if (options.publishStatus) {
                publisher.updateStatusIssue(RepoRef.AGENT_REPO, issueNumber, markdown)
                println("Updated status dashboard ${RepoRef.AGENT_REPO.fullName}#$issueNumber")
            }
            if (options.postStatusComment) {
                val digest = TriageReportFormatter.toCompactDigestComment(ranking, forkHealth, nextFixPlan, telemetry)
                publisher.postStatusComment(RepoRef.AGENT_REPO, issueNumber, digest)
                println("Posted run digest comment on ${RepoRef.AGENT_REPO.fullName}#$issueNumber")
            }
        }

        if (options.persistState && stateStore != null) {
            if (classificationCache.isDirty() || remoteCacheSha == null) {
                stateStore.writeFile(
                    target = RepoRef.AGENT_REPO,
                    path = GitHubStateBranchStore.CACHE_FILE_PATH,
                    content = classificationCache.exportToJson(),
                    commitMessage = "chore(state): update classification cache (${classificationCache.size()} entries)",
                    existingSha = remoteCacheSha,
                )
                classificationCache.markClean()
                println("Persisted classification cache (${classificationCache.size()} entries) to ${RepoRef.AGENT_REPO.fullName}@$stateBranch")
            } else {
                println("Classification cache unchanged (${telemetry.cacheHits}/${telemetry.cacheLookups} hits); skipped cache upload")
            }
            if (fixPlanCache.size() > 0 && (fixPlanCache.isDirty() || remoteFixPlanCacheSha == null)) {
                stateStore.writeFile(
                    target = RepoRef.AGENT_REPO,
                    path = GitHubStateBranchStore.FIXPLAN_CACHE_FILE_PATH,
                    content = fixPlanCache.exportToJson(),
                    commitMessage = "chore(state): update fixplan cache (${fixPlanCache.size()} entries)",
                    existingSha = remoteFixPlanCacheSha,
                )
                fixPlanCache.markClean()
                println("Persisted fixplan cache (${fixPlanCache.size()} entries) to ${RepoRef.AGENT_REPO.fullName}@$stateBranch")
            }
            val currentFingerprint = RollingOpsAggregator.snapshotFingerprint(ranking, syncLag, forkHealth, nextFixPlan)
            val previousFingerprint = RollingOpsAggregator.lastSnapshotFingerprint(remoteRunsHistory?.content)
            if (previousFingerprint == null || currentFingerprint != previousFingerprint) {
                val latestSha = stateStore.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.LATEST_HISTORY_PATH)?.sha
                stateStore.writeFile(
                    target = RepoRef.AGENT_REPO,
                    path = GitHubStateBranchStore.LATEST_HISTORY_PATH,
                    content = jsonReport,
                    commitMessage = "chore(state): record triage snapshot (${ranking.items.size} issues, ${telemetry.durationMs}ms)",
                    existingSha = latestSha,
                )
            } else {
                println("Triage snapshot unchanged; skipped redundant history/latest.json commit")
            }
            val historyLine = TriageReportFormatter.toHistoryJsonLine(ranking, syncLag, forkHealth, nextFixPlan, telemetry)
            stateStore.appendJsonLine(
                target = RepoRef.AGENT_REPO,
                path = GitHubStateBranchStore.RUNS_HISTORY_PATH,
                jsonLine = historyLine,
                commitMessage = "chore(state): append triage run history (${telemetry.completedAt})",
                existingFile = remoteRunsHistory,
                existingFileLoaded = remoteRunsLoaded,
            )
            if (arcadeUpdated && arcadeState != null) {
                val snapshot = arcadeState.latest
                stateStore.writeFile(
                    target = RepoRef.AGENT_REPO,
                    path = GitHubStateBranchStore.ARCADE_LATEST_PATH,
                    content = ArcadeBenchmarkTracker.serializeStoredState(arcadeState),
                    commitMessage = "chore(benchmarks): record ARCADE snapshot (${snapshot.commitSha.take(9)}, smells=${snapshot.totalSmells})",
                    existingSha = remoteArcadeSha,
                )
                stateStore.appendJsonLine(
                    target = RepoRef.AGENT_REPO,
                    path = GitHubStateBranchStore.ARCADE_HISTORY_PATH,
                    jsonLine = ArcadeBenchmarkTracker.toHistoryJsonLine(snapshot),
                    commitMessage = "chore(benchmarks): append ARCADE history (${snapshot.commitSha.take(9)})",
                )
                println("Persisted ARCADE benchmark snapshot to ${RepoRef.AGENT_REPO.fullName}@$stateBranch")
            }
            println("Persisted triage history to ${RepoRef.AGENT_REPO.fullName}@$stateBranch")
        }
    }

    private fun detectRuntimeEmbabelVersion(env: (String) -> String? = System::getenv): String {
        val pkgVersion = com.embabel.agent.api.annotation.Agent::class.java.`package`?.implementationVersion
        val jarVersion = com.embabel.agent.api.annotation.Agent::class.java.protectionDomain?.codeSource?.location?.path
            ?.substringAfterLast('/')
            ?.removePrefix("embabel-agent-api-")
            ?.removeSuffix(".jar")
            ?.takeIf { it.isNotBlank() && it != "classes" }
        val version = pkgVersion?.takeIf { it.isNotBlank() } ?: jarVersion ?: "unknown"
        val forkSha = env("OSM_EMBABEL_FORK_SHA")?.trim()?.takeIf { it.isNotEmpty() }?.take(9)
        return if (forkSha != null) {
            "embabel-agent-api $version (fork ${RepoRef.FORK.fullName}@$forkSha)"
        } else {
            "embabel-agent-api $version"
        }
    }
}
