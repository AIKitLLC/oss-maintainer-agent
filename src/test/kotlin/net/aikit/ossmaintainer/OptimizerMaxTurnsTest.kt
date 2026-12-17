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
    fun `max turns allows 50 and rejects 51`() {
        assertEquals(50, request(50).maxTurns)
        assertThrows(IllegalArgumentException::class.java) { request(51) }
    }

    @Test
    fun `cli parses 50 turns and caps larger values at 50`() {
        val at50 = OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo", "--max-turns=50"), env = { null })
        assertEquals(50, at50.maxTurns)
        val capped = OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo", "--max-turns=99"), env = { null })
        assertEquals(50, capped.maxTurns)
    }

    @Test
    fun `v3 instructions document the 50 turn budget and codegraph line numbers`() {
        val content = java.nio.file.Files.readString(Path.of("instructions/arcade-optimizer/v3.md"))
        assertTrue(content.contains("Turns 6-50"))
        assertTrue(content.contains("Codegraph 0.2.0"))
        assertTrue(content.contains("path:line"))
    }

    @Test
    fun `llm budget covers the full 50-turn times 2-task run and stays within the hard cap`() {
        assertEquals(120, optimizerLlmBudget(maxTurns = 50, maxTasks = 2))
        assertEquals(70, optimizerLlmBudget(maxTurns = 50, maxTasks = 1))
        assertEquals(200, optimizerLlmBudget(maxTurns = 50, maxTasks = 9))
    }

    @Test
    fun `cli parses exclude-task-ids for distributed issue-layer claiming`() {
        val opts = OptimizerCliOptions.parse(
            arrayOf("--target-dir=/tmp/repo", "--exclude-task-ids=task-a, task-b ,"),
            env = { null },
        )
        assertEquals(setOf("task-a", "task-b"), opts.excludeTaskIds)
    }
}
