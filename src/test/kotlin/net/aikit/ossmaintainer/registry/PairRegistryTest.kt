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
import java.nio.file.Files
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
            "adk-java" to Triple("jvm-java", "google/adk-java", "AIKitLLC/adk-java"),
            "cloudflare-agents" to Triple("typescript", "cloudflare/agents", "AIKitLLC/agents"),
            "wayflow" to Triple("python", "oracle/wayflow", "AIKitLLC/wayflow"),
            "agent-spec" to Triple("python", "oracle/agent-spec", "AIKitLLC/agent-spec"),
            "openbot" to Triple("typescript", "openbot-hub/openbot", "AIKitLLC/openbot"),
        )
        val expectedMaintainerRepos = mapOf(
            "embabel-agent" to "AIKitLLC/oss-maintainer-agent",
            "spring-ai" to "AIKitLLC/spring-ai-maintainer-agent",
            "adk-java" to "AIKitLLC/adk-java-maintainer-agent",
            "cloudflare-agents" to "AIKitLLC/cloudflare-agents-maintainer",
            "wayflow" to "AIKitLLC/wayflow-maintainer-agent",
            "agent-spec" to "AIKitLLC/agent-spec-maintainer",
            "openbot" to "AIKitLLC/openbot-maintainer",
        )
        expectedPairs.forEach { (id, spec) ->
            val (lang, upstream, fork) = spec
            val pair = registry.pairById(id)
            assertEquals(lang, pair.language)
            assertEquals(upstream, pair.upstreamRepo)
            assertEquals(fork, pair.forkRepo)
            assertEquals(expectedMaintainerRepos.getValue(id), pair.maintainerRepo)
            assertEquals("main", pair.upstreamDefaultBranch)
            assertEquals("main", pair.forkDefaultBranch)
            assertEquals("maintainers/$id/maintainer.yaml", pair.maintainerConfig)
            assertEquals("triage-state/$id/runtime-manifest.json", pair.runtimeManifest)
            assertEquals("triage-state/$id/benchmarks/codegraph-receipt.json", pair.codegraphReceipt)
            assertEquals("triage-state/$id/metrics.jsonl", pair.statePaths.metrics)
            assertEquals("triage-state/$id/lessons.json", pair.statePaths.lessons)
            assertEquals("triage-state/$id/xref-index.json", pair.statePaths.xrefIndex)
            assertEquals("triage-state/$id/benchmarks", pair.statePaths.benchmarksDir)
            assertTrue(
                Files.isRegularFile(Path.of(pair.maintainerConfig)),
                "Expected maintainer config to exist on disk: ${pair.maintainerConfig}",
            )
            assertTrue(
                pair.customGates.isNotEmpty() && pair.customGates.all { PairRegistry.CUSTOM_GATE_REGEX.matches(it) },
                "Expected valid GATE-CUSTOM-* IDs for $id, got ${pair.customGates}",
            )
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
    fun `enforces all 12 vital gates, extended gates, rul-codegraph mcp, and self-dogfood policy`() {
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

        assertEquals("GATE-RUL-CODEGRAPH", gates.rulCodegraph.id)
        assertEquals("codegraph-receipt.json", gates.rulCodegraph.receiptFile)
        assertEquals(2, gates.rulCodegraph.minCodegraphCalls)
        assertTrue(gates.rulCodegraph.mandatoryTurn1BlastRadius)
        assertTrue(gates.rulCodegraph.passRequired)

        assertEquals("GATE-DOGFOOD-SELFHOST", gates.dogfoodSelfhost.id)
        assertTrue(gates.dogfoodSelfhost.passRequired)

        assertEquals("GATE-SELF-REBUILD-RERUN", gates.selfRebuildRerun.id)
        assertTrue(gates.selfRebuildRerun.rerunAfterPatch)
        assertTrue(gates.selfRebuildRerun.rollbackOnGateFailure)
        assertTrue(gates.selfRebuildRerun.passRequired)

        assertEquals(12, gates.allGateIds().size)
        assertEquals(PairRegistry.EXPECTED_ALL_VITAL_GATE_IDS, gates.allGateIds().toSet())

        assertEquals("GATE-PUBLIC-API-COMPAT", registry.extendedGates.publicApiCompat.id)
        assertTrue(registry.extendedGates.publicApiCompat.blocking)
        assertEquals("GATE-SUPPLYCHAIN-HYGIENE", registry.extendedGates.supplychainHygiene.id)
        assertTrue(registry.extendedGates.supplychainHygiene.blocking)
        assertEquals("GATE-CUSTOM-", registry.extendedGates.customGatePrefix)

        assertEquals("~/.local/bin/rulite-mcp", registry.rulCodegraphMcp.binaryPath)
        assertEquals("scripts/build-rulite-mcp.sh", registry.rulCodegraphMcp.bootstrapScript)
        assertTrue(registry.rulCodegraphMcp.mandatoryTurn1BlastRadius)
        assertEquals(2, registry.rulCodegraphMcp.minCodegraphCalls)

        assertTrue(registry.selfDogfoodPolicy.autoDetectDrift)
        assertTrue(registry.selfDogfoodPolicy.autoBuildNewRuntime)
        assertTrue(registry.selfDogfoodPolicy.autoRerunOnNewBuild)
        assertEquals(3, registry.selfDogfoodPolicy.maxGenerations)
        assertTrue(registry.selfDogfoodPolicy.rollbackOnGateFailure)

        val studioMcp = registry.studioMcp
        assertEquals("https://studio-api.ai-kit.net", studioMcp.studioOrigin)
        assertEquals("/mcp/v2", studioMcp.mcpV2Endpoint)
        assertEquals("/mcp/v2/read", studioMcp.mcpV2ReadEndpoint)
        assertEquals("/oauth/cloud/start", studioMcp.oauthCloudStartPath)
        assertEquals("/oauth/cloud/poll", studioMcp.oauthCloudPollPath)
        assertTrue(studioMcp.nonFriction1ClickOauth)
        assertTrue(studioMcp.mandatoryOrgProjectScope)
        assertEquals("oss-maintainer-mcp", studioMcp.inboundServerName)
        assertEquals("triage-state/studio-mcp-registration.json", studioMcp.registrationReceipt)
        assertEquals(
            listOf(
                "osm.list_pairs",
                "osm.detect_drift",
                "osm.run_dogfood_selfcheck",
                "osm.self_rebuild_rerun",
                "osm.cross_compare",
                "osm.query_lessons",
            ),
            studioMcp.exposedTools,
        )

        val llm = registry.llmProvider
        assertEquals("deepseek", llm.provider)
        assertEquals("https://api.deepseek.com/v1", llm.baseUrl)
        assertEquals("deepseek-flash", llm.defaultModel)
        assertEquals(listOf("deepseek-flash"), llm.modelChain)
        assertTrue(llm.apiKeyEnvs.containsAll(listOf("DEEPSEEK_API_KEY")))
        assertEquals("OSM_DEEPSEEK_MODELS", llm.modelsEnv)
        assertEquals(262_144, llm.maxOutputTokens)
        assertTrue(llm.omitJsonObjectResponseFormat)

        assertTrue(registry.promptCaching.enabled)
        assertEquals("in_memory", registry.promptCaching.promptCacheRetention)
        assertEquals("osm", registry.promptCaching.promptCacheKeyPrefix)

        assertTrue(registry.contextCompaction.enabled)
        assertEquals(240_000, registry.contextCompaction.maxHistoryChars)
        assertEquals(4, registry.contextCompaction.keepRecentTurns)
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
    fun `rejects weakened merge policy, dogfood policy, studio mcp policy, llm provider, custom gate prefixes, and closed issue target`() {
        val base = loadRepoRegistry()

        assertTrue(
            base.copy(mergePolicy = base.mergePolicy.copy(allowCronSchedule = true))
                .validate().any { it.contains("allow_cron_schedule") },
        )
        assertTrue(
            base.copy(mergePolicy = base.mergePolicy.copy(upstreamAutomation = true))
                .validate().any { it.contains("upstream_automation") },
        )
        assertTrue(
            base.copy(
                mergePolicy = base.mergePolicy.copy(
                    forkInternalAutoMerge = base.mergePolicy.forkInternalAutoMerge.copy(requiredVitalGatesPassRate = 0.8),
                ),
            ).validate().any { it.contains("required_vital_gates_pass_rate") },
        )
        assertTrue(
            base.copy(selfDogfoodPolicy = base.selfDogfoodPolicy.copy(rollbackOnGateFailure = false))
                .validate().any { it.contains("rollback_on_gate_failure") },
        )
        assertTrue(
            base.copy(rulCodegraphMcp = base.rulCodegraphMcp.copy(mandatoryTurn1BlastRadius = false))
                .validate().any { it.contains("mandatory_turn1_blast_radius") },
        )
        assertTrue(
            base.copy(studioMcp = base.studioMcp.copy(studioOrigin = "http://studio-api.ai-kit.net"))
                .validate().any { it.contains("studio_origin") },
        )
        assertTrue(
            base.copy(studioMcp = base.studioMcp.copy(nonFriction1ClickOauth = false))
                .validate().any { it.contains("non_friction_1click_oauth") },
        )
        assertTrue(
            base.copy(studioMcp = base.studioMcp.copy(mandatoryOrgProjectScope = false))
                .validate().any { it.contains("mandatory_org_project_scope") },
        )
        assertTrue(
            base.copy(studioMcp = base.studioMcp.copy(exposedTools = listOf("osm.list_pairs")))
                .validate().any { it.contains("exposed_tools") },
        )
        assertTrue(
            base.copy(llmProvider = base.llmProvider.copy(omitJsonObjectResponseFormat = false))
                .validate().any { it.contains("omit_json_object_response_format") },
        )
        assertTrue(
            base.copy(llmProvider = base.llmProvider.copy(apiKeyEnvs = listOf("OTHER_KEY")))
                .validate().any { it.contains("api_key_envs") },
        )
        assertTrue(
            base.copy(
                pairs = base.pairs.map { pair ->
                    if (pair.id == "openbot") pair.copy(customGates = listOf("BAD-GATE-ID")) else pair
                },
            ).validate().any { it.contains("custom_gates") },
        )
        assertTrue(
            base.copy(
                pairs = base.pairs.map { pair ->
                    if (pair.id == "spring-ai") pair.copy(maintainerRepo = "not-a-valid-slug") else pair
                },
            ).validate().any { it.contains("maintainer_repo") },
        )

        val overlapSpringAi = base.copy(
            pairs = base.pairs.map { pair ->
                if (pair.id == "spring-ai") pair.copy(targetIssues = listOf(7661, 7510)) else pair
            },
        )
        assertThrows(IllegalArgumentException::class.java) { overlapSpringAi.requireValid() }

        assertTrue(
            base.copy(promptCaching = base.promptCaching.copy(promptCacheRetention = "1h"))
                .validate().any { it.contains("prompt_caching.prompt_cache_retention") },
        )
        assertTrue(
            base.copy(promptCaching = base.promptCaching.copy(promptCacheKeyPrefix = "bad prefix!"))
                .validate().any { it.contains("prompt_caching.prompt_cache_key_prefix") },
        )
        assertTrue(
            base.copy(contextCompaction = base.contextCompaction.copy(maxHistoryChars = 64))
                .validate().any { it.contains("context_compaction.max_history_chars") },
        )
        assertTrue(
            base.copy(contextCompaction = base.contextCompaction.copy(keepRecentTurns = 0))
                .validate().any { it.contains("context_compaction.keep_recent_turns") },
        )
    }
}
