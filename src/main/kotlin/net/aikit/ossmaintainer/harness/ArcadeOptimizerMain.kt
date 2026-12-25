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

import net.aikit.ossmaintainer.config.ContextCompactionSettings
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.config.PromptCachingSettings
import net.aikit.ossmaintainer.dogfood.MaintainerConfig
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.registry.PairRegistry
import net.aikit.ossmaintainer.github.GitHubAppTokenProvider
import net.aikit.ossmaintainer.github.GitHubRestForkPrPort
import net.aikit.ossmaintainer.github.GitHubRestReadPort
import net.aikit.ossmaintainer.github.GitHubStateBranchStore
import net.aikit.ossmaintainer.guard.DailyBudgetGuard
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.guard.Redactor
import net.aikit.ossmaintainer.guard.WriteGuard
import net.aikit.ossmaintainer.llm.FallbackFreeLlmPort
import net.aikit.ossmaintainer.llm.FreeLlmPort
import net.aikit.ossmaintainer.llm.GoogleGenAiRestLlmPort
import net.aikit.ossmaintainer.llm.GuardedLlmPort
import net.aikit.ossmaintainer.llm.LlmProviderEndpoint
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmCompletionResponse
import net.aikit.ossmaintainer.llm.LlmProviderException
import net.aikit.ossmaintainer.llm.OpenAiCompatibleFreeLlmPort
import net.aikit.ossmaintainer.llm.OpenRouterFreeCandidate
import net.aikit.ossmaintainer.llm.OpenRouterFreeCatalog
import net.aikit.ossmaintainer.rulite.RuliteKnowledgeEngine
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

/**
 * Per-run LLM call budget has to cover every configured turn plus a small reflection/retry
 * headroom. The old flat 80-call cap cut a 50-turn x 2-task run short mid-task; the hard cap
 * is now 300 so the full 100-turn x 2-task budget (220 calls) fits.
 */
internal fun optimizerLlmBudget(maxTurns: Int, maxTasks: Int): Int =
    (maxTurns * maxTasks + 20).coerceAtMost(DailyBudgetGuard.HARD_MAX_LLM_CALLS_PER_DAY)

internal fun metricForSkippedDuplicatePr(metric: HarnessRunMetric): HarnessRunMetric =
    metric.copy(
        outcome = HarnessRunMetric.OUTCOME_VERIFIED_DRY_RUN,
        failureCategory = "duplicate_pr_skipped",
        prUrl = "",
    )

/**
 * Selects at most [maxTasks] eligible tasks targeting DISTINCT Maven modules so one batch
 * never opens two colliding PRs inside the same module (e.g. #53 + #54 both in rag-core).
 */
internal fun selectDistinctModuleTasks(
    discovered: List<OptimizationTask>,
    maxTasks: Int,
): List<OptimizationTask> = discovered.distinctBy { it.module }.take(maxTasks)

data class OptimizerCliOptions(
    val targetDir: Path,
    val targetRepo: RepoRef = RepoRef.FORK,
    val goal: OptimizerGoal = OptimizerGoal.ARCADE,
    val instructionsPath: Path? = Path.of(OptimizerGoal.ARCADE.defaultInstructionsPath),
    val models: List<String> = DEFAULT_FREE_GEMINI_MODELS,
    val openRouterModels: String = DEFAULT_OPENROUTER_MODELS,
    val deepseekModels: String = DEFAULT_DEEPSEEK_MODELS,
    val maxTurns: Int = OptimizationRunRequest.DEFAULT_MAX_TURNS,
    val maxTasks: Int = 1,
    val openPr: Boolean = false,
    val persistState: Boolean = false,
    val summaryOut: Path? = null,
    val taskIdFilter: String? = null,
    val excludeTaskIds: Set<String> = emptySet(),
    val ignoreCooldown: Boolean = false,
    val ruliteMode: String = "auto",
    val ruliteMcpBin: Path? = null,
    val compactionEnabled: Boolean = true,
    val compactMaxChars: Int = ContextCompactionPolicy.DEFAULT_MAX_HISTORY_CHARS,
    val compactKeepRecent: Int = ContextCompactionPolicy.DEFAULT_KEEP_RECENT_TURNS,
    internal val explicitCompactionEnabled: Boolean = false,
    internal val explicitCompactMaxChars: Boolean = false,
    internal val explicitCompactKeepRecent: Boolean = false,
) {
    fun toCompactionPolicy(): ContextCompactionPolicy = ContextCompactionPolicy(
        enabled = compactionEnabled,
        maxHistoryChars = compactMaxChars,
        keepRecentTurns = compactKeepRecent,
    )

    companion object {
        val DEFAULT_FREE_GEMINI_MODELS = listOf(
            "gemini-helium",
            "gemini-3.8-flash",
            "gemini-3.5-flash-lite",
        )
        const val DEFAULT_OPENROUTER_MODELS = "auto"
        const val DEFAULT_DEEPSEEK_MODELS = "deepseek-flash"

        fun parse(args: Array<String>, env: (String) -> String? = System::getenv): OptimizerCliOptions {
            var targetDir = env("OSM_OPTIMIZE_TARGET_DIR")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            var targetRepo = env("OSM_OPTIMIZE_TARGET_REPO")?.takeIf { it.isNotBlank() }?.let { RepoRef.parse(it) } ?: RepoRef.FORK
            var goal = OptimizerGoal.parse(env("OSM_OPTIMIZE_GOAL"))
            var instructionsPath: Path? = env("OSM_OPTIMIZE_INSTRUCTIONS")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            var models = env("OSM_GEMINI_MODELS")
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.takeIf { it.isNotEmpty() }
                ?: DEFAULT_FREE_GEMINI_MODELS
            var openRouterModels = env("OSM_OPENROUTER_MODELS")?.trim()?.ifEmpty { null }
                ?: DEFAULT_OPENROUTER_MODELS
            var deepseekModels = env("OSM_DEEPSEEK_MODELS")?.trim()?.ifEmpty { null }
                ?: env("OSM_DEEPSEEK_MODEL")?.trim()?.ifEmpty { null }
                ?: env("DEEPSEEK_MODEL")?.trim()?.ifEmpty { null }
                ?: DEFAULT_DEEPSEEK_MODELS
            var maxTasks = env("OSM_OPTIMIZE_MAX_TASKS")?.toIntOrNull() ?: 1
            var maxTurns = env("OSM_OPTIMIZE_MAX_TURNS")?.toIntOrNull() ?: OptimizationRunRequest.DEFAULT_MAX_TURNS
            var openPr = env("OSM_OPTIMIZE_OPEN_PR").equals("true", ignoreCase = true)
            var persistState = env("OSM_PERSIST_STATE").equals("true", ignoreCase = true)
            var summaryOut = env("OSM_OPTIMIZE_SUMMARY_OUT")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            var taskIdFilter = env("OSM_OPTIMIZE_TASK_ID")?.takeIf { it.isNotBlank() }
            var excludeTaskIds = env("OSM_EXCLUDE_TASK_IDS")
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                ?: emptySet()
            var ignoreCooldown = env("OSM_OPTIMIZE_IGNORE_COOLDOWN").equals("true", ignoreCase = true)
            var ruliteMode = env("OSM_RULITE_MODE")?.trim()?.lowercase()?.ifEmpty { null } ?: "auto"
            var ruliteMcpBin = env("OSM_RULITE_MCP_BIN")?.trim()?.takeIf { it.isNotEmpty() }?.let { Path.of(it) }
            val envCompactEnabled = env("OSM_CONTEXT_COMPACT_ENABLED")?.trim()?.lowercase()
            val envNoAutoCompact = env("OSM_NO_AUTO_COMPACT")?.trim()?.lowercase()
            var explicitCompactionEnabled = false
            var compactionEnabled = when {
                envCompactEnabled in setOf("false", "0", "no", "off") -> {
                    explicitCompactionEnabled = true
                    false
                }
                envNoAutoCompact in setOf("true", "1", "yes", "on") -> {
                    explicitCompactionEnabled = true
                    false
                }
                envCompactEnabled in setOf("true", "1", "yes", "on") -> {
                    explicitCompactionEnabled = true
                    true
                }
                else -> true
            }
            val envCompactMaxChars = env("OSM_CONTEXT_COMPACT_MAX_CHARS")?.trim()?.toIntOrNull()
            var explicitCompactMaxChars = envCompactMaxChars != null
            var compactMaxChars = envCompactMaxChars ?: ContextCompactionPolicy.DEFAULT_MAX_HISTORY_CHARS
            val envCompactKeepRecent = env("OSM_CONTEXT_COMPACT_KEEP_RECENT")?.trim()?.toIntOrNull()
            var explicitCompactKeepRecent = envCompactKeepRecent != null
            var compactKeepRecent = envCompactKeepRecent ?: ContextCompactionPolicy.DEFAULT_KEEP_RECENT_TURNS

            var i = 0
            while (i < args.size) {
                val arg = args[i]
                when {
                    arg.startsWith("--target-dir=") -> targetDir = Path.of(arg.removePrefix("--target-dir="))
                    arg.startsWith("--target-repo=") -> targetRepo = RepoRef.parse(arg.removePrefix("--target-repo="))
                    arg.startsWith("--goal=") -> goal = OptimizerGoal.parse(arg.removePrefix("--goal="))
                    arg.startsWith("--instructions=") -> instructionsPath = Path.of(arg.removePrefix("--instructions="))
                    arg.startsWith("--models=") -> models = arg.removePrefix("--models=").split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    arg.startsWith("--openrouter-models=") -> openRouterModels = arg.removePrefix("--openrouter-models=").trim().ifEmpty { DEFAULT_OPENROUTER_MODELS }
                    arg.startsWith("--deepseek-models=") -> deepseekModels = arg.removePrefix("--deepseek-models=").trim().ifEmpty { DEFAULT_DEEPSEEK_MODELS }
                    arg.startsWith("--max-turns=") -> maxTurns = arg.removePrefix("--max-turns=").toInt()
                    arg.startsWith("--max-tasks=") -> maxTasks = arg.removePrefix("--max-tasks=").toInt()
                    arg == "--open-pr" -> openPr = true
                    arg == "--persist-state" -> persistState = true
                    arg.startsWith("--summary-out=") -> summaryOut = Path.of(arg.removePrefix("--summary-out="))
                    arg.startsWith("--task-id=") -> taskIdFilter = arg.removePrefix("--task-id=").trim().ifEmpty { null }
                    arg.startsWith("--exclude-task-ids=") -> excludeTaskIds = arg.removePrefix("--exclude-task-ids=")
                        .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                    arg == "--ignore-cooldown" -> ignoreCooldown = true
                    arg.startsWith("--rulite=") -> ruliteMode = arg.removePrefix("--rulite=").trim().lowercase()
                    arg.startsWith("--rulite-mcp-bin=") -> ruliteMcpBin = Path.of(arg.removePrefix("--rulite-mcp-bin="))
                    arg.startsWith("--compact-max-chars=") -> {
                        compactMaxChars = arg.removePrefix("--compact-max-chars=").trim().toInt()
                        explicitCompactMaxChars = true
                    }
                    arg == "--compact-max-chars" -> {
                        require(i + 1 < args.size) { "--compact-max-chars requires a value" }
                        compactMaxChars = args[++i].trim().toInt()
                        explicitCompactMaxChars = true
                    }
                    arg.startsWith("--compact-keep-recent=") -> {
                        compactKeepRecent = arg.removePrefix("--compact-keep-recent=").trim().toInt()
                        explicitCompactKeepRecent = true
                    }
                    arg == "--compact-keep-recent" -> {
                        require(i + 1 < args.size) { "--compact-keep-recent requires a value" }
                        compactKeepRecent = args[++i].trim().toInt()
                        explicitCompactKeepRecent = true
                    }
                    arg == "--no-auto-compact" -> {
                        compactionEnabled = false
                        explicitCompactionEnabled = true
                    }
                    else -> throw IllegalArgumentException("Unknown argument: $arg")
                }
                i++
            }
            val resolvedDir = requireNotNull(targetDir) { "--target-dir=<path> (or OSM_OPTIMIZE_TARGET_DIR) is required" }
            val resolvedInstructions = instructionsPath ?: Path.of(goal.defaultInstructionsPath)
            require(targetRepo != RepoRef.UPSTREAM) { "Refusing to optimize upstream repository ${RepoRef.UPSTREAM}" }
            require(models.isNotEmpty()) { "models list must not be empty" }
            require(ruliteMode in setOf("auto", "off")) { "ruliteMode must be auto or off (got '$ruliteMode')" }
            require(compactMaxChars >= 1) { "compactMaxChars must be >= 1 (got $compactMaxChars)" }
            require(compactKeepRecent >= 1) { "compactKeepRecent must be >= 1 (got $compactKeepRecent)" }
            return OptimizerCliOptions(
                targetDir = resolvedDir,
                targetRepo = targetRepo,
                goal = goal,
                instructionsPath = resolvedInstructions,
                models = models,
                openRouterModels = openRouterModels,
                deepseekModels = deepseekModels,
                maxTurns = maxTurns.coerceIn(1, OptimizationRunRequest.MAX_TURNS_LIMIT),
                maxTasks = maxTasks.coerceIn(1, 3),
                openPr = openPr,
                persistState = persistState,
                summaryOut = summaryOut,
                taskIdFilter = taskIdFilter,
                excludeTaskIds = excludeTaskIds,
                ignoreCooldown = ignoreCooldown,
                ruliteMode = ruliteMode,
                ruliteMcpBin = ruliteMcpBin,
                compactionEnabled = compactionEnabled,
                compactMaxChars = compactMaxChars,
                compactKeepRecent = compactKeepRecent,
                explicitCompactionEnabled = explicitCompactionEnabled,
                explicitCompactMaxChars = explicitCompactMaxChars,
                explicitCompactKeepRecent = explicitCompactKeepRecent,
            )
        }
    }
}

/**
 * Resolves the LLM endpoint chain for the ARCADE optimizer:
 * 1. Optional Colab/NInfer endpoint (when both OSM_COLAB_LLM_URL and OSM_COLAB_LLM_API_KEY are set)
 * 2. DeepSeek Flash chain (when DEEPSEEK_API_KEY is set; default deepseek-flash)
 * 3. OpenRouter `$0` `:free` models ordered descending by total token volume (when OPENROUTER_API_KEY is set)
 * 4. Google Free Gemini chain (when GEMINI_API_KEY is set)
 *
 * OpenRouter enforces `$0` spend (`openrouter/free` or `*:free` only). Passing `auto` (default)
 * discovers live models ordered by `total_prompt_tokens + total_completion_tokens` from
 * `openrouter.ai/rankings?view=week`, appending `openrouter/free` last.
 */
internal fun resolveArcadeOptimizerEndpoints(
    options: OptimizerCliOptions,
    openRouterCatalogProvider: () -> List<OpenRouterFreeCandidate> = {
        OpenRouterFreeCatalog.discoverByTotalVolume(maxModels = DEFAULT_OPENROUTER_MAX_MODELS)
    },
    env: (String) -> String? = System::getenv,
): List<LlmProviderEndpoint> {
    val endpoints = mutableListOf<LlmProviderEndpoint>()
    val colabUrl = env("OSM_COLAB_LLM_URL")?.trim().orEmpty()
    val colabApiKey = env("OSM_COLAB_LLM_API_KEY")?.trim().orEmpty()
    if (colabUrl.isNotEmpty() != colabApiKey.isNotEmpty()) {
        System.err.println("Warning: Colab/NInfer is disabled: both OSM_COLAB_LLM_URL and OSM_COLAB_LLM_API_KEY must be set")
    }
    if (colabUrl.isNotEmpty() && colabApiKey.isNotEmpty()) {
        val colabModel = env("OSM_COLAB_LLM_MODEL")?.trim().orEmpty()
            .ifEmpty { LlmProviderEndpoint.ColabNinfer.DEFAULT_MODEL }
        endpoints += LlmProviderEndpoint.ColabNinfer(baseUrl = colabUrl, model = colabModel)
    }
    val deepseekApiKey = env("DEEPSEEK_API_KEY")?.trim().orEmpty()
    if (deepseekApiKey.isNotEmpty()) {
        val deepseekBaseUrl = env("OSM_DEEPSEEK_BASE_URL")?.trim().orEmpty()
            .ifEmpty { env("DEEPSEEK_BASE_URL")?.trim().orEmpty() }
            .ifEmpty { LlmProviderEndpoint.DeepSeekApi.DEFAULT_BASE_URL }
        val deepseekModels = options.deepseekModels.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { listOf(LlmProviderEndpoint.DeepSeekApi.DEFAULT_MODEL) }
        endpoints += deepseekModels.map { LlmProviderEndpoint.DeepSeekApi(model = it, baseUrl = deepseekBaseUrl) }
    }
    val openRouterApiKey = env("OPENROUTER_API_KEY")?.trim().orEmpty()
    if (openRouterApiKey.isNotEmpty()) {
        val rawModels = options.openRouterModels.trim()
        val candidates = if (rawModels.isEmpty() || rawModels.equals(OptimizerCliOptions.DEFAULT_OPENROUTER_MODELS, ignoreCase = true)) {
            openRouterCatalogProvider()
        } else {
            OpenRouterFreeCatalog.parseExplicitModels(rawModels)
        }
        if (candidates.isNotEmpty()) {
            println(
                "Resolved OpenRouter :free chain (volume order): " +
                    candidates.joinToString(" -> ") {
                        "${it.modelId}(vol=${formatTokenVolume(it.totalVolumeTokens)},json=${it.supportsJsonObject})"
                    },
            )
            endpoints += candidates.map { it.toEndpoint() }
        }
    }
    val geminiApiKey = env("GEMINI_API_KEY")?.trim().orEmpty()
    if (geminiApiKey.isNotEmpty()) {
        endpoints += options.models.map { LlmProviderEndpoint.GeminiApiFree(model = it) }
    }
    require(endpoints.isNotEmpty()) {
        "Set DEEPSEEK_API_KEY, OPENROUTER_API_KEY, GEMINI_API_KEY, or both OSM_COLAB_LLM_URL and OSM_COLAB_LLM_API_KEY, to run the ARCADE optimizer"
    }
    return endpoints
}

private fun formatTokenVolume(tokens: Long): String = when {
    tokens >= 1_000_000_000_000L -> String.format(java.util.Locale.US, "%.2fT", tokens / 1_000_000_000_000.0)
    tokens >= 1_000_000_000L -> String.format(java.util.Locale.US, "%.1fB", tokens / 1_000_000_000.0)
    tokens >= 1_000_000L -> String.format(java.util.Locale.US, "%.1fM", tokens / 1_000_000.0)
    tokens > 0L -> tokens.toString()
    else -> "unranked"
}

internal fun resolveColabTimeoutSec(env: (String) -> String? = System::getenv): Long =
    env("OSM_COLAB_LLM_TIMEOUT_SEC")?.toLongOrNull()?.coerceIn(MIN_COLAB_TIMEOUT_SEC, MAX_COLAB_TIMEOUT_SEC)
        ?: DEFAULT_COLAB_TIMEOUT_SEC

internal fun resolveDeepSeekReasoningEffort(env: (String) -> String? = System::getenv): String {
    val raw = env("OSM_DEEPSEEK_REASONING_EFFORT")?.trim()?.lowercase().orEmpty()
    return if (raw in LlmCompletionRequest.ALLOWED_REASONING_EFFORTS) raw else DEFAULT_DEEPSEEK_REASONING_EFFORT
}

private const val DEFAULT_COLAB_TIMEOUT_SEC = 120L
private const val MIN_COLAB_TIMEOUT_SEC = 30L
private const val MAX_COLAB_TIMEOUT_SEC = 300L
private const val COLAB_CONNECT_TIMEOUT_SEC = 3L
private const val DEFAULT_OPENROUTER_MAX_MODELS = 8
private const val OPENROUTER_TIMEOUT_SEC = 45L
private val OPENROUTER_DISABLE_STATUS_CODES = setOf(400, 401, 402, 403, 404)
private val OPENROUTER_COOLDOWN_STATUS_CODES = setOf(200, 429, 502, 503, 504)
private val OPENROUTER_TIMEOUT_COOLDOWN_DURATION: Duration = Duration.ofSeconds(300)
private val DEEPSEEK_COOLDOWN_STATUS_CODES = setOf(200, 429, 502, 503, 504)
private val DEEPSEEK_COOLDOWN_DURATION: Duration = Duration.ofSeconds(180)
private val GEMINI_DISABLE_STATUS_CODES = setOf(400, 401, 402, 403, 404)
private val GEMINI_COOLDOWN_STATUS_CODES = setOf(200, 429, 502, 503, 504)
private val GEMINI_COOLDOWN_DURATION: Duration = Duration.ofSeconds(180)
private const val GEMINI_TIMEOUT_SEC = 60L
private const val DEEPSEEK_TIMEOUT_SEC = 90L
private const val DEFAULT_DEEPSEEK_REASONING_EFFORT = "medium"
private val DEEPSEEK_DISABLE_STATUS_CODES = setOf(400, 401, 402, 403, 404)
private val COLAB_DISABLE_STATUS_CODES = setOf(400, 401, 402, 403, 404)

/**
 * When Colab is placed ahead of fallback providers, trip the breaker immediately on any error
 * so subsequent turns skip an unreachable tunnel/VM. When Colab is the sole configured provider
 * (e.g. zero-tunnel local Colab batch), disable permanently only on non-retryable 4xx errors so
 * a single slow turn timeout does not terminate the whole run.
 */
internal fun colabDisablePredicate(soleProvider: Boolean): (LlmProviderException) -> Boolean =
    if (soleProvider) {
        { e -> e.statusCode in COLAB_DISABLE_STATUS_CODES }
    } else {
        { true }
    }

/**
 * Wall-clock deadline for one LLM call. HttpRequest.timeout alone does not interrupt a
 * stalled response-body read (BodyHandlers.ofInputStream), so the call runs on a virtual
 * thread and a TimeoutException becomes an LlmProviderException for FallbackFreeLlmPort.
 */
internal class DeadlineFreeLlmPort(
    private val delegate: FreeLlmPort,
    private val timeout: Duration,
) : FreeLlmPort {
    override val providerName: String get() = delegate.providerName
    override val modelName: String get() = delegate.modelName

    override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
        val result = CompletableFuture<LlmCompletionResponse>()
        val worker = Thread.startVirtualThread {
            try {
                result.complete(delegate.complete(request))
            } catch (e: Throwable) {
                result.completeExceptionally(e)
            }
        }
        return try {
            result.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            result.cancel(true)
            worker.interrupt()
            throw LlmProviderException(providerName, null, "$providerName timed out after ${timeout.toSeconds()}s")
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is LlmProviderException) throw cause
            throw LlmProviderException(providerName, null, "$providerName failed: ${cause?.message ?: cause?.javaClass?.simpleName}", cause)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            result.cancel(true)
            worker.interrupt()
            throw LlmProviderException(providerName, null, "$providerName interrupted")
        }
    }
}

/**
 * Circuit breaker for the optional Colab/NInfer provider: after the first LlmProviderException
 * it short-circuits for the rest of this run, before the gate/budget is charged, so
 * FallbackFreeLlmPort continues on the Gemini chain without spending the daily budget twice
 * on every later turn.
 */
internal class DisableAfterFailureLlmPort(
    private val delegate: FreeLlmPort,
    private val disableOn: (LlmProviderException) -> Boolean = { true },
    private val cooldownOn: (LlmProviderException) -> Boolean = { false },
    private val cooldownDuration: Duration = DEEPSEEK_COOLDOWN_DURATION,
    private val clock: Clock = Clock.systemUTC(),
) : FreeLlmPort {
    private val disabled = AtomicBoolean(false)
    private val cooldownUntilMs = AtomicLong(0L)
    private val lastStatus = AtomicReference<Int?>(null)

    override val providerName: String get() = delegate.providerName
    override val modelName: String get() = delegate.modelName

    private fun statusLabel(code: Int?): String = code?.let { "HTTP $it" } ?: "timeout/transient"

    override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
        if (disabled.get()) {
            throw LlmProviderException(
                providerName,
                lastStatus.get(),
                "$providerName:$modelName disabled after an earlier failure in this run (${statusLabel(lastStatus.get())})",
            )
        }
        val remainingMs = cooldownUntilMs.get() - clock.millis()
        if (remainingMs > 0L) {
            val remainingSec = (remainingMs + 999L) / 1000L
            throw LlmProviderException(
                providerName,
                lastStatus.get(),
                "$providerName:$modelName in cooldown (${remainingSec}s left after ${statusLabel(lastStatus.get())})",
            )
        }
        try {
            return delegate.complete(request)
        } catch (e: LlmProviderException) {
            lastStatus.set(e.statusCode)
            val detail = Redactor.excerpt(e.message.orEmpty(), 140)
            val label = statusLabel(e.statusCode)
            when {
                disableOn(e) -> {
                    disabled.set(true)
                    println("LLM breaker DISABLED $providerName:$modelName ($label): $detail")
                }
                cooldownOn(e) -> {
                    cooldownUntilMs.set(clock.millis() + cooldownDuration.toMillis())
                    println("LLM breaker COOLDOWN ${cooldownDuration.toSeconds()}s for $providerName:$modelName ($label): $detail")
                }
                else -> {
                    println("LLM transient failure $providerName:$modelName ($label): $detail")
                }
            }
            throw e
        }
    }
}

/**
 * CLI entrypoint for the autonomous Google Free Gemini + Embabel tool-using ARCADE optimizer.
 * Dry-run by default; pass `--open-pr` to push verified branches and open PRs on the target fork,
 * and `--persist-state` to persist `harness/metrics.jsonl` and `harness/lessons.json` on `triage-state`.
 */
object ArcadeOptimizerMain {
    private val mapper: JsonMapper = JsonMapper.builder().build()
    const val ARCADE_OPTIMIZE_EVENT = "arcade-optimize"
    const val ARCADE_SPEED_LOOP_EVENT = "arcade-speed-loop"

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            if (args.any { it == "--dispatch-only" }) {
                dispatchViaGitHubApp()
                return
            }
            run(OptimizerCliOptions.parse(args))
        } catch (e: Exception) {
            System.err.println("ArcadeOptimizerMain error: ${Redactor.excerpt(e.message ?: e.javaClass.simpleName, 240)}")
            exitProcess(1)
        }
    }

    /**
     * Triggers `arcade-optimizer.yml` on [RepoRef.AGENT_REPO] via GitHub `repository_dispatch`
     * using a short-lived GitHub App installation token (`contents:write`), avoiding static PATs.
     */
    fun dispatchViaGitHubApp(clock: Clock = Clock.systemUTC(), eventType: String = ARCADE_OPTIMIZE_EVENT) {
        val settings = OssMaintainerSettings(dryRun = false, maxRequestsPerMinute = 20, rateLimitMaxWait = Duration.ofSeconds(30))
        val killSwitch = KillSwitch(settings)
        killSwitch.check()
        val gate = OutboundGate.from(settings, killSwitch, clock)
        val appTokenProvider = GitHubAppTokenProvider.fromEnv(gate = gate, clock = clock)
            ?: error("GitHub App credentials (OSM_GITHUB_APP_*) are required for --dispatch-only")
        val token = appTokenProvider.tokenForStateBranch(RepoRef.AGENT_REPO)
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
        val uri = URI.create("${GitHubRestReadPort.DEFAULT_BASE_URL}/repos/${RepoRef.AGENT_REPO.owner}/${RepoRef.AGENT_REPO.name}/dispatches")
        val payload = mapper.writeValueAsString(
            mapOf(
                "event_type" to eventType,
                "client_payload" to mapOf(
                    "target_repo" to RepoRef.FORK.fullName,
                    "triggered_at" to clock.instant().toString(),
                ),
            ),
        )
        val req = HttpRequest.newBuilder(uri)
            .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "application/vnd.github+json")
            .header("Content-Type", "application/json")
            .header("X-GitHub-Api-Version", GitHubRestReadPort.API_VERSION)
            .header("User-Agent", GitHubRestReadPort.USER_AGENT)
            .header("Authorization", "Bearer $token")
            .build()
        val resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (resp.statusCode() !in 200..299) {
            error("GitHub repository_dispatch returned HTTP ${resp.statusCode()}: ${Redactor.excerpt(resp.body(), 200)}")
        }
        println("Dispatched repository_dispatch event '$eventType' on ${RepoRef.AGENT_REPO.fullName} (HTTP ${resp.statusCode()})")
    }

    fun run(options: OptimizerCliOptions, clock: Clock = Clock.systemUTC()) {
        val settings = OssMaintainerSettings.fromEnv(
            dryRun = !options.openPr && !options.persistState,
            maxRequestsPerMinute = 30,
            rateLimitMaxWait = Duration.ofSeconds(60),
        )
        val (effectivePromptCaching, effectiveCompactionPolicy) = resolveEffectiveCacheAndCompaction(
            options = options,
            baseSettings = settings,
        )
        println(
            "Cache & compaction policy: promptCache(enabled=${effectivePromptCaching.enabled}, retention=${effectivePromptCaching.promptCacheRetention ?: "default"}, prefix=${effectivePromptCaching.promptCacheKeyPrefix}), " +
                "compaction(enabled=${effectiveCompactionPolicy.enabled}, maxChars=${effectiveCompactionPolicy.maxHistoryChars}, keepRecent=${effectiveCompactionPolicy.keepRecentTurns})",
        )
        val killSwitch = KillSwitch(settings)
        killSwitch.check()
        val gate = OutboundGate.from(settings, killSwitch, clock)
        val dailyBudget = DailyBudgetGuard(
            maxCallsPerDay = optimizerLlmBudget(options.maxTurns, options.maxTasks),
            clock = clock,
        )
        val writeGuard = WriteGuard(settings, killSwitch, allowedPrRepos = setOf(options.targetRepo))
        val appTokenProvider = GitHubAppTokenProvider.fromEnv(gate = gate, clock = clock)
        val stateStore = if (options.persistState) {
            GitHubStateBranchStore(
                writeGuard = writeGuard,
                gate = gate,
                readTokenProvider = appTokenProvider?.let { p -> { p.tokenForRead() } },
                writeTokenProvider = appTokenProvider?.let { p -> { repo -> p.tokenForStateBranch(repo) } },
            )
        } else {
            null
        }

        val endpoints = resolveArcadeOptimizerEndpoints(options)
        println("Resolved LLM chain (${endpoints.size}): " + endpoints.joinToString(" -> ") { "${it.providerName}:${it.model}" })
        val openRouterApiKey = System.getenv("OPENROUTER_API_KEY")?.trim().orEmpty()
        val deepseekApiKey = System.getenv("DEEPSEEK_API_KEY")?.trim().orEmpty()
        val geminiApiKey = System.getenv("GEMINI_API_KEY")?.trim().orEmpty()
        val colabApiKey = System.getenv("OSM_COLAB_LLM_API_KEY")?.trim().orEmpty()
        val colabTimeoutSec = resolveColabTimeoutSec()
        val colabHttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(COLAB_CONNECT_TIMEOUT_SEC))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

        val providerList: List<FreeLlmPort> = endpoints.map { endpoint ->
            when (endpoint) {
                is LlmProviderEndpoint.ColabNinfer -> DisableAfterFailureLlmPort(
                    delegate = GuardedLlmPort(
                        delegate = DeadlineFreeLlmPort(
                            delegate = OpenAiCompatibleFreeLlmPort(
                                endpoint = endpoint,
                                apiKeySupplier = { colabApiKey },
                                httpClient = colabHttpClient,
                                requestTimeout = Duration.ofSeconds(colabTimeoutSec),
                            ),
                            timeout = Duration.ofSeconds(colabTimeoutSec),
                        ),
                        gate = gate,
                        dailyBudget = dailyBudget,
                    ),
                    disableOn = colabDisablePredicate(soleProvider = endpoints.size == 1),
                    clock = clock,
                )

                is LlmProviderEndpoint.DeepSeekApi -> DisableAfterFailureLlmPort(
                    delegate = GuardedLlmPort(
                        delegate = DeadlineFreeLlmPort(
                            delegate = OpenAiCompatibleFreeLlmPort(
                                endpoint = endpoint,
                                apiKeySupplier = { deepseekApiKey },
                                requestTimeout = Duration.ofSeconds(DEEPSEEK_TIMEOUT_SEC),
                            ),
                            timeout = Duration.ofSeconds(DEEPSEEK_TIMEOUT_SEC),
                        ),
                        gate = gate,
                        dailyBudget = dailyBudget,
                    ),
                    disableOn = { it.statusCode in DEEPSEEK_DISABLE_STATUS_CODES },
                    cooldownOn = { it.statusCode == null || it.statusCode in DEEPSEEK_COOLDOWN_STATUS_CODES },
                    cooldownDuration = DEEPSEEK_COOLDOWN_DURATION,
                    clock = clock,
                )

                is LlmProviderEndpoint.OpenRouterFree -> DisableAfterFailureLlmPort(
                    delegate = GuardedLlmPort(
                        delegate = DeadlineFreeLlmPort(
                            delegate = OpenAiCompatibleFreeLlmPort(
                                endpoint = endpoint,
                                apiKeySupplier = { openRouterApiKey },
                                requestTimeout = Duration.ofSeconds(OPENROUTER_TIMEOUT_SEC),
                            ),
                            timeout = Duration.ofSeconds(OPENROUTER_TIMEOUT_SEC),
                        ),
                        gate = gate,
                        dailyBudget = dailyBudget,
                    ),
                    disableOn = { it.statusCode in OPENROUTER_DISABLE_STATUS_CODES },
                    cooldownOn = { it.statusCode == null || it.statusCode in OPENROUTER_COOLDOWN_STATUS_CODES },
                    cooldownDuration = OPENROUTER_TIMEOUT_COOLDOWN_DURATION,
                    clock = clock,
                )

                is LlmProviderEndpoint.GeminiApiFree -> DisableAfterFailureLlmPort(
                    delegate = GuardedLlmPort(
                        delegate = DeadlineFreeLlmPort(
                            delegate = GoogleGenAiRestLlmPort(
                                endpoint = endpoint,
                                credentialSupplier = { geminiApiKey },
                                requestTimeout = Duration.ofSeconds(GEMINI_TIMEOUT_SEC),
                            ),
                            timeout = Duration.ofSeconds(GEMINI_TIMEOUT_SEC),
                        ),
                        gate = gate,
                        dailyBudget = dailyBudget,
                    ),
                    disableOn = { it.statusCode in GEMINI_DISABLE_STATUS_CODES },
                    cooldownOn = { it.statusCode == null || it.statusCode in GEMINI_COOLDOWN_STATUS_CODES },
                    cooldownDuration = GEMINI_COOLDOWN_DURATION,
                    clock = clock,
                )

                else -> error("Unsupported ARCADE optimizer endpoint: ${endpoint.providerName}")
            }
        }
        val primaryLlm: FreeLlmPort = FallbackFreeLlmPort(providerList)
        val reflectorLlm: FreeLlmPort = primaryLlm

        val profile = InstructionRegistry.loadInstructionProfile(options.instructionsPath)
        val remoteMetricsFile = runCatching { stateStore?.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.HARNESS_METRICS_PATH) }.getOrNull()
        val remoteLessonsFile = runCatching { stateStore?.readFile(RepoRef.AGENT_REPO, GitHubStateBranchStore.HARNESS_LESSONS_PATH) }.getOrNull()
        val historicalMetrics = InstructionRegistry.parseMetricsJsonl(remoteMetricsFile?.content).toMutableList()
        var activeLessons = InstructionRegistry.parseLessons(remoteLessonsFile?.content)

        val baseSha = runGit(options.targetDir, listOf("rev-parse", "HEAD")).trim()
        val baselineSnapshot = ArcadeTaskDiscovery.runArcadeSnapshot(options.targetDir)
        println(
            "Baseline ARCADE (${options.targetRepo.fullName}@${baseSha.take(9)}): " +
                "cycles=${baselineSnapshot.totalCycles}, high=${baselineSnapshot.totalHighSmells}, " +
                "total=${baselineSnapshot.totalSmells}, specErrors=${baselineSnapshot.specErrors}",
        )

        val openBranches = fetchOpenPrBranches(options.targetRepo, writeGuard, gate, appTokenProvider)
        val moduleTreeCache = mutableMapOf<Pair<String, String>, Boolean>()
        val currentModuleTrees = mutableMapOf<String, String?>()
        val moduleUnchangedSinceSha: (String, String) -> Boolean = { module, priorSha ->
            val normMod = module.trim('/')
            if (normMod.isEmpty()) {
                false
            } else {
                moduleTreeCache.getOrPut(normMod to priorSha) {
                    val curTree = currentModuleTrees.getOrPut(normMod) {
                        runCatching { runGit(options.targetDir, listOf("rev-parse", "$baseSha:$normMod")).trim() }
                            .getOrNull()?.takeIf { it.isNotEmpty() }
                    }
                    val oldTree = runCatching {
                        runGit(options.targetDir, listOf("rev-parse", "$priorSha:$normMod")).trim()
                    }.getOrNull()?.takeIf { it.isNotEmpty() }
                    curTree != null && curTree == oldTree
                }
            }
        }
        val (cooldownIds, cooledModuleTaskTypes, perfSuccessCooldownIds) = if (options.ignoreCooldown) {
            println("Cooldown bypassed (--ignore-cooldown / OSM_OPTIMIZE_IGNORE_COOLDOWN=true)")
            Triple(emptySet<String>(), emptySet<Pair<String, String>>(), emptySet<String>())
        } else {
            val taskCooldown = InstructionRegistry.cooldownTaskIds(
                historicalMetrics,
                currentBaseSha = baseSha,
                maxConsecutiveFailures = 2,
                cooldownWindow = java.time.Duration.ofHours(12),
                now = clock.instant(),
                moduleUnchangedSinceSha = moduleUnchangedSinceSha,
            )
            val swapCooldown = InstructionRegistry.cooldownModuleTaskTypes(
                historicalMetrics,
                maxConsecutiveSwaps = 2,
                cooldownWindow = java.time.Duration.ofHours(24),
                now = clock.instant(),
                currentBaseSha = baseSha,
                moduleUnchangedSinceSha = moduleUnchangedSinceSha,
            )
            val laneSuccessCooldown = when (options.goal) {
                OptimizerGoal.PERFORMANCE -> InstructionRegistry.recentlySucceededTaskIds(
                    historicalMetrics,
                    taskType = "performance",
                    cooldownWindow = java.time.Duration.ofHours(24),
                    now = clock.instant(),
                )
                OptimizerGoal.JAVA_MODERNIZE -> InstructionRegistry.recentlySucceededTaskIds(
                    historicalMetrics,
                    taskType = "java_modern",
                    cooldownWindow = java.time.Duration.ofHours(24),
                    now = clock.instant(),
                )
                OptimizerGoal.ARCADE -> emptySet()
            }
            Triple(taskCooldown, swapCooldown, laneSuccessCooldown)
        }

        // Module-level cross-lane lock: an open auto/arcade-*, auto/perf-*, OR auto/java-* PR on module M
        // blocks ALL M tasks across all lanes so parallel optimizers never conflict on the same module.
        val allUnfilteredArcadeTasks = ArcadeTaskDiscovery.discoverTasks(
            repoDir = options.targetDir,
            snapshot = baselineSnapshot,
            openBranches = emptySet(),
            cooldownTaskIds = emptySet(),
        )
        val allUnfilteredPerfTasks = ArcadeTaskDiscovery.discoverPerformanceTasks(
            repoDir = options.targetDir,
            snapshot = baselineSnapshot,
            openBranches = emptySet(),
            cooldownTaskIds = emptySet(),
        )
        val allUnfilteredJavaModernTasks = ArcadeTaskDiscovery.discoverJavaModernizationTasks(
            repoDir = options.targetDir,
            snapshot = baselineSnapshot,
            openBranches = emptySet(),
            cooldownTaskIds = emptySet(),
        )
        val allUnfilteredTasks = allUnfilteredArcadeTasks + allUnfilteredPerfTasks + allUnfilteredJavaModernTasks
        val claimedModules = allUnfilteredTasks
            .filter { it.taskId in options.excludeTaskIds }
            .map { it.module }
            .toSet()
        val blockedModules = ArcadeTaskDiscovery.blockedModulesByOpenBranches(
            allTasks = allUnfilteredTasks,
            openBranches = openBranches,
        ) + claimedModules

        val discovered = when (options.goal) {
            OptimizerGoal.ARCADE -> ArcadeTaskDiscovery.discoverTasks(
                repoDir = options.targetDir,
                snapshot = baselineSnapshot,
                openBranches = openBranches,
                cooldownTaskIds = cooldownIds + options.excludeTaskIds,
            )
            OptimizerGoal.PERFORMANCE -> ArcadeTaskDiscovery.discoverPerformanceTasks(
                repoDir = options.targetDir,
                snapshot = baselineSnapshot,
                openBranches = openBranches,
                cooldownTaskIds = cooldownIds + perfSuccessCooldownIds + options.excludeTaskIds,
            )
            OptimizerGoal.JAVA_MODERNIZE -> ArcadeTaskDiscovery.discoverJavaModernizationTasks(
                repoDir = options.targetDir,
                snapshot = baselineSnapshot,
                openBranches = openBranches,
                cooldownTaskIds = cooldownIds + perfSuccessCooldownIds + options.excludeTaskIds,
            )
        }.let { all ->
            filterEligibleTasks(all, blockedModules, cooledModuleTaskTypes)
        }.let { all ->
            if (options.taskIdFilter != null) all.filter { it.taskId == options.taskIdFilter } else all
        }

        val swapCooldownNote = if (cooledModuleTaskTypes.isNotEmpty()) {
            ", smellSwapCooldown=${cooledModuleTaskTypes.size} (${cooledModuleTaskTypes.joinToString { "${it.first}:${it.second}" }})"
        } else {
            ""
        }
        val perfCooldownNote = if (perfSuccessCooldownIds.isNotEmpty()) {
            ", successCooldown=${perfSuccessCooldownIds.size}"
        } else {
            ""
        }
        println("Discovered ${discovered.size} eligible ${options.goal.cliName} task(s) (openBranches=${openBranches.size}, blockedModules=${blockedModules.size}, cooldown=${cooldownIds.size}$swapCooldownNote$perfCooldownNote, claimed=${options.excludeTaskIds.size}): ${discovered.take(5).map { it.taskId }}")

        val (ruliteEngine, ruliteInit) = RuliteKnowledgeEngine.openIfAvailable(
            explicitPath = options.ruliteMcpBin,
            killSwitch = killSwitch,
            enabled = options.ruliteMode != "off",
        )
        val runResults = mutableListOf<OptimizationRunResult>()
        val diagnoses = mutableListOf<TargetDiagnosis>()
        try {
            val codeGraphHandle: String? = if (ruliteEngine != null) {
                try {
                    val (handle, stats) = ruliteEngine.ingestJvmCodeGraph(options.targetDir)
                    println("rul-sqlite sidecar indexed JVM codegraph: nodes=${stats.first}, edges=${stats.second}")
                    handle
                } catch (e: KillSwitchEngaged) {
                    throw e
                } catch (err: Exception) {
                    System.err.println("Warning: rul-sqlite JVM codegraph skipped: ${Redactor.excerpt(err.message ?: err.javaClass.simpleName, 140)}")
                    null
                }
            } else {
                if (options.ruliteMode != "off") {
                    println("rul-sqlite sidecar fallback: ${ruliteInit.fallbackReason}")
                }
                null
            }

            val agent = ArcadeCodeOptimizerAgent(
                llm = primaryLlm,
                reflectorLlm = reflectorLlm,
                killSwitch = killSwitch,
                clock = clock,
                deepSeekReasoningEffort = resolveDeepSeekReasoningEffort(),
            )

            val runSystemPromptLessons = activeLessons.toList()
            val attemptedTaskIds = mutableSetOf<String>()
            val attemptedModules = mutableSetOf<String>()
            var completedSlots = 0
            var rotationsUsed = 0
            while (completedSlots < options.maxTasks && rotationsUsed <= MAX_STAGNATION_ROTATIONS) {
                val task = selectRotationCandidate(discovered, attemptedTaskIds, attemptedModules) ?: break
                attemptedTaskIds += task.taskId
                attemptedModules += task.module
                println("=== Optimizing [${options.goal.cliName}] ${task.taskId} (${task.module}): ${task.description} ===")
                val worktreeDir = Files.createTempDirectory("osm-opt-${task.taskId}-")
                Files.deleteIfExists(worktreeDir)
                try {
                    runGit(options.targetDir, listOf("worktree", "add", "-B", task.branchName, worktreeDir.toAbsolutePath().toString(), "HEAD"))
                    val res = agent.optimize(
                        OptimizationRunRequest(
                            targetRepoSlug = options.targetRepo.fullName,
                            worktreeDir = worktreeDir,
                            baseSha = baseSha,
                            task = task,
                            baselineSnapshot = baselineSnapshot,
                            instructionProfile = profile,
                            activeLessons = runSystemPromptLessons,
                            maxTurns = options.maxTurns,
                            maxFiles = OptimizationRunRequest.maxFilesForTask(task.taskType),
                            maxChangedLines = OptimizationRunRequest.maxChangedLinesForTask(task.taskType),
                            openPr = options.openPr,
                            rulite = ruliteEngine,
                            codeGraphHandle = codeGraphHandle,
                            goal = options.goal,
                            compactionPolicy = effectiveCompactionPolicy,
                            promptCaching = effectivePromptCaching,
                        ),
                    )
                    var finalMetric = res.metric
                    if (res.passedHardGate && options.openPr) {
                        val freshOpenBranches = fetchOpenPrBranches(options.targetRepo, writeGuard, gate, appTokenProvider)
                        val freshBlockedModules = ArcadeTaskDiscovery.blockedModulesByOpenBranches(
                            allTasks = allUnfilteredTasks,
                            openBranches = freshOpenBranches,
                        )
                        if (shouldSkipDuplicatePr(task, freshOpenBranches, freshBlockedModules)) {
                            finalMetric = metricForSkippedDuplicatePr(finalMetric)
                            println("SKIPPING PR OPEN for ${task.taskId} (${task.module}): concurrent PR already open on branch or module.")
                        } else {
                            val prUrl = commitPushAndOpenPr(
                                worktreeDir = worktreeDir,
                                targetRepo = options.targetRepo,
                                task = task,
                                result = res,
                                baseline = baselineSnapshot,
                                appTokenProvider = appTokenProvider,
                                goal = options.goal,
                            )
                            finalMetric = finalMetric.copy(prUrl = prUrl)
                            println("OPENED PR: $prUrl")
                        }
                    }

                    historicalMetrics += finalMetric
                    activeLessons = InstructionRegistry.evolveLessons(
                        existing = activeLessons,
                        runSucceeded = finalMetric.succeeded,
                        newRule = res.distilledLesson,
                        newCategory = res.distilledCategory,
                        now = clock.instant(),
                    )
                    runResults += res.copy(metric = finalMetric)
                    println(
                        "RESULT ${task.taskId}: outcome=${finalMetric.outcome}, turns=${finalMetric.turnsUsed}, " +
                            "cycles=${finalMetric.cyclesBefore}->${finalMetric.cyclesAfter}, " +
                            "high=${finalMetric.highSmellsBefore}->${finalMetric.highSmellsAfter}, " +
                            "total=${finalMetric.smellsBefore}->${finalMetric.smellsAfter}, " +
                            "compactions=${res.compactionsTriggered}, " +
                            "lesson=${res.distilledLesson ?: "(none)"}",
                    )
                    if (res.shouldRotateTarget && res.diagnosis != null) {
                        diagnoses += res.diagnosis
                        rotationsUsed++
                        println("ROTATING TARGET after stagnation on ${task.taskId} (${task.module}): ${res.diagnosis.reason}")
                    } else {
                        completedSlots++
                    }
                } finally {
                    runCatching { runGit(options.targetDir, listOf("worktree", "remove", "--force", worktreeDir.toAbsolutePath().toString())) }
                    runCatching { runGit(options.targetDir, listOf("branch", "-D", task.branchName)) }
                }
            }
        } finally {
            runCatching { ruliteEngine?.close() }
            if (stateStore != null && runResults.isNotEmpty()) {
                val newMetrics = runResults.map { it.metric }
                runCatching {
                    stateStore.updateFile(
                        target = RepoRef.AGENT_REPO,
                        path = GitHubStateBranchStore.HARNESS_METRICS_PATH,
                        commitMessage = "chore(harness): record optimizer metrics (${runResults.last().metric.runId})",
                        existingFile = remoteMetricsFile,
                    ) { latest ->
                        val remoteList = InstructionRegistry.parseMetricsJsonl(latest?.content)
                        val merged = InstructionRegistry.mergeMetrics(remoteList, newMetrics, maxLines = 500)
                        merged.joinToString("\n") { InstructionRegistry.serializeMetricLine(it) } + "\n"
                    }
                    stateStore.updateFile(
                        target = RepoRef.AGENT_REPO,
                        path = GitHubStateBranchStore.HARNESS_LESSONS_PATH,
                        commitMessage = "chore(harness): evolve self-improvement lessons (${activeLessons.size} active)",
                        existingFile = remoteLessonsFile,
                    ) { latest ->
                        var mergedLessons = InstructionRegistry.parseLessons(latest?.content)
                        for (res in runResults) {
                            mergedLessons = InstructionRegistry.evolveLessons(
                                existing = mergedLessons,
                                runSucceeded = res.metric.succeeded,
                                newRule = res.distilledLesson,
                                newCategory = res.distilledCategory,
                                now = clock.instant(),
                            )
                        }
                        InstructionRegistry.serializeLessons(mergedLessons)
                    }
                    println("Persisted harness/metrics.jsonl and harness/lessons.json to triage-state branch (optimistic merge).")
                }.onFailure { err ->
                    System.err.println("Warning: failed to persist harness state: ${Redactor.excerpt(err.message ?: err.javaClass.simpleName, 160)}")
                }
            }
        }

        val scorecard = InstructionRegistry.computeScorecard(historicalMetrics, activeLessons.size)
        val summaryMd = buildString {
            appendLine(InstructionRegistry.formatScorecardMarkdown(scorecard, historicalMetrics))
            if (diagnoses.isNotEmpty()) {
                appendLine()
                appendLine(renderDiagnosesMarkdown(diagnoses))
            }
            if (runResults.isNotEmpty()) {
                val totalPrompt = runResults.sumOf { it.promptTokens }
                val totalHit = runResults.sumOf { it.promptCacheHitTokens }
                val totalMiss = runResults.sumOf { it.promptCacheMissTokens }
                val totalCompletion = runResults.sumOf { it.completionTokens }
                val totalCompactions = runResults.sumOf { it.compactionsTriggered }
                val totalCompactedEntries = runResults.sumOf { it.compactedHistoryEntries }
                val totalCharsSaved = runResults.sumOf { it.charsSavedByCompaction }
                val cacheDenom = if (totalHit + totalMiss > 0) totalHit + totalMiss else totalPrompt
                val hitRate = if (cacheDenom > 0) (totalHit.toDouble() * 100.0 / cacheDenom).coerceIn(0.0, 100.0) else 0.0
                appendLine()
                appendLine("### DeepSeek Prompt Cache Telemetry")
                appendLine(
                    String.format(
                        java.util.Locale.US,
                        "- **Prompt Cache Hit Rate:** `%.1f%%` (`hit=%d`, `miss=%d`, `prompt=%d`, `completion=%d`)",
                        hitRate,
                        totalHit,
                        totalMiss,
                        totalPrompt,
                        totalCompletion,
                    ),
                )
                appendLine(
                    "- **Epoch Context Compaction:** `compactions=$totalCompactions`, `compactedEntries=$totalCompactedEntries`, `charsSaved=$totalCharsSaved`",
                )
                appendLine()
                appendLine("### Turn Trace (Latest Run)")
                runResults.last().turnLog.forEach { appendLine("- $it") }
                runResults.last().distilledLesson?.let {
                    appendLine()
                    appendLine("**Distilled Self-Improvement Lesson:** `$it`")
                }
            }
        }
        options.summaryOut?.let { outPath ->
            Files.writeString(outPath, summaryMd)
        }
        println(summaryMd)
    }

    internal const val MAX_STAGNATION_ROTATIONS = 2

    internal fun shouldSkipDuplicatePr(
        task: OptimizationTask,
        freshOpenBranches: Set<String>,
        freshBlockedModules: Set<String>,
    ): Boolean = task.branchName in freshOpenBranches || task.module in freshBlockedModules

    internal fun filterEligibleTasks(
        tasks: List<OptimizationTask>,
        blockedModules: Set<String>,
        cooledModuleTaskTypes: Set<Pair<String, String>>,
    ): List<OptimizationTask> = tasks.filter {
        it.module !in blockedModules && (it.module to it.taskType) !in cooledModuleTaskTypes
    }

    internal fun selectRotationCandidate(
        discovered: List<OptimizationTask>,
        attemptedTaskIds: Set<String>,
        attemptedModules: Set<String>,
    ): OptimizationTask? = discovered.firstOrNull {
        it.taskId !in attemptedTaskIds && it.module !in attemptedModules
    }

    internal fun renderDiagnosesMarkdown(diagnoses: List<TargetDiagnosis>): String = buildString {
        appendLine("### Stagnation Diagnoses & Target Rotations")
        for (d in diagnoses) {
            appendLine("- **${d.taskId}** (`${d.module}`): ${d.reason}")
            appendLine("  - stagnantChecks=`${d.stagnantChecks}`, smellSwap=`${d.smellSwapDetected}`, turns=`${d.turnsUsed}`, cycles=`${d.baselineCycles}->${d.lastCycles}`, high=`${d.baselineHighSmells}->${d.lastHighSmells}`, total=`${d.baselineTotalSmells}->${d.lastTotalSmells}`")
            if (d.topSmells.isNotEmpty()) {
                appendLine("  - topSmells: ${d.topSmells.joinToString("; ")}")
            }
            appendLine("  - recommendation: ${d.recommendation}")
        }
    }.trim()

    private fun fetchOpenPrBranches(
        targetRepo: RepoRef,
        writeGuard: WriteGuard,
        gate: OutboundGate,
        appTokenProvider: GitHubAppTokenProvider?,
    ): Set<String> = runCatching {
        val port = GitHubRestForkPrPort(
            writeGuard = writeGuard,
            gate = gate,
            readTokenProvider = appTokenProvider?.let { p -> { p.tokenForRead() } },
        )
        port.listOpenPullRequests(targetRepo, limit = 30).map { it.headRef }.toSet()
    }.getOrDefault(emptySet())

    private fun commitPushAndOpenPr(
        worktreeDir: Path,
        targetRepo: RepoRef,
        task: OptimizationTask,
        result: OptimizationRunResult,
        baseline: ArcadeRepoSnapshot,
        appTokenProvider: GitHubAppTokenProvider?,
        goal: OptimizerGoal = OptimizerGoal.ARCADE,
    ): String {
        val token = appTokenProvider?.tokenForForkPr(targetRepo)
            ?: System.getenv(GitHubRestForkPrPort.FORK_PR_TOKEN_ENV)?.takeIf { it.isNotBlank() }
            ?: System.getenv("GITHUB_TOKEN")?.takeIf { it.isNotBlank() }
            ?: error("Missing GitHub App credentials or OSM_GITHUB_FORK_PR_TOKEN to push PR")

        runGit(worktreeDir, listOf("config", "user.name", "aikit-oss-maintainer[bot]"))
        runGit(worktreeDir, listOf("config", "user.email", "aikit-oss-maintainer[bot]@users.noreply.github.com"))
        runGit(worktreeDir, listOf("add", "-A"))
        runGit(worktreeDir, listOf("commit", "-m", task.prTitle))

        val authRemote = "https://x-access-token:$token@github.com/${targetRepo.fullName}.git"
        runGit(
            worktreeDir,
            listOf(
                "-c",
                "http.https://github.com/.extraheader=",
                "push",
                "--force-with-lease",
                authRemote,
                "HEAD:refs/heads/${task.branchName}",
            ),
        )

        val after = result.finalSnapshot ?: baseline
        val prBody = buildString {
            appendLine("## Why")
            when (goal) {
                OptimizerGoal.PERFORMANCE -> {
                    appendLine("Autonomously optimizes JVM/Kotlin hot-path performance in `${task.module}`: ${task.description}.")
                    appendLine()
                    appendLine("- **Optimization summary:** ${result.summary}")
                }
                OptimizerGoal.JAVA_MODERNIZE -> {
                    appendLine("Autonomously modernizes Java/JVM concurrency, codecs, and JDK APIs in `${task.module}`: ${task.description}.")
                    appendLine()
                    appendLine("- **Modernization summary:** ${result.summary}")
                }
                OptimizerGoal.ARCADE -> {
                    appendLine("Autonomously resolves ARCADE Level-2 finding in `${task.module}`: ${task.description}.")
                }
            }
            if (goal == OptimizerGoal.PERFORMANCE && result.perfProof != null) {
                val p = result.perfProof
                appendLine()
                appendLine("## Performance Proof (Before vs After)")
                appendLine("| Metric | Before (`main`) | After (PR) | Delta |")
                appendLine("|---|---:|---:|---:|")
                appendLine("| Target Package Hotspots | `${p.targetHotspotsBefore}` | `${p.targetHotspotsAfter}` | `${p.targetHotspotsAfter - p.targetHotspotsBefore}` |")
                appendLine("| Target Package ROI Score | `${p.targetRoiBefore}` | `${p.targetRoiAfter}` | `${p.targetRoiAfter - p.targetRoiBefore}` |")
                appendLine("| Module Hotspots | `${p.moduleHotspotsBefore}` | `${p.moduleHotspotsAfter}` | `${p.moduleHotspotsAfter - p.moduleHotspotsBefore}` |")
                appendLine("| Module ROI Score | `${p.moduleRoiBefore}` | `${p.moduleRoiAfter}` | `${p.moduleRoiAfter - p.moduleRoiBefore}` |")
                val allCats = (p.targetByCategoryBefore.keys + p.targetByCategoryAfter.keys).toSortedSet()
                if (allCats.isNotEmpty()) {
                    val catLine = allCats.joinToString(", ") { cat ->
                        val b = p.targetByCategoryBefore[cat] ?: 0
                        val a = p.targetByCategoryAfter[cat] ?: 0
                        "`$cat`: `$b -> $a`"
                    }
                    appendLine("- **Category Breakdown (target package):** $catLine")
                }
                if (p.benchLines.isNotEmpty()) {
                    appendLine("- **Measured Benchmark Output (`[PERF_BENCH]`):**")
                    p.benchLines.forEach { appendLine("  - `$it`") }
                } else {
                    appendLine("- **Benchmark Output:** deterministic hotspot-scanner + Maven test proof only (no `[PERF_BENCH]` stdout emitted).")
                }
            }
            if (goal == OptimizerGoal.JAVA_MODERNIZE && result.javaModernProof != null) {
                val j = result.javaModernProof
                appendLine()
                appendLine("## Java Modernization Proof (Before vs After)")
                if (j.repoJavaBaseline.isNotBlank()) {
                    appendLine("- **Detected Repo JDK Baseline:** `${j.repoJavaBaseline}`")
                }
                appendLine("| Metric | Before (`main`) | After (PR) | Delta |")
                appendLine("|---|---:|---:|---:|")
                appendLine("| Target Package Signals | `${j.targetSignalsBefore}` | `${j.targetSignalsAfter}` | `${j.targetSignalsAfter - j.targetSignalsBefore}` |")
                appendLine("| Target Package ROI Score | `${j.targetRoiBefore}` | `${j.targetRoiAfter}` | `${j.targetRoiAfter - j.targetRoiBefore}` |")
                appendLine("| Module Signals | `${j.moduleSignalsBefore}` | `${j.moduleSignalsAfter}` | `${j.moduleSignalsAfter - j.moduleSignalsBefore}` |")
                appendLine("| Module ROI Score | `${j.moduleRoiBefore}` | `${j.moduleRoiAfter}` | `${j.moduleRoiAfter - j.moduleRoiBefore}` |")
                val allCats = (j.targetByCategoryBefore.keys + j.targetByCategoryAfter.keys).toSortedSet()
                if (allCats.isNotEmpty()) {
                    val catLine = allCats.joinToString(", ") { cat ->
                        val b = j.targetByCategoryBefore[cat] ?: 0
                        val a = j.targetByCategoryAfter[cat] ?: 0
                        "`$cat`: `$b -> $a`"
                    }
                    appendLine("- **Category Breakdown (target package):** $catLine")
                }
                if (j.benchLines.isNotEmpty()) {
                    appendLine("- **Measured Benchmark Output (`[JAVA_BENCH]`):**")
                    j.benchLines.forEach { appendLine("  - `$it`") }
                } else {
                    appendLine("- **Verification Output:** deterministic modernization-scanner + Maven test proof only (no `[JAVA_BENCH]` stdout emitted).")
                }
            }
            appendLine()
            appendLine("## Architectural Impact (Measured ARCADE 2-Level FQN)")
            appendLine("| Metric | Before (`main`) | After (PR) | Delta |")
            appendLine("|---|---:|---:|---:|")
            appendLine("| Spec Conformance Errors | `${baseline.specErrors}` | `${after.specErrors}` | `${after.specErrors - baseline.specErrors}` |")
            appendLine("| Level-2 Dependency Cycles | `${baseline.totalCycles}` | `${after.totalCycles}` | `${after.totalCycles - baseline.totalCycles}` |")
            appendLine("| Level-2 High Smells | `${baseline.totalHighSmells}` | `${after.totalHighSmells}` | `${after.totalHighSmells - baseline.totalHighSmells}` |")
            appendLine("| Level-2 Total Smells | `${baseline.totalSmells}` | `${after.totalSmells}` | `${after.totalSmells - baseline.totalSmells}` |")
            appendLine()
            appendLine("## Source Compatibility & Verification")
            appendLine("- **Goal Lane:** `${goal.cliName}`")
            appendLine("- **Compatibility:** ${result.compatibilityNotes}")
            appendLine("- **Diff size:** `${result.diffStats.changedFiles.size}` file(s), `+${result.diffStats.addedLines}/-${result.diffStats.deletedLines}` lines")
            appendLine("- **Local Hard Gate:** `mvn -B -ntp -pl ${task.module} test spotless:check` **PASS** + downstream `-pl ${task.module} -amd test-compile` **PASS** + `scripts/arcade_check.py --levels both` **PASS** (zero per-module regression)")
            appendLine("- **Agent Harness:** `OssMaintainerArcadeOptimizer` (`${result.metric.instructionVersion}`, `${result.metric.model}`, `${result.metric.turnsUsed}` turns)")
        }

        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
        val uri = URI.create("${GitHubRestReadPort.DEFAULT_BASE_URL}/repos/${targetRepo.owner}/${targetRepo.name}/pulls")
        val payload = mapper.writeValueAsString(
            mapOf(
                "title" to task.prTitle,
                "head" to task.branchName,
                "base" to "main",
                "body" to Redactor.redact(prBody),
                "draft" to false,
            ),
        )
        val req = HttpRequest.newBuilder(uri)
            .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "application/vnd.github+json")
            .header("Content-Type", "application/json")
            .header("X-GitHub-Api-Version", GitHubRestReadPort.API_VERSION)
            .header("User-Agent", GitHubRestReadPort.USER_AGENT)
            .header("Authorization", "Bearer $token")
            .build()
        val resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (resp.statusCode() !in 200..299) {
            error("GitHub PR creation returned HTTP ${resp.statusCode()}: ${Redactor.excerpt(resp.body(), 200)}")
        }
        return mapper.readTree(resp.body()).path("html_url").asString("")
    }

    internal fun resolveEffectiveCacheAndCompaction(
        options: OptimizerCliOptions,
        configRoot: Path = Path.of("."),
        env: (String) -> String? = System::getenv,
        baseSettings: OssMaintainerSettings = OssMaintainerSettings.fromEnv(env),
    ): Pair<PromptCachingSettings, ContextCompactionPolicy> {
        val maintainerPath = MaintainerConfig.configPath(configRoot, options.targetRepo.name)
        val registryPath = configRoot.resolve("registry.yaml")
        val (yamlCaching, yamlCompaction) = when {
            Files.isRegularFile(maintainerPath) -> {
                val cfg = MaintainerConfig.load(maintainerPath)
                cfg.promptCaching to cfg.contextCompaction
            }
            Files.isRegularFile(registryPath) -> {
                val reg = PairRegistry.load(registryPath)
                reg.promptCaching to reg.contextCompaction
            }
            else -> baseSettings.promptCaching to baseSettings.contextCompaction
        }

        val resolvedCaching = yamlCaching.withEnvOverrides(env).requireValid()
        var resolvedCompaction = yamlCompaction.withEnvOverrides(env)
        if (env("OSM_NO_AUTO_COMPACT")?.trim()?.lowercase() in setOf("true", "1", "yes", "on")) {
            resolvedCompaction = resolvedCompaction.copy(enabled = false)
        }
        if (options.explicitCompactionEnabled) {
            resolvedCompaction = resolvedCompaction.copy(enabled = options.compactionEnabled)
        }
        if (options.explicitCompactMaxChars) {
            resolvedCompaction = resolvedCompaction.copy(maxHistoryChars = options.compactMaxChars)
        }
        if (options.explicitCompactKeepRecent) {
            resolvedCompaction = resolvedCompaction.copy(keepRecentTurns = options.compactKeepRecent)
        }
        resolvedCompaction.requireValid()

        return resolvedCaching to ContextCompactionPolicy.fromSettings(resolvedCompaction)
    }

    private fun runGit(dir: Path, args: List<String>): String {
        val pb = ProcessBuilder(listOf("git") + args)
        pb.directory(dir.toFile())
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().readText()
        if (!proc.waitFor(60, TimeUnit.SECONDS) || proc.exitValue() != 0) {
            error("git ${args.firstOrNull()} failed: ${Redactor.excerpt(out, 240)}")
        }
        return out
    }
}
