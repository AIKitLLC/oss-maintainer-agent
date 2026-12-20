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
package net.aikit.ossmaintainer.dogfood

import tools.jackson.databind.json.JsonMapper
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

data class DogfoodCliOptions(
    val repoRoot: Path = Path.of("."),
    val project: String = "all",
    val mode: String = MODE_VALIDATE_CONFIGS,
    val forkDir: Path? = null,
    val dryRun: Boolean = false,
    val forceRebuild: Boolean = false,
    val outputJson: Path? = null,
    val setValues: Map<String, String> = emptyMap(),
    val enabledGates: Set<String> = emptySet(),
    val disabledGates: Set<String> = emptySet(),
    val help: Boolean = false,
) {
    init {
        if (!help) {
            require(mode in VALID_MODES) {
                "Invalid --mode '$mode'. Expected one of $VALID_MODES"
            }
            if (project != "all" && project !in MaintainerConfig.KNOWN_PROJECT_IDS) {
                throw IllegalArgumentException(
                    "Invalid --project '$project'. Expected 'all' or one of ${MaintainerConfig.KNOWN_PROJECT_IDS}",
                )
            }
        }
    }

    fun toOverrides(env: Map<String, String> = System.getenv()): MaintainerConfigOverrides =
        MaintainerConfigOverrides(
            setValues = setValues,
            enabledGates = enabledGates,
            disabledGates = disabledGates,
            forkDirOverride = forkDir,
            env = env,
        )

    companion object {
        const val MODE_VALIDATE_CONFIGS = "validate-configs"

        val VALID_MODES: Set<String> = sortedSetOf(
            SelfRebuildDogfoodOrchestrator.MODE_DETECT_DRIFT,
            SelfRebuildDogfoodOrchestrator.MODE_SELFCHECK,
            SelfRebuildDogfoodOrchestrator.MODE_REBUILD_AND_RERUN,
            MODE_VALIDATE_CONFIGS,
        )

        fun parse(args: Array<String>): DogfoodCliOptions {
            var repoRoot = Path.of(".")
            var project = "all"
            var mode = MODE_VALIDATE_CONFIGS
            var forkDir: Path? = null
            var dryRun = false
            var forceRebuild = false
            var outputJson: Path? = null
            val setValues = linkedMapOf<String, String>()
            val enabledGates = linkedSetOf<String>()
            val disabledGates = linkedSetOf<String>()

            var i = 0
            while (i < args.size) {
                val token = args[i]
                if (token == "--help" || token == "-h") {
                    return DogfoodCliOptions(help = true)
                }
                val (flag, inlineValue) = if ('=' in token) {
                    token.substringBefore('=') to token.substringAfter('=')
                } else {
                    token to null
                }
                fun nextValue(): String {
                    if (inlineValue != null) return inlineValue
                    if (i + 1 >= args.size) {
                        throw IllegalArgumentException("Missing value for flag '$flag'")
                    }
                    i++
                    return args[i]
                }
                fun parseBool(raw: String?): Boolean =
                    if (raw == null) true
                    else when (raw.trim().lowercase()) {
                        "true", "1", "yes" -> true
                        "false", "0", "no" -> false
                        else -> throw IllegalArgumentException("Invalid boolean '$raw' for '$flag'")
                    }

                when (flag) {
                    "--repo-root" -> repoRoot = Path.of(nextValue())
                    "--project" -> project = nextValue()
                    "--mode" -> mode = nextValue()
                    "--fork-dir" -> forkDir = Path.of(nextValue())
                    "--dry-run" -> dryRun = parseBool(inlineValue)
                    "--force-rebuild" -> forceRebuild = parseBool(inlineValue)
                    "--output-json" -> outputJson = Path.of(nextValue())
                    "--set" -> {
                        val assignment = nextValue()
                        require('=' in assignment) {
                            "Invalid --set argument '$assignment'. Expected key=value"
                        }
                        val k = assignment.substringBefore('=').trim()
                        val v = assignment.substringAfter('=').trim()
                        require(k.isNotEmpty()) { "Empty key in --set '$assignment'" }
                        setValues[k] = v
                    }

                    "--enable-gate" -> enabledGates += nextValue().trim()
                    "--disable-gate" -> disabledGates += nextValue().trim()
                    else -> throw IllegalArgumentException("Unknown flag '$flag'")
                }
                i++
            }

            return DogfoodCliOptions(
                repoRoot = repoRoot,
                project = project,
                mode = mode,
                forkDir = forkDir,
                dryRun = dryRun,
                forceRebuild = forceRebuild,
                outputJson = outputJson,
                setValues = setValues,
                enabledGates = enabledGates,
                disabledGates = disabledGates,
            )
        }

        fun usage(): String = """
            Usage: DogfoodMainKt [options]
              --repo-root <dir>          Repository root (default: .)
              --project <id|all>         Target pair ID or 'all' (default: all)
              --mode <mode>              detect-drift | selfcheck | rebuild-and-rerun | validate-configs
              --fork-dir <dir>           Override fork checkout directory
              --dry-run                  Simulate without running mutating commands or writing manifest
              --force-rebuild            Force runtime rebuild regardless of drift state
              --set <key=value>          Override threshold/policy/rul_codegraph setting (repeatable)
              --enable-gate <GATE-*>     Enable a custom gate (repeatable)
              --disable-gate <GATE-*>    Disable a custom gate (repeatable)
              --output-json <path>       Write structured JSON report to path
              --help                     Show this help
        """.trimIndent()
    }
}

object DogfoodCli {
    private val jsonMapper: JsonMapper = JsonMapper.builder().build()

    fun run(
        args: Array<String>,
        orchestrator: SelfRebuildDogfoodOrchestrator = SelfRebuildDogfoodOrchestrator(),
        env: Map<String, String> = System.getenv(),
    ): Int {
        val options = try {
            DogfoodCliOptions.parse(args)
        } catch (ex: IllegalArgumentException) {
            System.err.println("ERROR: ${ex.message}")
            return 2
        }

        if (options.help) {
            println(DogfoodCliOptions.usage())
            return 0
        }

        val overrides = options.toOverrides(env)
        val targets = if (options.project == "all") {
            MaintainerConfig.KNOWN_PROJECT_IDS.sorted()
        } else {
            listOf(options.project)
        }

        if (options.mode == DogfoodCliOptions.MODE_VALIDATE_CONFIGS) {
            val entries = mutableListOf<Map<String, Any?>>()
            var allValid = true
            for (project in targets) {
                val path = MaintainerConfig.configPath(options.repoRoot, project)
                val status = try {
                    val cfg = MaintainerConfig.load(path, overrides = overrides, requireKnownProject = true)
                    println("validate-configs: $project valid=true custom_gates=${cfg.gates.customGates.size} vital=${cfg.gates.vitalRequired.size}")
                    linkedMapOf<String, Any?>(
                        "project" to project,
                        "path" to path.toString(),
                        "valid" to true,
                        "vital_gates_count" to cfg.gates.vitalRequired.size,
                        "custom_gates_count" to cfg.gates.customGates.size,
                        "errors" to emptyList<String>(),
                    )
                } catch (ex: Exception) {
                    allValid = false
                    System.err.println("validate-configs: $project valid=false error=${ex.message}")
                    linkedMapOf<String, Any?>(
                        "project" to project,
                        "path" to path.toString(),
                        "valid" to false,
                        "errors" to listOf(ex.message ?: "validation error"),
                    )
                }
                entries += status
            }
            options.outputJson?.let { out ->
                val payload = linkedMapOf<String, Any?>(
                    "schema_version" to "1.0",
                    "mode" to options.mode,
                    "project" to options.project,
                    "all_valid" to allValid,
                    "results" to entries,
                )
                writeUtf8(out, jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload) + "\n")
            }
            return if (allValid) 0 else 1
        }

        val reports = mutableListOf<DogfoodCycleReport>()
        var allSucceeded = true

        for (project in targets) {
            val config = try {
                MaintainerConfig.loadForProject(options.repoRoot, project, overrides)
            } catch (ex: Exception) {
                System.err.println("ERROR: failed to load maintainer.yaml for '$project': ${ex.message}")
                return 1
            }
            val report = orchestrator.execute(
                config = config,
                mode = options.mode,
                repoRoot = options.repoRoot,
                forkDir = options.forkDir,
                dryRun = options.dryRun,
                forceRebuild = options.forceRebuild,
                overrides = overrides,
            )
            reports += report

            if (options.mode == SelfRebuildDogfoodOrchestrator.MODE_DETECT_DRIFT) {
                println(
                    "detect-drift: $project gen=${report.generationAfter} hasDrift=${report.drift.hasDrift} " +
                        "reason=${report.drift.primaryReason} status=${report.manifestStatus}",
                )
            } else {
                println(
                    "${options.mode}: $project gen=${report.generationBefore}->${report.generationAfter} " +
                        "rebuilt=${report.rebuilt} patchRebuild=${report.patchTriggeredRebuild} " +
                        "rolledBack=${report.rolledBack} codegraph=${report.gateRulCodegraphPassed} " +
                        "selfhost=${report.gateDogfoodSelfhostPassed} rerun=${report.gateSelfRebuildRerunPassed} " +
                        "allBlockingPassed=${report.allBlockingGatesPassed}",
                )
                if (!report.allBlockingGatesPassed) {
                    allSucceeded = false
                }
            }
        }

        options.outputJson?.let { out ->
            val content = if (reports.size == 1 && options.project != "all") {
                orchestrator.renderReportJson(reports.single())
            } else {
                val nodes = reports.map { jsonMapper.readTree(orchestrator.renderReportJson(it)) }
                val payload = linkedMapOf<String, Any?>(
                    "schema_version" to "1.0",
                    "mode" to options.mode,
                    "project" to options.project,
                    "all_succeeded" to allSucceeded,
                    "reports" to nodes,
                )
                jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload) + "\n"
            }
            writeUtf8(out, content)
        }

        return if (allSucceeded) 0 else 1
    }

    private fun writeUtf8(path: Path, content: String) {
        val parent = path.toAbsolutePath().parent
        if (parent != null) {
            Files.createDirectories(parent)
        }
        Files.writeString(path, content, StandardCharsets.UTF_8)
    }
}

fun main(args: Array<String>) {
    exitProcess(DogfoodCli.run(args))
}
