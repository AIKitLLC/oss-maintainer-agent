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
package net.aikit.ossmaintainer.registry

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

class PairRegistryTest {

    private fun loadRepoRegistry(): PairRegistry =
        PairRegistry.load(Path.of("registry.yaml"))

    @Test
    fun `loads real registry yaml with all 7 verified pairs and valid structure`() {
        val registry = loadRepoRegistry()

        assertEquals("1.0", registry.schemaVersion)
        assertEquals(listOf("WHY", "SKY", "Goals", "Rules", "Gates", "Arch", "Sec"), registry.sevenAxes)
        assertTrue(registry.validate().isEmpty(), registry.validate().joinToString("\n"))
        assertEquals(7, registry.pairs.size)

        val expectedPairs = mapOf(
            "embabel-agent" to Triple("jvm-kotlin", "embabel/embabel-agent", "AIKitLLC/embabel-agent"),
            "spring-ai" to Triple("jvm-java", "spring-projects/spring-ai", "AIKitLLC/spring-ai"),
            "adk-java" to Triple("jvm-java", "google/adk-java", "tuannx/adk-java"),
            "cloudflare-agents" to Triple("typescript", "cloudflare/agents", "tuannx/agents"),
            "wayflow" to Triple("python", "oracle/wayflow", "tuannx/wayflow"),
            "agent-spec" to Triple("python", "oracle/agent-spec", "tuannx/agent-spec"),
            "openbot" to Triple("typescript", "openbot-hub/openbot", "arcade-agent/openbot"),
        )
        expectedPairs.forEach { (id, spec) ->
            val (lang, upstream, fork) = spec
            val pair = registry.pairById(id)
            assertEquals(lang, pair.language)
            assertEquals(upstream, pair.upstreamRepo)
            assertEquals(fork, pair.forkRepo)
            assertEquals("main", pair.upstreamDefaultBranch)
            assertEquals("main", pair.forkDefaultBranch)
            assertEquals("triage-state/$id/metrics.jsonl", pair.statePaths.metrics)
            assertEquals("triage-state/$id/lessons.json", pair.statePaths.lessons)
            assertEquals("triage-state/$id/xref-index.json", pair.statePaths.xrefIndex)
            assertEquals("triage-state/$id/benchmarks", pair.statePaths.benchmarksDir)
        }

        assertTrue(registry.pairById("embabel-agent").referencePair)
        assertEquals(1, registry.pairs.count { it.referencePair })
    }

    @Test
    fun `configures spring-ai open target 7661 and excludes closed 7510`() {
        val registry = loadRepoRegistry()
        val springAi = registry.pairById("spring-ai")

        assertEquals(listOf(7661), springAi.targetIssues)
        assertEquals(1, springAi.excludedClosedIssues.size)
        val excluded = springAi.excludedClosedIssues.single()
        assertEquals(7510, excluded.number)
        assertEquals("closed", excluded.state)
        assertTrue(excluded.title.contains("SessionMemoryAdvisor"))
    }

    @Test
    fun `routes guild channels and language adapters with cross-framework bridging`() {
        val registry = loadRepoRegistry()

        assertEquals(
            setOf("embabel-agent", "spring-ai", "adk-java"),
            registry.pairsForGuild(PairRegistry.EXPECTED_GUILD_JVM_CROSS).map { it.id }.toSet(),
        )
        assertEquals(
            setOf("cloudflare-agents", "wayflow", "agent-spec", "openbot"),
            registry.pairsForGuild(PairRegistry.EXPECTED_GUILD_TS_PY_CROSS).map { it.id }.toSet(),
        )
        assertEquals(2, registry.guildChannels.size)
        assertTrue(registry.guildChannels.all { it.includesCrossFrameworkLessons && "ALL" in it.languageTags })

        assertEquals("kotlin", registry.languageAdapters.getValue("jvm-kotlin").arcadeLanguage)
        assertEquals("java", registry.languageAdapters.getValue("jvm-java").arcadeLanguage)
        assertEquals("typescript", registry.languageAdapters.getValue("typescript").arcadeLanguage)
        assertEquals("python", registry.languageAdapters.getValue("python").arcadeLanguage)
        registry.languageAdapters.values.forEach { adapter ->
            assertEquals(setOf("L1", "L2"), adapter.arcadeLevels.keys)
            assertTrue(adapter.buildTestCmd.isNotBlank())
            assertTrue(adapter.lintFormatCmd.isNotBlank())
        }

        // Repo-native overrides apply cleanly while adapter defaults remain intact
        assertEquals("bun test", registry.effectiveBuildTestCmd(registry.pairById("openbot")))
        assertEquals("bun x biome check .", registry.effectiveLintFormatCmd(registry.pairById("openbot")))
        assertEquals("pnpm test", registry.languageAdapters.getValue("typescript").buildTestCmd)
        assertEquals("pytest", registry.effectiveBuildTestCmd(registry.pairById("wayflow")))
    }

    @Test
    fun `enforces all 6 vital gates and 4 defect invariants`() {
        val registry = loadRepoRegistry()
        val gates = registry.vitalGates

        assertEquals("GATE-BUILD-TEST", gates.buildTest.id)
        assertTrue(gates.buildTest.passRequired)
        assertEquals("GATE-LINT-FORMAT", gates.lintFormat.id)
        assertTrue(gates.lintFormat.passRequired)
        assertEquals("GATE-ARCADE-L1-L2", gates.arcadeL1L2.id)
        assertEquals(0, gates.arcadeL1L2.maxNewCycles)
        assertEquals(0, gates.arcadeL1L2.maxNewHighSmells)
        assertEquals(0.0, gates.arcadeL1L2.minBalancedArchitectureScoreDelta)
        assertEquals("GATE-ARCADE-ATTEST", gates.arcadeAttest.id)
        assertEquals("decision-record.json", gates.arcadeAttest.decisionRecord)
        assertEquals(listOf("pass"), gates.arcadeAttest.allowedVerdicts)
        assertEquals("GATE-REDTEAM-DOCTRINE", gates.redteamDoctrine.id)
        assertEquals(0, gates.redteamDoctrine.unresolvedSymbols)
        assertEquals(0, gates.redteamDoctrine.secretsFound)
        assertEquals(0, gates.redteamDoctrine.unmappedClaims)
        assertEquals(0, gates.redteamDoctrine.newSmells)

        assertEquals(
            setOf(
                "GATE-DEFECT-PERSISTENCE-SYMMETRY",
                "GATE-DEFECT-MULTIPASS-GUARD",
                "GATE-DEFECT-EXCEPTION-CONTRACT",
                "GATE-DEFECT-OBSERVABILITY-TRAJECTORY",
            ),
            gates.defectInvariants.values.map { it.id }.toSet(),
        )
        assertEquals(9, gates.allGateIds().size)
    }

    @Test
    fun `enforces merge policy for fork auto-merge, upstream tuannx approval, and zero cron`() {
        val registry = loadRepoRegistry()
        val policy = registry.mergePolicy

        assertFalse(policy.upstreamAutomation)
        assertEquals("tuannx", policy.upstreamApprover)
        assertEquals(listOf("workflow_dispatch"), policy.workflowTriggers)
        assertFalse(policy.allowCronSchedule)
        assertTrue(policy.forkInternalAutoMerge.enabled)
        assertEquals("fork_only", policy.forkInternalAutoMerge.targetScope)
        assertEquals(1.0, policy.forkInternalAutoMerge.requiredVitalGatesPassRate)
        assertEquals(listOf("auto/arcade-*", "auto/fix-*"), policy.forkInternalAutoMerge.allowedBranchPatterns)

        // Allowed ONLY on registered fork + auto/arcade-* or auto/fix-* + 100% Vital Gates pass
        assertTrue(registry.canAutoMergeOnFork("AIKitLLC/embabel-agent", "auto/arcade-cycle-1", 1.0))
        assertTrue(registry.canAutoMergeOnFork("AIKitLLC/spring-ai", "auto/fix-issue-7661", 1.0))

        // Blocked on upstream repos even with 100% gates & auto/* branch
        assertFalse(registry.canAutoMergeOnFork("embabel/embabel-agent", "auto/arcade-cycle-1", 1.0))
        assertFalse(registry.canAutoMergeOnFork("spring-projects/spring-ai", "auto/fix-issue-7661", 1.0))

        // Blocked when any Vital Gate fails (< 1.0)
        assertFalse(registry.canAutoMergeOnFork("AIKitLLC/embabel-agent", "auto/arcade-cycle-1", 0.99))
        assertFalse(registry.canAutoMergeOnFork("AIKitLLC/embabel-agent", "auto/arcade-cycle-1", Double.NaN))

        // Blocked on non-auto branches and empty suffixes
        assertFalse(registry.canAutoMergeOnFork("AIKitLLC/embabel-agent", "fix/issue-123-bug", 1.0))
        assertFalse(registry.canAutoMergeOnFork("AIKitLLC/embabel-agent", "sync/upstream-2026-12-20", 1.0))
        assertFalse(registry.canAutoMergeOnFork("AIKitLLC/embabel-agent", "auto/arcade-", 1.0))

        // Blocked on unknown repos
        assertFalse(registry.canAutoMergeOnFork("other/repo", "auto/arcade-cycle-1", 1.0))
    }

    @Test
    fun `rejects weakened merge policy, cron schedules, and closed issue listed as target`() {
        val base = loadRepoRegistry()

        val cronEnabled = base.copy(
            mergePolicy = base.mergePolicy.copy(allowCronSchedule = true),
        )
        assertTrue(cronEnabled.validate().any { it.contains("allow_cron_schedule") })

        val upstreamAuto = base.copy(
            mergePolicy = base.mergePolicy.copy(upstreamAutomation = true),
        )
        assertTrue(upstreamAuto.validate().any { it.contains("upstream_automation") })

        val partialPassRate = base.copy(
            mergePolicy = base.mergePolicy.copy(
                forkInternalAutoMerge = base.mergePolicy.forkInternalAutoMerge.copy(requiredVitalGatesPassRate = 0.8),
            ),
        )
        assertTrue(partialPassRate.validate().any { it.contains("required_vital_gates_pass_rate") })

        val overlapSpringAi = base.copy(
            pairs = base.pairs.map { pair ->
                if (pair.id == "spring-ai") pair.copy(targetIssues = listOf(7661, 7510)) else pair
            },
        )
        assertThrows(IllegalArgumentException::class.java) { overlapSpringAi.requireValid() }
    }
}
