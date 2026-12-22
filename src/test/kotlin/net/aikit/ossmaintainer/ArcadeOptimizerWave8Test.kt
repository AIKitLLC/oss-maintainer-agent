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

import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.harness.ArcadeCodeOptimizerAgent
import net.aikit.ossmaintainer.harness.ArcadeModuleMetrics
import net.aikit.ossmaintainer.harness.ArcadeOptimizerMain
import net.aikit.ossmaintainer.harness.ArcadeRepoSnapshot
import net.aikit.ossmaintainer.harness.ArcadeSmellEntry
import net.aikit.ossmaintainer.harness.CodingWorkspaceTools
import net.aikit.ossmaintainer.harness.InstructionProfile
import net.aikit.ossmaintainer.harness.OptimizationRunRequest
import net.aikit.ossmaintainer.harness.OptimizationTask
import net.aikit.ossmaintainer.llm.FreeLlmPort
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmCompletionResponse
import net.aikit.ossmaintainer.vitals.AgentFrameworkVitals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class ArcadeOptimizerWave8Test {

    @Test
    fun `inspectPackageEntities counts top-level and nested entities and warns on scattered subpackage and parent-child edges`(@TempDir tempDir: Path) {
        val mod = "mod-a"
        val srcRoot = tempDir.resolve("$mod/src/main/kotlin/com/example/platform")
        val consumerRoot = tempDir.resolve("$mod/src/main/kotlin/com/example/consumer")
        val metaInf = tempDir.resolve("$mod/src/main/resources/META-INF/spring")
        Files.createDirectories(srcRoot)
        Files.createDirectories(consumerRoot)
        Files.createDirectories(metaInf)

        Files.writeString(
            srcRoot.resolve("PlatformAutoConfig.kt"),
            """
            package com.example.platform

            // class IgnoredCommentClass
            class PlatformAutoConfig {
                class NestedProps
                object NestedDefaults
                val doc = "class IgnoredStringClass"
            }
            """.trimIndent() + "\n",
        )
        Files.writeString(
            srcRoot.resolve("HelperA.kt"),
            """
            package com.example.platform

            class HelperA
            """.trimIndent() + "\n",
        )
        Files.writeString(
            srcRoot.resolve("HelperB.kt"),
            """
            package com.example.platform

            class HelperB
            """.trimIndent() + "\n",
        )
        Files.writeString(
            srcRoot.resolve("Coordinator.kt"),
            """
            package com.example.platform

            import com.example.consumer.ConsumerService

            class Coordinator(val helper: HelperA, val svc: ConsumerService)
            """.trimIndent() + "\n",
        )
        Files.writeString(
            consumerRoot.resolve("ConsumerService.kt"),
            """
            package com.example.consumer

            import com.example.platform.PlatformAutoConfig

            class ConsumerService(val cfg: PlatformAutoConfig)
            """.trimIndent() + "\n",
        )
        Files.writeString(
            metaInf.resolve("org.springframework.boot.autoconfigure.AutoConfiguration.imports"),
            "com.example.platform.PlatformAutoConfig\n",
        )

        val tools = CodingWorkspaceTools(repoRoot = tempDir, allowedModulePrefix = mod)

        // Risky move: <3 entities, parent->child edge, AND SPI class warning
        val risky = tools.inspectPackageEntities(
            pkgName = "com.example.platform",
            proposedSubpackage = "com.example.platform.sub",
            filesToMove = listOf("HelperA.kt", "PlatformAutoConfig.kt"),
        )
        assertTrue(risky.ok, risky.output)
        assertTrue(risky.output.contains("topLevel=4, nested=2"), risky.output)
        assertTrue(risky.output.contains("outgoing (1): com.example.consumer"), risky.output)
        assertTrue(risky.output.contains("incoming (1): com.example.consumer"), risky.output)
        assertTrue(risky.output.contains("Scattered Parasitic Functionality risk"), risky.output)
        assertTrue(risky.output.contains("only 2 top-level entities (<3)"), risky.output)
        assertTrue(risky.output.contains("Parent->Child dependency"), risky.output)
        assertTrue(risky.output.contains("SPI contract"), risky.output)

        // Cohesive 3-entity move without parent->child back-edge
        Files.writeString(srcRoot.resolve("Leaf1.kt"), "package com.example.platform\nclass Leaf1\n")
        Files.writeString(srcRoot.resolve("Leaf2.kt"), "package com.example.platform\nclass Leaf2\n")
        Files.writeString(srcRoot.resolve("Leaf3.kt"), "package com.example.platform\nclass Leaf3\n")
        val clean = tools.inspectPackageEntities(
            pkgName = "com.example.platform",
            proposedSubpackage = "com.example.platform.leaves",
            filesToMove = listOf("Leaf1", "Leaf2", "Leaf3"),
        )
        assertTrue(clean.ok, clean.output)
        assertTrue(clean.output.contains("Projected `com.example.platform.leaves` top-level entities: 3"), clean.output)
        assertFalse(clean.output.contains("Scattered Parasitic Functionality"), clean.output)
        assertFalse(clean.output.contains("Parent->Child"), clean.output)
        assertFalse(clean.output.contains("SPI contract"), clean.output)
    }

    @Test
    fun `runArcadeCheck always emits compact non-truncated delta with top 5 smells by severity`(@TempDir tempDir: Path) {
        val mod = "embabel-agent-api"
        val baselineSmells = (1..20).map { i ->
            ArcadeSmellEntry(
                smellType = if (i <= 2) "Dependency Cycle" else if (i <= 6) "Concern Overload" else "Scattered Parasitic Functionality",
                severity = when {
                    i <= 6 -> "high"
                    i <= 14 -> "medium"
                    else -> "low"
                },
                affectedComponents = listOf("com.example.pkg$i", "com.example.extra$i", "com.example.c$i", "com.example.d$i", "com.example.e$i"),
                description = "Desc $i",
            )
        }
        val afterSmells = baselineSmells.drop(1) // 1 cycle eliminated
        val baseline = ArcadeRepoSnapshot(0, 0, 0, listOf(ArcadeModuleMetrics(mod, 50, baselineSmells)))
        val after = ArcadeRepoSnapshot(0, 0, 0, listOf(ArcadeModuleMetrics(mod, 50, afterSmells)))

        val tools = CodingWorkspaceTools(
            repoRoot = tempDir,
            allowedModulePrefix = mod,
            arcadeSnapshotRunner = { after },
        )
        val (res, snap) = tools.runArcadeCheck(baseline, mod)
        assertTrue(res.ok, res.output)
        assertNotNull(snap)
        assertTrue(res.output.length < 2_000, "Compact summary must stay well under truncation cap, got ${res.output.length}")
        assertTrue(res.output.contains("cycles=2->1 (-1)"), res.output)
        assertTrue(res.output.contains("high=6->5 (-1)"), res.output)
        assertTrue(res.output.contains("med=8->8 (0)"), res.output)
        assertTrue(res.output.contains("total=20->19 (-1)"), res.output)
        assertTrue(res.output.contains("Top 5 smells (+14 omitted):"), res.output)
        // Top smells must start with high-severity entries, not low
        val topSection = res.output.substringAfter("Top 5 smells")
        assertTrue(topSection.contains("[high]"), topSection)
        assertFalse(topSection.contains("[low]"), topSection)
        assertTrue(topSection.contains("+1 more"), topSection)
    }

    @Test
    fun `stagnation smell-swap loop resets worktree hard, records TargetDiagnosis, and requests rotation`(@TempDir tempDir: Path) {
        initTempGitRepo(tempDir)
        val mod = "mod-a"
        val trackedFile = tempDir.resolve("$mod/src/main/kotlin/com/example/A.kt")
        Files.createDirectories(trackedFile.parent)
        Files.writeString(trackedFile, "package com.example\nclass A\n")
        git(tempDir, "add", "-A")
        git(tempDir, "commit", "-m", "initial")

        val baseSmells = listOf(
            ArcadeSmellEntry("Concern Overload", "high", listOf("com.example"), "overload"),
            ArcadeSmellEntry("Hub-Like Dependency", "medium", listOf("com.example"), "hub"),
        )
        val baseline = ArcadeRepoSnapshot(0, 0, 0, listOf(ArcadeModuleMetrics(mod, 10, baseSmells)))

        // Sequence oscillates between Concern Overload and Scattered Parasitic Functionality with same total=2
        val snapSwap = ArcadeRepoSnapshot(
            0,
            0,
            0,
            listOf(
                ArcadeModuleMetrics(
                    mod,
                    10,
                    listOf(
                        ArcadeSmellEntry("Scattered Parasitic Functionality", "high", listOf("com.example.sub"), "scattered"),
                        ArcadeSmellEntry("Hub-Like Dependency", "medium", listOf("com.example"), "hub"),
                    ),
                ),
            ),
        )
        val snapshots = ArrayDeque(listOf(baseline, snapSwap, baseline))

        var turnCall = 0
        val fakeLlm = object : FreeLlmPort {
            override val providerName: String = "fake"
            override val modelName: String = "fake-model"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
                turnCall++
                val json = if (turnCall == 1) {
                    """{"thought":"edit and check","actions":[{"tool":"edit_file","args":{"path":"$mod/src/main/kotlin/com/example/A.kt","search":"class A","replace":"class A(val x: Int = 1)"}},{"tool":"create_file","args":{"path":"$mod/src/main/kotlin/com/example/sub/Helper.kt","content":"// Apache License, Version 2.0\npackage com.example.sub\nclass Helper\n"}},{"tool":"run_arcade","args":{}}]}"""
                } else {
                    """{"thought":"recheck arcade","actions":[{"tool":"run_arcade","args":{}}]}"""
                }
                return LlmCompletionResponse(text = json, provider = "fake", model = "fake-model")
            }
        }

        val clock = Clock.fixed(Instant.parse("2026-12-22T01:00:00Z"), ZoneOffset.UTC)
        val agent = ArcadeCodeOptimizerAgent(
            llm = fakeLlm,
            reflectorLlm = object : FreeLlmPort {
                override val providerName: String = "fake"
                override val modelName: String = "fake-model"
                override fun complete(request: LlmCompletionRequest): LlmCompletionResponse =
                    LlmCompletionResponse(text = """{"rule":"","category":"none"}""", provider = "fake", model = "fake-model")
            },
            killSwitch = KillSwitch(OssMaintainerSettings(dryRun = true)),
            clock = clock,
            arcadeSnapshotRunner = { snapshots.removeFirstOrNull() ?: baseline },
        )

        val task = OptimizationTask(
            taskId = "smell-mod-a",
            taskType = "high_smell",
            module = mod,
            targetPackages = listOf("com.example"),
            description = "Fix Concern Overload",
            branchName = "auto/arcade-smell-mod-a",
            prTitle = "refactor: fix Concern Overload",
            edgeSummary = "com.example",
        )
        val res = agent.optimize(
            OptimizationRunRequest(
                targetRepoSlug = "AIKitLLC/embabel-agent",
                worktreeDir = tempDir,
                baseSha = "0123456789abcdef",
                task = task,
                baselineSnapshot = baseline,
                instructionProfile = InstructionProfile("v2.0", "sys"),
                maxTurns = 20,
                maxStagnantAttempts = 3,
            ),
        )

        assertFalse(res.passedHardGate)
        assertTrue(res.shouldRotateTarget, "Expected immediate target rotation on stagnation")
        assertEquals(3, res.metric.turnsUsed, "Must stop early at turn 3 instead of exhausting maxTurns=20")
        assertEquals("stagnation_smell_swap", res.metric.failureCategory)
        assertNotNull(res.diagnosis)
        val d = res.diagnosis!!
        assertEquals(3, d.stagnantChecks)
        assertTrue(d.smellSwapDetected)
        assertTrue(d.topSmells.isNotEmpty())
        assertTrue(d.recommendation.contains("inspect_package_entities"))
        // Worktree must be cleanly reset (no modified tracked file, no untracked Helper.kt)
        assertTrue(res.diffStats.changedFiles.isEmpty(), "Expected clean worktree after reset, got ${res.diffStats.changedFiles}")
        assertEquals("package com.example\nclass A\n", Files.readString(trackedFile))
        assertFalse(Files.exists(tempDir.resolve("$mod/src/main/kotlin/com/example/sub/Helper.kt")))

        // Verify target rotation helper & markdown renderer
        val task2 = task.copy(taskId = "smell-mod-b", module = "mod-b")
        val taskSameMod = task.copy(taskId = "smell-mod-a-2", module = "mod-a")
        val next = ArcadeOptimizerMain.selectRotationCandidate(
            discovered = listOf(task, taskSameMod, task2),
            attemptedTaskIds = setOf(task.taskId),
            attemptedModules = setOf(task.module),
        )
        assertEquals("smell-mod-b", next?.taskId)
        assertNull(
            ArcadeOptimizerMain.selectRotationCandidate(
                discovered = listOf(task, taskSameMod),
                attemptedTaskIds = setOf(task.taskId),
                attemptedModules = setOf(task.module),
            ),
        )
        val md = ArcadeOptimizerMain.renderDiagnosesMarkdown(listOf(d))
        assertTrue(md.contains("### Stagnation Diagnoses & Target Rotations"), md)
        assertTrue(md.contains("smell-mod-a"), md)
        assertTrue(md.contains("smellSwap=`true`"), md)
    }

    @Test
    fun `PR template includes all 20 canonical vitals V01 through V20`() {
        val template = Files.readString(Path.of(".github/PULL_REQUEST_TEMPLATE.md"))
        assertTrue(template.contains("20-Vital Before → After Summary"))
        for (def in AgentFrameworkVitals.DEFINITIONS) {
            assertTrue(template.contains("`${def.id}`"), "Missing vital ${def.id} in PULL_REQUEST_TEMPLATE.md")
        }
    }

    private fun initTempGitRepo(dir: Path) {
        git(dir, "init")
        git(dir, "config", "user.email", "test@example.com")
        git(dir, "config", "user.name", "Test")
    }

    private fun git(dir: Path, vararg args: String) {
        val p = ProcessBuilder(listOf("git") + args)
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(0, p.waitFor(), "git ${args.joinToString(" ")} failed:\n$out")
    }
}
