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
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.domain.SyncCheckRequest
import net.aikit.ossmaintainer.domain.UpstreamTriageRequest
import net.aikit.ossmaintainer.github.GitHubRestReadPort
import net.aikit.ossmaintainer.guard.DailyBudgetGuard
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.OutboundGate
import net.aikit.ossmaintainer.llm.FreeLlmProviders
import net.aikit.ossmaintainer.triage.SemanticTriageClassifier
import net.aikit.ossmaintainer.triage.TriageClassificationCache
import net.aikit.ossmaintainer.triage.UpstreamTriageAgent
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock

enum class OutputFormat { MARKDOWN, JSON }

enum class LlmMode { AUTO, OFF }

data class CliOptions(
    val limit: Int = 25,
    val format: OutputFormat = OutputFormat.MARKDOWN,
    val outputPath: Path? = null,
    val skipSync: Boolean = false,
    val llmMode: LlmMode = LlmMode.AUTO,
    val cachePath: Path? = null,
    val maxLlmCallsPerDay: Int = DailyBudgetGuard.DEFAULT_MAX_LLM_CALLS_PER_DAY,
) {
    init {
        require(limit in 1..GitHubRestReadPort.MAX_PAGE_SIZE) {
            "limit must be 1..${GitHubRestReadPort.MAX_PAGE_SIZE}"
        }
        require(maxLlmCallsPerDay in 1..DailyBudgetGuard.HARD_MAX_LLM_CALLS_PER_DAY) {
            "maxLlmCallsPerDay must be 1..${DailyBudgetGuard.HARD_MAX_LLM_CALLS_PER_DAY}"
        }
    }

    companion object {
        fun parse(args: Array<String>): CliOptions {
            var limit = 25
            var format = OutputFormat.MARKDOWN
            var outputPath: Path? = null
            var skipSync = false
            var llmMode = LlmMode.AUTO
            var cachePath: Path? = null
            var maxLlmCallsPerDay = DailyBudgetGuard.DEFAULT_MAX_LLM_CALLS_PER_DAY
            for (arg in args) {
                when {
                    arg.startsWith("--limit=") -> limit = arg.removePrefix("--limit=").toInt()
                    arg.startsWith("--format=") -> format = when (arg.removePrefix("--format=").lowercase()) {
                        "markdown", "md" -> OutputFormat.MARKDOWN
                        "json" -> OutputFormat.JSON
                        else -> throw IllegalArgumentException("Unsupported format: $arg (use markdown or json)")
                    }
                    arg.startsWith("--output=") -> outputPath = Path.of(arg.removePrefix("--output="))
                    arg.startsWith("--llm=") -> llmMode = when (arg.removePrefix("--llm=").lowercase()) {
                        "auto" -> LlmMode.AUTO
                        "off" -> LlmMode.OFF
                        else -> throw IllegalArgumentException("Unsupported llm mode: $arg (use auto or off)")
                    }
                    arg.startsWith("--cache=") -> cachePath = Path.of(arg.removePrefix("--cache="))
                    arg.startsWith("--max-llm-calls=") -> maxLlmCallsPerDay = arg.removePrefix("--max-llm-calls=").toInt()
                    arg == "--skip-sync" -> skipSync = true
                    else -> throw IllegalArgumentException("Unknown argument: $arg")
                }
            }
            return CliOptions(
                limit = limit,
                format = format,
                outputPath = outputPath,
                skipSync = skipSync,
                llmMode = llmMode,
                cachePath = cachePath,
                maxLlmCallsPerDay = maxLlmCallsPerDay,
            )
        }
    }
}

/**
 * Dry-run read-only CLI for CP2 (`ForkSyncAssessed` + `UpstreamTriaged`).
 * Dry-run is always true; no write flag exists.
 */
object OssMaintainerCli {
    @JvmStatic
    fun main(args: Array<String>) {
        val options = CliOptions.parse(args)
        val settings = OssMaintainerSettings(dryRun = true)
        val clock = Clock.systemUTC()
        val killSwitch = KillSwitch(settings)
        val gate = OutboundGate.from(settings, killSwitch, clock)
        val dailyBudget = DailyBudgetGuard(options.maxLlmCallsPerDay, clock)
        val classifier = if (options.llmMode == LlmMode.AUTO) {
            FreeLlmProviders.fromEnv(gate = gate, dailyBudget = dailyBudget)?.let { llm ->
                SemanticTriageClassifier(llm = llm, cache = TriageClassificationCache(options.cachePath))
            }
        } else {
            null
        }
        val agent = UpstreamTriageAgent(
            github = GitHubRestReadPort(clock = clock),
            settings = settings,
            killSwitch = killSwitch,
            clock = clock,
            gate = gate,
            semanticClassifier = classifier,
        )

        val syncLag = if (options.skipSync) null else agent.assessSync(SyncCheckRequest(RepoRef.FORK, RepoRef.UPSTREAM))
        val backlog = agent.readBacklog(UpstreamTriageRequest(RepoRef.UPSTREAM, options.limit))
        val ranking = agent.rank(backlog)

        val rendered = when (options.format) {
            OutputFormat.MARKDOWN -> TriageReportFormatter.toMarkdown(ranking, syncLag)
            OutputFormat.JSON -> TriageReportFormatter.toJson(ranking, syncLag)
        }

        if (options.outputPath != null) {
            options.outputPath.parent?.let { Files.createDirectories(it) }
            Files.writeString(options.outputPath, rendered, StandardCharsets.UTF_8)
            println("Wrote dry-run triage draft to ${options.outputPath.toAbsolutePath()}")
        } else {
            println(rendered)
        }
    }
}
