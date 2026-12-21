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
package net.aikit.ossmaintainer.learning

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

data class CrossLearningCliOptions(
    val repoRoot: Path = Path.of("."),
    val project: String = "all",
    val mode: String = "cross-compare",
    val outputJson: Path? = null,
    val outputMd: Path? = null,
) {
    init {
        require(mode in VALID_MODES) {
            "Invalid --mode '$mode'. Expected one of $VALID_MODES"
        }
        CrossFrameworkLearningEngine.resolveTargetProjects(project)
    }

    companion object {
        val VALID_MODES: Set<String> = sortedSetOf("cross-compare", "validate-state", "evaluate-gates")

        fun parse(args: Array<String>): CrossLearningCliOptions {
            var repoRoot = Path.of(".")
            var project = "all"
            var mode = "cross-compare"
            var outputJson: Path? = null
            var outputMd: Path? = null

            var i = 0
            while (i < args.size) {
                val token = args[i]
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
                when (flag) {
                    "--repo-root" -> repoRoot = Path.of(nextValue())
                    "--project" -> project = nextValue()
                    "--mode" -> mode = nextValue()
                    "--output-json" -> outputJson = Path.of(nextValue())
                    "--output-md" -> outputMd = Path.of(nextValue())
                    else -> throw IllegalArgumentException("Unknown flag '$flag'")
                }
                i++
            }
            return CrossLearningCliOptions(
                repoRoot = repoRoot,
                project = project,
                mode = mode,
                outputJson = outputJson,
                outputMd = outputMd,
            )
        }
    }
}

object CrossLearningCli {
    fun run(args: Array<String>): Int {
        val options = try {
            CrossLearningCliOptions.parse(args)
        } catch (ex: IllegalArgumentException) {
            System.err.println("ERROR: ${ex.message}")
            return 2
        }

        val report = CrossFrameworkLearningEngine.generateReport(
            repoRoot = options.repoRoot,
            projectFilter = options.project,
        )

        val json = CrossFrameworkLearningEngine.renderJson(report)
        val markdown = CrossFrameworkLearningEngine.renderMarkdown(report)

        options.outputJson?.let { writeUtf8(it, json) }
        options.outputMd?.let { writeUtf8(it, markdown) }

        when (options.mode) {
            "validate-state" -> {
                println(
                    "validate-state: project=${options.project} valid=${report.validation.isValid} " +
                        "errors=${report.validation.errors.size} warnings=${report.validation.warnings.size}",
                )
                for (issue in report.validation.issues) {
                    println("  [${issue.severity}] ${issue.code} (${issue.project}/${issue.sourceId}): ${issue.message}")
                }
                return if (report.validation.isValid) 0 else 1
            }

            "evaluate-gates" -> {
                println("evaluate-gates: project=${options.project} pairs=${report.projects.size}")
                for ((project, summary) in report.gateHealthByProject.toSortedMap()) {
                    println(
                        "  $project: runs=${summary.runCount} gates=${summary.passedGateCount}/${summary.totalGateCount} " +
                            "passRate=${summary.vitalGatesPassRate} autoMerge=${summary.forkAutoMergeEligible} " +
                            "ownerApproval=${summary.requiresOwnerApproval}",
                    )
                }
                return if (report.validation.isValid) 0 else 1
            }

            else -> {
                if (options.outputMd == null && options.outputJson == null) {
                    print(markdown)
                } else {
                    println(
                        "cross-compare: project=${options.project} pairs=${report.projects.size} " +
                            "lessons=${report.sharedLessonIndex.size} problems=${report.problemCoverageMatrix.size} " +
                            "valid=${report.validation.isValid}",
                    )
                }
                return if (report.validation.isValid) 0 else 1
            }
        }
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
    exitProcess(CrossLearningCli.run(args))
}
