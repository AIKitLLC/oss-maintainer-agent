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

import net.aikit.ossmaintainer.harness.ArcadeRepoSnapshot
import net.aikit.ossmaintainer.harness.InstructionProfile
import net.aikit.ossmaintainer.harness.OptimizationRunRequest
import net.aikit.ossmaintainer.harness.OptimizationTask
import net.aikit.ossmaintainer.harness.OptimizerCliOptions
import net.aikit.ossmaintainer.harness.optimizerLlmBudget
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

class OptimizerMaxTurnsTest {
    private fun request(maxTurns: Int) = OptimizationRunRequest(
        targetRepoSlug = "AIKitLLC/embabel-agent",
        worktreeDir = Path.of("/tmp/osm-test"),
        baseSha = "abc123",
        task = OptimizationTask(
            taskId = "t1",
            taskType = "high_smell",
            module = "embabel-agent-api",
            targetPackages = listOf("com.example"),
            description = "test task",
            branchName = "auto/arcade-test",
            prTitle = "test",
            edgeSummary = "",
        ),
        baselineSnapshot = ArcadeRepoSnapshot(0, 0, 0, emptyList()),
        instructionProfile = InstructionProfile("v3.0-arcade-kotlin-codegraph", "test"),
        maxTurns = maxTurns,
    )

    @Test
    fun `max turns allows 100 and rejects 101`() {
        assertEquals(100, request(100).maxTurns)
        assertThrows(IllegalArgumentException::class.java) { request(101) }
    }

    @Test
    fun `cli parses 100 turns and caps larger values at 100`() {
        val at100 = OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo", "--max-turns=100"), env = { null })
        assertEquals(100, at100.maxTurns)
        val capped = OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo", "--max-turns=150"), env = { null })
        assertEquals(100, capped.maxTurns)
    }

    @Test
    fun `v3 instructions document the 100 turn budget and codegraph line numbers`() {
        val content = java.nio.file.Files.readString(Path.of("instructions/arcade-optimizer/v3.md"))
        assertTrue(content.contains("Turns 6-100"))
        assertTrue(content.contains("Codegraph 0.2.0"))
        assertTrue(content.contains("path:line"))
    }

    @Test
    fun `llm budget covers the full 100-turn times 2-task run and stays within the hard cap`() {
        assertEquals(220, optimizerLlmBudget(maxTurns = 100, maxTasks = 2))
        assertEquals(120, optimizerLlmBudget(maxTurns = 100, maxTasks = 1))
        assertEquals(300, optimizerLlmBudget(maxTurns = 100, maxTasks = 9))
    }

    @Test
    fun `cli parses exclude-task-ids for distributed issue-layer claiming`() {
        val opts = OptimizerCliOptions.parse(
            arrayOf("--target-dir=/tmp/repo", "--exclude-task-ids=task-a, task-b ,"),
            env = { null },
        )
        assertEquals(setOf("task-a", "task-b"), opts.excludeTaskIds)
    }

    @Test
    fun `ignore-cooldown flag and env are parsed and default off`() {
        val viaFlag = OptimizerCliOptions.parse(
            arrayOf("--target-dir=.", "--ignore-cooldown"),
            env = { null },
        )
        assertTrue(viaFlag.ignoreCooldown)
        val viaEnv = OptimizerCliOptions.parse(
            arrayOf("--target-dir=."),
            env = { if (it == "OSM_OPTIMIZE_IGNORE_COOLDOWN") "true" else null },
        )
        assertTrue(viaEnv.ignoreCooldown)
        assertFalse(OptimizerCliOptions.parse(arrayOf("--target-dir=."), env = { null }).ignoreCooldown)
    }
}
