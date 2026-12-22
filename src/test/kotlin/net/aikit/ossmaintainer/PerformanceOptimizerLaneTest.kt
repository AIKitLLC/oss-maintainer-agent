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
package net.aikit.ossmaintainer

import net.aikit.ossmaintainer.harness.ArcadeModuleMetrics
import net.aikit.ossmaintainer.harness.ArcadeRepoSnapshot
import net.aikit.ossmaintainer.harness.ArcadeSmellEntry
import net.aikit.ossmaintainer.harness.ArcadeTaskDiscovery
import net.aikit.ossmaintainer.harness.CodingWorkspaceTools
import net.aikit.ossmaintainer.harness.OptimizerCliOptions
import net.aikit.ossmaintainer.harness.OptimizerGoal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path

class PerformanceOptimizerLaneTest {
    private val mapper: JsonMapper = JsonMapper.builder().build()

    @Test
    fun `OptimizerCliOptions parses goal flag and env and auto-resolves default instructions`() {
        val defaultOpts = OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo")) { null }
        assertEquals(OptimizerGoal.ARCADE, defaultOpts.goal)
        assertEquals(Path.of("instructions/arcade-optimizer/v2.md"), defaultOpts.instructionsPath)

        val perfCli = OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo", "--goal=performance")) { null }
        assertEquals(OptimizerGoal.PERFORMANCE, perfCli.goal)
        assertEquals(Path.of("instructions/performance-optimizer/v1.md"), perfCli.instructionsPath)

        val perfEnv = OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo")) { k ->
            if (k == "OSM_OPTIMIZE_GOAL") "perf" else null
        }
        assertEquals(OptimizerGoal.PERFORMANCE, perfEnv.goal)
        assertEquals(Path.of("instructions/performance-optimizer/v1.md"), perfEnv.instructionsPath)

        val customInstr = OptimizerCliOptions.parse(
            arrayOf("--target-dir=/tmp/repo", "--goal=performance", "--instructions=custom/perf.md"),
        ) { null }
        assertEquals(OptimizerGoal.PERFORMANCE, customInstr.goal)
        assertEquals(Path.of("custom/perf.md"), customInstr.instructionsPath)

        assertThrows(IllegalArgumentException::class.java) {
            OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo", "--goal=unknown")) { null }
        }
    }

    @Test
    fun `performance-optimizer v1 instructions have 1-to-1 tool and argument-key parity with ArcadeCodeOptimizerAgent`() {
        val perfInstr = Files.readString(Path.of("instructions/performance-optimizer/v1.md"))
        assertTrue(
            perfInstr.contains("v1.0-performance-kotlin-batched"),
            "performance-optimizer/v1.md must declare version v1.0-performance-kotlin-batched",
        )
        val agentText = Files.readString(
            Path.of("src/main/kotlin/net/aikit/ossmaintainer/harness/ArcadeCodeOptimizerAgent.kt"),
        )

        val schemaSection = perfInstr.substringAfter("### Tool Argument Schemas").substringBefore("\n## ")
        val schemaLineRegex = Regex("""(?m)^-\s+`([a-z_]+)`:\s+`(\{.*?\})`""")
        val promptSchemas = linkedMapOf<String, Set<String>>()
        for (match in schemaLineRegex.findAll(schemaSection)) {
            val toolName = match.groupValues[1]
            val json = mapper.readTree(match.groupValues[2])
            promptSchemas[toolName] = buildSet {
                for (name in json.propertyNames()) add(name)
            }
        }
        assertTrue(promptSchemas.size >= 17, "Expected >=17 tools in performance-optimizer/v1.md, found ${promptSchemas.size}")

        val executeBody = agentText.substringAfter("private fun executeTool(").substringBefore("private data class HardGateOutcome")
        val dispatcherTools = Regex("""(?m)^\s+"([a-z_]+)"\s*->""")
            .findAll(executeBody)
            .map { it.groupValues[1] }
            .toMutableSet()
        dispatcherTools += "finish"

        assertEquals(
            dispatcherTools,
            promptSchemas.keys,
            "1:1 tool parity mismatch between performance-optimizer/v1.md and ArcadeCodeOptimizerAgent",
        )

        for ((toolName, expectedKeys) in promptSchemas) {
            if (expectedKeys.isEmpty()) continue
            val handlerSource = if (toolName == "finish") {
                agentText.substringAfter("""if (toolName == "finish")""").substringBefore("val toolOutcome = executeTool(")
            } else {
                executeBody.substringAfter("\"$toolName\" ->").substringBefore("\n        \"")
            }
            for (key in expectedKeys) {
                assertTrue(
                    handlerSource.contains("""args.path("$key")"""),
                    "Tool '$toolName' declares argument '$key' in performance-optimizer/v1.md, but handler does not read args.path(\"$key\")",
                )
            }
        }
    }

    @Test
    fun `scanModulePerformanceHotspots and discoverPerformanceTasks detect hot paths and respect cross-lane locks`(
        @TempDir tmp: Path,
    ) {
        val pkgDir = tmp.resolve("mod-alpha/src/main/kotlin/com/example/hot")
        Files.createDirectories(pkgDir)
        Files.writeString(
            pkgDir.resolve("HotService.kt"),
            """
            package com.example.hot

            class HotService {
                fun parse(input: String, items: List<String>): String {
                    val re = Regex("[a-z]+")
                    val mapper = ObjectMapper()
                    val first = items.filter { it.isNotEmpty() }.map { it.trim() }.firstOrNull()
                    val props = HotService::class.declaredMemberProperties
                    var out = ""
                    for (item in items) {
                        out += item
                    }
                    return re.find(input)?.value.orEmpty() + first.orEmpty() + props.size + mapper.toString() + out
                }
            }
            """.trimIndent(),
        )

        val summary = ArcadeTaskDiscovery.scanModulePerformanceHotspots(tmp, "mod-alpha")
        assertTrue(summary.totalCount >= 4, "Expected >=4 hotspot hits, got ${summary.totalCount}: ${summary.countsByCategory}")
        assertTrue((summary.countsByCategory["regex_recompilation"] ?: 0) >= 1)
        assertTrue((summary.countsByCategory["mapper_allocation"] ?: 0) >= 1)
        assertTrue((summary.countsByCategory["chained_collection_alloc"] ?: 0) >= 1)
        assertTrue((summary.countsByCategory["reflection_hotpath"] ?: 0) >= 1)

        // Verify hoisted companion object constants are NOT flagged as hotspots
        val cleanDir = tmp.resolve("mod-clean/src/main/kotlin/com/example/clean")
        Files.createDirectories(cleanDir)
        Files.writeString(
            cleanDir.resolve("CleanService.kt"),
            """
            package com.example.clean

            class CleanService {
                companion object {
                    private val RE = Regex("[a-z]+")
                    private val MAPPER = ObjectMapper()
                }
                fun parse(input: String): String = RE.find(input)?.value.orEmpty() + MAPPER.toString()
            }
            """.trimIndent(),
        )
        val cleanSummary = ArcadeTaskDiscovery.scanModulePerformanceHotspots(tmp, "mod-clean")
        assertEquals(0, cleanSummary.totalCount, "Hoisted companion constants must not be flagged: ${cleanSummary.entries}")

        val snap = ArcadeRepoSnapshot(
            specErrors = 0,
            specWarnings = 0,
            unmappedEntities = 0,
            modules = listOf(
                ArcadeModuleMetrics(module = "mod-alpha", numEntities = 12, smells = emptyList()),
            ),
        )

        val discovered = ArcadeTaskDiscovery.discoverPerformanceTasks(
            repoDir = tmp,
            snapshot = snap,
            openBranches = emptySet(),
            cooldownTaskIds = emptySet(),
        )
        assertEquals(1, discovered.size)
        val task = discovered.first()
        assertEquals("performance", task.taskType)
        assertEquals("mod-alpha", task.module)
        assertTrue(task.branchName.startsWith("auto/perf-mod-alpha-"), "Unexpected branch: ${task.branchName}")
        assertTrue(task.targetPackages.contains("com.example.hot"))

        // Cooldown excludes the task
        val afterCooldown = ArcadeTaskDiscovery.discoverPerformanceTasks(
            repoDir = tmp,
            snapshot = snap,
            openBranches = emptySet(),
            cooldownTaskIds = setOf(task.taskId),
        )
        assertTrue(afterCooldown.isEmpty(), "Cooldown should exclude task ${task.taskId}")

        // Open branch excludes the task
        val afterOpenBranch = ArcadeTaskDiscovery.discoverPerformanceTasks(
            repoDir = tmp,
            snapshot = snap,
            openBranches = setOf(task.branchName),
            cooldownTaskIds = emptySet(),
        )
        assertTrue(afterOpenBranch.isEmpty(), "Open branch ${task.branchName} should exclude task")
    }

    @Test
    fun `isArcadeZeroRegression passes unchanged snapshots and blocks any architectural regression`() {
        val base = ArcadeRepoSnapshot(
            specErrors = 0,
            specWarnings = 0,
            unmappedEntities = 0,
            modules = listOf(
                ArcadeModuleMetrics(
                    module = "mod-a",
                    numEntities = 20,
                    smells = listOf(
                        ArcadeSmellEntry("Hub-like Dependency", "medium", listOf("com.ex.a"), "hub"),
                    ),
                ),
            ),
        )
        assertTrue(CodingWorkspaceTools.isArcadeZeroRegression(base, base))
        assertFalse(CodingWorkspaceTools.isStrictArcadeImprovement(base, base))

        val regressedSmell = base.copy(
            modules = listOf(
                base.modules.first().copy(
                    smells = base.modules.first().smells + ArcadeSmellEntry("Cyclic Dependency", "high", listOf("com.ex.a"), "cycle"),
                ),
            ),
        )
        assertFalse(CodingWorkspaceTools.isArcadeZeroRegression(base, regressedSmell))

        val regressedSpec = base.copy(specErrors = 1)
        assertFalse(CodingWorkspaceTools.isArcadeZeroRegression(base, regressedSpec))

        val regressedUnmapped = base.copy(unmappedEntities = 1)
        assertFalse(CodingWorkspaceTools.isArcadeZeroRegression(base, regressedUnmapped))
    }

    @Test
    fun `performance-optimizer workflow reuses stack securely and arcade-speed-loop recognizes auto perf branches`() {
        val perfWf = Files.readString(Path.of(".github/workflows/performance-optimizer.yml"))
        assertTrue(perfWf.contains("""cron: "37 * * * *""""), "Expected staggered hourly cron :37")
        assertTrue(perfWf.contains("--goal=performance"), "Expected --goal=performance")
        assertTrue(perfWf.contains("instructions/performance-optimizer/v1.md"), "Expected performance-optimizer/v1.md")
        assertTrue(perfWf.contains("group: performance-optimizer-"), "Expected independent concurrency group")
        assertTrue(perfWf.contains("aether.transport.http.retryHandler.count=6"), "Expected Maven 3.9 retry guard")

        // 100% 40-char SHA-pinned uses:
        val usesRegex = Regex("""(?m)^\s*-?\s*uses:\s*([^\s#]+)""")
        val unpinned = usesRegex.findAll(perfWf)
            .map { it.groupValues[1] }
            .filter { !it.startsWith("./") && !Regex("""@[0-9a-f]{40}$""").containsMatchIn(it) }
            .toList()
        assertTrue(unpinned.isEmpty(), "Unpinned actions in performance-optimizer.yml: $unpinned")

        // Zero secrets.* inside if: expressions
        val badSecretIf = Regex("""(?m)^\s*if:.*\bsecrets\.""").findAll(perfWf).toList()
        assertTrue(badSecretIf.isEmpty(), "Found forbidden secrets.* inside if: in performance-optimizer.yml")

        // Speed loop must review, auto-merge, and speed-dispatch auto/perf- branches alongside auto/arcade- and auto/fix-
        val speedLoopWf = Files.readString(Path.of(".github/workflows/arcade-speed-loop.yml"))
        assertTrue(speedLoopWf.contains("""startswith("auto/perf-")"""), "Speed loop precheck must include auto/perf-")
        assertTrue(
            speedLoopWf.contains("--auto-merge-branch-prefixes=auto/arcade-,auto/fix-,auto/perf-"),
            "Speed loop auto-merge prefixes must include auto/perf-",
        )
        assertTrue(
            speedLoopWf.contains("--dispatch-performance-optimizer"),
            "Speed loop must fast-dispatch performance-optimizer lane after merging an auto/perf-* PR",
        )

        // Zero deprecated Node 20 actions/cache@v4 pins across workflows
        val staleCacheWorkflows = Files.list(Path.of(".github/workflows")).use { s ->
            s.filter { it.toString().endsWith(".yml") }
                .filter { Files.readString(it).contains("actions/cache@0057852bfaa89a56745cba8c7296529d2fc39830") }
                .map { it.fileName.toString() }
                .toList()
        }
        assertTrue(
            staleCacheWorkflows.isEmpty(),
            "Found deprecated Node 20 actions/cache@v4 pins in: $staleCacheWorkflows",
        )
    }
}
