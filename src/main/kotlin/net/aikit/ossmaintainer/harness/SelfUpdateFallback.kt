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

import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.Redactor
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

enum class SelfUpdateAction {
    TRIGGER,
    DRY_RUN,
    SKIP,
}

data class SelfUpdateFallbackDecision(
    val action: SelfUpdateAction,
    val code: String,
    val reason: String,
)

/**
 * Deterministic policy deciding whether an optimizer run that opened 0 target PRs
 * should transition into the self-update flow on [RepoRef.AGENT_REPO] (`AIKitLLC/oss-maintainer-agent`).
 *
 * Safety & anti-loop invariants:
 * - Never triggers when target run already opened >= 1 PR.
 * - Always honors kill switches (`OSM_KILL` / `.osm-kill`).
 * - Never loops when already targeting selfRepo or when `isAlreadySelfFallback == true`.
 * - Respects open self-PR cap (`openSelfPrCount < maxOpenSelfPrs`) to prevent PR spam.
 * - Honors `dryRun` (never opens PRs in dry-run mode).
 * - Owner-only merge invariant is preserved downstream (self-update never auto-merges).
 */
object SelfUpdateFallbackPolicy {

    const val DEFAULT_MAX_OPEN_SELF_PRS = 1

    fun evaluate(
        targetRepo: String,
        targetOpenedPrs: Int,
        selfRepo: String = RepoRef.AGENT_REPO.fullName,
        isAlreadySelfFallback: Boolean = false,
        dryRun: Boolean = false,
        killSwitchEngaged: Boolean = false,
        openSelfPrCount: Int = 0,
        maxOpenSelfPrs: Int = DEFAULT_MAX_OPEN_SELF_PRS,
        targetNoOpReason: String = "",
    ): SelfUpdateFallbackDecision {
        require(targetOpenedPrs >= 0) { "targetOpenedPrs must be >= 0" }
        require(openSelfPrCount >= 0) { "openSelfPrCount must be >= 0" }
        require(maxOpenSelfPrs >= 1) { "maxOpenSelfPrs must be >= 1" }

        if (targetOpenedPrs > 0) {
            return SelfUpdateFallbackDecision(
                action = SelfUpdateAction.SKIP,
                code = "target_updated",
                reason = "Target opened $targetOpenedPrs PR(s); self-update fallback not needed.",
            )
        }
        if (killSwitchEngaged) {
            return SelfUpdateFallbackDecision(
                action = SelfUpdateAction.SKIP,
                code = "kill_switch",
                reason = "Kill switch engaged (OSM_KILL / .osm-kill); skipping self-update fallback.",
            )
        }
        if (isAlreadySelfFallback) {
            return SelfUpdateFallbackDecision(
                action = SelfUpdateAction.SKIP,
                code = "already_self_fallback",
                reason = "Current run is already a self-update fallback; preventing loop.",
            )
        }
        if (targetRepo.trim().equals(selfRepo.trim(), ignoreCase = true)) {
            return SelfUpdateFallbackDecision(
                action = SelfUpdateAction.SKIP,
                code = "already_targeting_self",
                reason = "Target repo is already $selfRepo; preventing self-update loop.",
            )
        }
        if (openSelfPrCount >= maxOpenSelfPrs) {
            return SelfUpdateFallbackDecision(
                action = SelfUpdateAction.SKIP,
                code = "open_self_pr_cap",
                reason = "$openSelfPrCount open self-update PR(s) already exist (cap=$maxOpenSelfPrs); skipping to prevent PR spam.",
            )
        }
        val detail = targetNoOpReason.trim().takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
        if (dryRun) {
            return SelfUpdateFallbackDecision(
                action = SelfUpdateAction.DRY_RUN,
                code = "dry_run",
                reason = "Target opened 0 PRs$detail; dry-run self-check on $selfRepo (no PR opened).",
            )
        }
        return SelfUpdateFallbackDecision(
            action = SelfUpdateAction.TRIGGER,
            code = "target_zero_prs",
            reason = "Target opened 0 PRs$detail; transitioning to self-update flow on $selfRepo.",
        )
    }
}

/**
 * Parses optimizer logs and renders the Issue #91 "Optimizer Run Delta" comment with:
 * - Target repo, opened PR count, and concise no-op/skip reason when 0 PRs opened.
 * - Self-update fallback status, guard reason, and any opened self-update PR URLs.
 * - Accurate Prompt Cache Hit Rate (preferring target log, falling back to self-update log,
 *   or explaining `n/a (0 LLM calls)` instead of bare `unavailable`).
 */
object OptimizerRunDeltaReport {

    private val DISCOVERED_ZERO_REGEX = Regex("""Discovered\s+0\s+eligible\s+([^\n]+)""")
    private val OPENED_PR_REGEX = Regex("""^OPENED PR:\s*(\S+)""", RegexOption.MULTILINE)
    private val CACHE_LINE_REGEX = Regex("""^.*Prompt Cache Hit Rate.*$""", RegexOption.MULTILINE)

    fun extractTargetNoOpReason(logText: String): String {
        if (logText.isBlank()) return ""
        DISCOVERED_ZERO_REGEX.find(logText)?.let { match ->
            return Redactor.excerpt("0 eligible ${match.groupValues[1].trim().removeSuffix(": []")}", 140)
        }
        if (logText.contains("duplicate_pr_skipped")) {
            return "candidate skipped (duplicate open PR)"
        }
        if (logText.contains("FAILED_LLM")) {
            return "task attempted but failed LLM step (FAILED_LLM)"
        }
        if (logText.contains("FAILED_ARCADE")) {
            return "task attempted but failed ARCADE gate (FAILED_ARCADE)"
        }
        if (logText.contains("FAILED_BUILD") || logText.contains("FAILED_TEST")) {
            return "task attempted but failed build/test gate"
        }
        return ""
    }

    fun extractOpenedPrUrls(logText: String): List<String> =
        OPENED_PR_REGEX.findAll(logText)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()

    fun extractPromptCacheLine(primaryLogText: String, selfUpdateLogText: String = ""): String {
        CACHE_LINE_REGEX.find(primaryLogText)?.value?.trim()?.let { return it }
        CACHE_LINE_REGEX.find(selfUpdateLogText)?.value?.trim()?.let { line ->
            return "$line *(self-update fallback)*"
        }
        if (DISCOVERED_ZERO_REGEX.containsMatchIn(primaryLogText) && selfUpdateLogText.isBlank()) {
            return "- **Prompt Cache Hit Rate:** `n/a` *(0 LLM calls — no eligible target tasks)*"
        }
        if (DISCOVERED_ZERO_REGEX.containsMatchIn(primaryLogText) && DISCOVERED_ZERO_REGEX.containsMatchIn(selfUpdateLogText)) {
            return "- **Prompt Cache Hit Rate:** `n/a` *(0 LLM calls — no eligible target or self-update tasks)*"
        }
        return "- **Prompt Cache Hit Rate:** `unavailable`"
    }

    fun renderIssue91Comment(
        runId: String,
        runUrl: String,
        targetRepo: String,
        targetOpenedPrs: Int,
        targetNoOpReason: String = "",
        selfUpdateStatus: String = "not_needed",
        selfUpdateReason: String = "",
        selfOpenedPrUrls: List<String> = emptyList(),
        promptCacheLine: String = "- **Prompt Cache Hit Rate:** `unavailable`",
    ): String = buildString {
        appendLine("### Optimizer Run Delta — run `$runId`")
        appendLine("- **Target Repo:** `$targetRepo` · **Opened PRs:** `$targetOpenedPrs` · [Workflow Run]($runUrl)")
        if (targetOpenedPrs == 0 && targetNoOpReason.isNotBlank()) {
            appendLine("- **Target Note:** ${Redactor.excerpt(targetNoOpReason, 160)}")
        }
        val selfPrSuffix = if (selfOpenedPrUrls.isNotEmpty()) {
            " · **Self PRs:** `${selfOpenedPrUrls.size}` (${selfOpenedPrUrls.joinToString(", ")})"
        } else {
            " · **Self PRs:** `0`"
        }
        val reasonPart = selfUpdateReason.trim().takeIf { it.isNotEmpty() }
            ?.let { " — ${Redactor.excerpt(it, 180)}" }
            .orEmpty()
        appendLine("- **Self-Update Fallback:** `$selfUpdateStatus`$reasonPart$selfPrSuffix")
        appendLine(promptCacheLine.trim())
    }
}

/**
 * CLI bridge for GitHub Actions workflows:
 * - `--mode=decide`: evaluates [SelfUpdateFallbackPolicy] and writes `action`, `code`, `reason`, `target_noop_reason` to `--github-output`.
 * - `--mode=render-report`: writes the upgraded Issue #91 Markdown comment to `--out`.
 */
object SelfUpdateFallbackMain {

    @JvmStatic
    fun main(args: Array<String>) {
        exitProcess(run(args))
    }

    fun run(
        args: Array<String>,
        env: (String) -> String? = System::getenv,
    ): Int {
        val parsed = parseFlags(args)
        val mode = parsed["mode"] ?: "decide"
        return when (mode) {
            "decide" -> runDecide(parsed, env)
            "render-report" -> runRenderReport(parsed)
            else -> {
                System.err.println("Unknown mode: $mode (expected: decide | render-report)")
                2
            }
        }
    }

    private fun runDecide(flags: Map<String, String>, env: (String) -> String?): Int {
        val targetRepo = flags["target-repo"] ?: RepoRef.FORK.fullName
        val selfRepo = flags["self-repo"] ?: RepoRef.AGENT_REPO.fullName
        val targetOpenedPrs = (flags["target-opened-prs"] ?: "0").toIntOrNull() ?: 0
        val isSelfFallback = (flags["is-self-fallback"] ?: "false").equals("true", ignoreCase = true)
        val dryRun = (flags["dry-run"] ?: "false").equals("true", ignoreCase = true)
        val openSelfPrCount = (flags["open-self-prs"] ?: "0").toIntOrNull() ?: 0
        val maxOpenSelfPrs = (flags["max-open-self-prs"] ?: "${SelfUpdateFallbackPolicy.DEFAULT_MAX_OPEN_SELF_PRS}").toIntOrNull()
            ?: SelfUpdateFallbackPolicy.DEFAULT_MAX_OPEN_SELF_PRS
        val logText = readOptionalFile(flags["primary-log"])
        val noOpReason = OptimizerRunDeltaReport.extractTargetNoOpReason(logText)

        val settings = OssMaintainerSettings(
            killSwitchFile = env("OSM_KILL_FILE")?.takeIf { it.isNotBlank() } ?: OssMaintainerSettings().killSwitchFile,
        )
        val killEngaged = KillSwitch(settings = settings, env = env).engaged()

        val decision = SelfUpdateFallbackPolicy.evaluate(
            targetRepo = targetRepo,
            targetOpenedPrs = targetOpenedPrs,
            selfRepo = selfRepo,
            isAlreadySelfFallback = isSelfFallback,
            dryRun = dryRun,
            killSwitchEngaged = killEngaged,
            openSelfPrCount = openSelfPrCount,
            maxOpenSelfPrs = maxOpenSelfPrs,
            targetNoOpReason = noOpReason,
        )

        val outputLines = listOf(
            "action=${decision.action.name.lowercase()}",
            "code=${decision.code}",
            "reason=${decision.reason.replace("\n", " ")}",
            "target_noop_reason=${noOpReason.replace("\n", " ")}",
        )
        flags["github-output"]?.takeIf { it.isNotBlank() }?.let { outPath ->
            val p = Path.of(outPath)
            p.parent?.let { Files.createDirectories(it) }
            val existing = if (Files.exists(p)) Files.readString(p, StandardCharsets.UTF_8) else ""
            Files.writeString(p, existing + outputLines.joinToString("\n") + "\n", StandardCharsets.UTF_8)
        }
        println("SelfUpdateFallback decision: action=${decision.action} code=${decision.code} reason=${decision.reason}")
        return 0
    }

    private fun runRenderReport(flags: Map<String, String>): Int {
        val primaryLog = readOptionalFile(flags["primary-log"])
        val selfLog = readOptionalFile(flags["self-log"])
        val targetOpenedPrs = (flags["target-opened-prs"] ?: "0").toIntOrNull() ?: 0
        val noOpReason = flags["target-noop-reason"]?.takeIf { it.isNotBlank() }
            ?: OptimizerRunDeltaReport.extractTargetNoOpReason(primaryLog)
        val selfPrUrls = OptimizerRunDeltaReport.extractOpenedPrUrls(selfLog)
        val cacheLine = OptimizerRunDeltaReport.extractPromptCacheLine(primaryLog, selfLog)

        val markdown = OptimizerRunDeltaReport.renderIssue91Comment(
            runId = flags["run-id"] ?: "local",
            runUrl = flags["run-url"] ?: "",
            targetRepo = flags["target-repo"] ?: RepoRef.FORK.fullName,
            targetOpenedPrs = targetOpenedPrs,
            targetNoOpReason = noOpReason,
            selfUpdateStatus = flags["self-status"] ?: "skipped",
            selfUpdateReason = flags["self-reason"] ?: "",
            selfOpenedPrUrls = selfPrUrls,
            promptCacheLine = cacheLine,
        )
        val out = flags["out"]
        if (!out.isNullOrBlank()) {
            val p = Path.of(out)
            p.parent?.let { Files.createDirectories(it) }
            Files.writeString(p, markdown, StandardCharsets.UTF_8)
        } else {
            print(markdown)
        }
        return 0
    }

    private fun readOptionalFile(pathStr: String?): String {
        if (pathStr.isNullOrBlank()) return ""
        val p = Path.of(pathStr)
        return if (Files.isRegularFile(p)) Files.readString(p, StandardCharsets.UTF_8) else ""
    }

    private fun parseFlags(args: Array<String>): Map<String, String> {
        val map = mutableMapOf<String, String>()
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            if (arg.startsWith("--")) {
                val eq = arg.indexOf('=')
                if (eq > 2) {
                    map[arg.substring(2, eq)] = arg.substring(eq + 1)
                } else if (i + 1 < args.size && !args[i + 1].startsWith("--")) {
                    map[arg.substring(2)] = args[i + 1]
                    i++
                } else {
                    map[arg.substring(2)] = "true"
                }
            }
            i++
        }
        return map
    }
}
