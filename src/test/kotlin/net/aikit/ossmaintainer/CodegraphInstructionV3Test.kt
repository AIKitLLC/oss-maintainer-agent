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

import net.aikit.ossmaintainer.harness.HarnessRunMetric
import net.aikit.ossmaintainer.harness.InstructionRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

class CodegraphInstructionV3Test {

    @Test
    fun `v3 instructions expose codegraph tools and keep the v3 version`() {
        val profile = InstructionRegistry.loadInstructionProfile(Path.of("instructions/arcade-optimizer/v3.md"))
        assertEquals("v3.0-arcade-kotlin-codegraph", profile.version)
        assertTrue(profile.content.contains("graph_blast_radius"))
        assertTrue(profile.content.contains("graph_lookup"))
        assertTrue(profile.content.contains("semantic_search"))
        assertTrue(profile.content.contains("Turn 1 mandatory"))
    }

    @Test
    fun `codegraphCalls metric field round-trips through jsonl and defaults to zero for legacy rows`() {
        val metric = HarnessRunMetric(
            runId = "r1",
            timestamp = "2026-12-14T21:00:00Z",
            instructionVersion = "v3.0-arcade-kotlin-codegraph",
            model = "google-gemini-free/gemini-3.5-flash",
            targetRepo = "AIKitLLC/embabel-agent",
            module = "embabel-agent-mcp",
            taskId = "smell-mcpserver-concern-overload",
            taskType = "high_smell",
            baseSha = "abc123",
            turnsUsed = 12,
            llmCalls = 12,
            compileFailures = 0,
            spotlessFailures = 0,
            cyclesBefore = 3,
            cyclesAfter = 3,
            smellsBefore = 115,
            smellsAfter = 114,
            highSmellsBefore = 60,
            highSmellsAfter = 59,
            outcome = HarnessRunMetric.OUTCOME_PR_OPENED,
            codegraphCalls = 3,
        )
        val line = InstructionRegistry.serializeMetricLine(metric)
        assertTrue(line.contains("\"codegraphCalls\":3"))
        val parsed = InstructionRegistry.parseMetricsJsonl(line).single()
        assertEquals(3, parsed.codegraphCalls)
        assertEquals(0, parsed.copy(codegraphCalls = 0).codegraphCalls)
    }
}
