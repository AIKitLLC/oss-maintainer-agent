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

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

class MaintainerConfigTest {

    @Test
    fun `parses and validates canonical maintainer configs for all 7 registered pairs`() {
        val pairs = listOf(
            PairSpec("embabel-agent", "jvm-kotlin", "JVM", "embabel/embabel-agent", "AIKitLLC/embabel-agent", "EMBABEL_FORK_DIR", "jvm"),
            PairSpec("spring-ai", "jvm-java", "JVM", "spring-projects/spring-ai", "AIKitLLC/spring-ai", "SPRING_AI_FORK_DIR", "jvm"),
            PairSpec("adk-java", "jvm-java", "JVM", "google/adk-java", "AIKitLLC/adk-java", "ADK_JAVA_FORK_DIR", "jvm"),
            PairSpec("cloudflare-agents", "typescript", "TS", "cloudflare/agents", "AIKitLLC/agents", "CF_AGENTS_FORK_DIR", "ts"),
            PairSpec("openbot", "typescript", "TS", "openbot-hub/openbot", "AIKitLLC/openbot", "OPENBOT_FORK_DIR", "typescript"),
            PairSpec("wayflow", "python", "PY", "oracle/wayflow", "AIKitLLC/wayflow", "WAYFLOW_FORK_DIR", "python"),
            PairSpec("agent-spec", "python", "PY", "oracle/agent-spec", "AIKitLLC/agent-spec", "AGENTSPEC_FORK_DIR", "py"),
        )

        pairs.forEach { spec ->
            val cfg = MaintainerConfig.parse(sampleYaml(spec)).requireValid(requireKnownProject = true)
            assertEquals(spec.project, cfg.project)
            assertEquals(spec.language, cfg.language)
            assertEquals(spec.langTag, cfg.langTag)
            assertEquals("deepseek", cfg.llmProvider.provider)
            assertEquals("https://api.deepseek.com/v1", cfg.llmProvider.baseUrl)
            assertEquals("deepseek-flash", cfg.llmProvider.defaultModel)
            assertEquals(listOf("deepseek-flash"), cfg.llmProvider.modelChain)
            assertEquals(listOf("DEEPSEEK_API_KEY"), cfg.llmProvider.apiKeyEnvs)
            assertEquals("OSM_DEEPSEEK_MODELS", cfg.llmProvider.modelsEnv)
            assertEquals(262_144, cfg.llmProvider.maxOutputTokens)
            assertTrue(cfg.llmProvider.omitJsonObjectResponseFormat)
            assertEquals(12, cfg.gates.vitalRequired.toSet().size)
            assertTrue(MaintainerConfig.GATE_RUL_CODEGRAPH in cfg.gates.vitalRequired)
            assertTrue(MaintainerConfig.GATE_DOGFOOD_SELFHOST in cfg.gates.vitalRequired)
            assertTrue(MaintainerConfig.GATE_SELF_REBUILD_RERUN in cfg.gates.vitalRequired)
            assertTrue(MaintainerConfig.GATE_PUBLIC_API_COMPAT in cfg.gates.extendedBlocking)
            assertTrue(MaintainerConfig.GATE_SUPPLYCHAIN_HYGIENE in cfg.gates.extendedBlocking)
            assertEquals(2, cfg.gates.customGates.size)
        }

        // Verify live ingest_lang mapping matches rulite-mcp 0.2.0+335377d1
        assertEquals("ts", MaintainerConfig.parse(sampleYaml(pairs[4])).rulCodegraphMcp.effectiveIngestLang())
        assertEquals("ts", MaintainerConfig.parse(sampleYaml(pairs[3])).rulCodegraphMcp.effectiveIngestLang())
        assertEquals("python", MaintainerConfig.parse(sampleYaml(pairs[6])).rulCodegraphMcp.effectiveIngestLang())
        assertEquals("jvm", MaintainerConfig.parse(sampleYaml(pairs[0])).rulCodegraphMcp.effectiveIngestLang())
    }

    @Test
    fun `applies CLI and environment overrides with CLI precedence`() {
        val spec = PairSpec(
            "spring-ai",
            "jvm-java",
            "JVM",
            "spring-projects/spring-ai",
            "AIKitLLC/spring-ai",
            "SPRING_AI_FORK_DIR",
            "jvm",
        )
        val base = MaintainerConfig.parse(sampleYaml(spec, includeDisabledCustom = true)).requireValid()
        assertFalse(base.gates.customGates.first { it.id == "GATE-CUSTOM-OPTIONAL" }.enabled)

        val overridden = base.applyOverrides(
            MaintainerConfigOverrides(
                setValues = mapOf(
                    "threshold.max_changed_files_per_task" to "10",
                    "policy.max_generations" to "5",
                    "rul_codegraph.max_blast_radius_nodes" to "42",
                    "llm.default_model" to "deepseek-v4",
                    "llm.base_url" to "http://127.0.0.1:8089/v1",
                ),
                enabledGates = setOf("GATE-CUSTOM-OPTIONAL"),
                env = mapOf(
                    "SPRING_AI_FORK_DIR" to "/tmp/spring-ai-fork",
                    "OSM_THRESHOLD_MAX_CHANGED_FILES_PER_TASK" to "25",
                    "OSM_THRESHOLD_MAX_SYNC_LAG_HOURS" to "72",
                    "OSM_CODEGRAPH_MAX_BLAST_RADIUS" to "99",
                    "OSM_DEEPSEEK_MODELS" to "deepseek-reasoner,deepseek-flash",
                ),
            ),
        )

        // CLI overrides win over env overrides
        assertEquals(10, overridden.gates.intThreshold("max_changed_files_per_task", -1))
        assertEquals(72, overridden.gates.intThreshold("max_sync_lag_hours", -1))
        assertEquals(5, overridden.dogfood.selfRebuildPolicy.maxGenerations)
        assertEquals(42, overridden.rulCodegraphMcp.maxBlastRadiusNodes)
        assertEquals("deepseek-v4", overridden.llmProvider.defaultModel)
        assertEquals(listOf("deepseek-v4", "deepseek-reasoner", "deepseek-flash"), overridden.llmProvider.modelChain)
        assertEquals("http://127.0.0.1:8089/v1", overridden.llmProvider.baseUrl)
        assertTrue(overridden.gates.customGates.first { it.id == "GATE-CUSTOM-OPTIONAL" }.enabled)
        assertEquals(
            Path.of("/tmp/spring-ai-fork"),
            overridden.resolveForkDir(MaintainerConfigOverrides(env = mapOf("SPRING_AI_FORK_DIR" to "/tmp/spring-ai-fork"))),
        )

        // Env-only OSM_DEEPSEEK_MODELS updates both defaultModel and modelChain
        val envOnly = base.applyOverrides(
            MaintainerConfigOverrides(env = mapOf("OSM_DEEPSEEK_MODELS" to "deepseek-reasoner,deepseek-flash")),
        )
        assertEquals("deepseek-reasoner", envOnly.llmProvider.defaultModel)
        assertEquals(listOf("deepseek-reasoner", "deepseek-flash"), envOnly.llmProvider.modelChain)

        // Env + --set overrides for prompt_caching and context_compaction (CLI wins over env)
        val cacheCompactEnvOnly = base.applyOverrides(
            MaintainerConfigOverrides(
                env = mapOf(
                    "OSM_PROMPT_CACHE_ENABLED" to "true",
                    "OSM_PROMPT_CACHE_RETENTION" to "24h",
                    "OSM_PROMPT_CACHE_KEY_PREFIX" to "env-osm",
                    "OSM_CONTEXT_COMPACT_ENABLED" to "true",
                    "OSM_CONTEXT_COMPACT_MAX_CHARS" to "32000",
                    "OSM_CONTEXT_COMPACT_KEEP_RECENT" to "6",
                ),
            ),
        )
        assertTrue(cacheCompactEnvOnly.promptCaching.enabled)
        assertEquals("24h", cacheCompactEnvOnly.promptCaching.promptCacheRetention)
        assertEquals("env-osm", cacheCompactEnvOnly.promptCaching.promptCacheKeyPrefix)
        assertTrue(cacheCompactEnvOnly.contextCompaction.enabled)
        assertEquals(32_000, cacheCompactEnvOnly.contextCompaction.maxHistoryChars)
        assertEquals(6, cacheCompactEnvOnly.contextCompaction.keepRecentTurns)

        val cacheCompactCliWins = base.applyOverrides(
            MaintainerConfigOverrides(
                setValues = mapOf(
                    "prompt_caching.enabled" to "false",
                    "prompt_caching.prompt_cache_retention" to "none",
                    "prompt_caching.prompt_cache_key_prefix" to "cli-osm",
                    "context_compaction.enabled" to "false",
                    "context_compaction.max_history_chars" to "64000",
                    "context_compaction.keep_recent_turns" to "3",
                ),
                env = mapOf(
                    "OSM_PROMPT_CACHE_ENABLED" to "true",
                    "OSM_PROMPT_CACHE_RETENTION" to "24h",
                    "OSM_PROMPT_CACHE_KEY_PREFIX" to "env-osm",
                    "OSM_CONTEXT_COMPACT_ENABLED" to "true",
                    "OSM_CONTEXT_COMPACT_MAX_CHARS" to "32000",
                    "OSM_CONTEXT_COMPACT_KEEP_RECENT" to "6",
                ),
            ),
        )
        assertFalse(cacheCompactCliWins.promptCaching.enabled)
        assertEquals(null, cacheCompactCliWins.promptCaching.promptCacheRetention)
        assertEquals("cli-osm", cacheCompactCliWins.promptCaching.promptCacheKeyPrefix)
        assertFalse(cacheCompactCliWins.contextCompaction.enabled)
        assertEquals(64_000, cacheCompactCliWins.contextCompaction.maxHistoryChars)
        assertEquals(3, cacheCompactCliWins.contextCompaction.keepRecentTurns)
    }

    @Test
    fun `rejects invalid configs and unsafe overrides fail closed`() {
        val spec = PairSpec(
            "embabel-agent",
            "jvm-kotlin",
            "JVM",
            "embabel/embabel-agent",
            "AIKitLLC/embabel-agent",
            "EMBABEL_FORK_DIR",
            "jvm",
        )
        val valid = MaintainerConfig.parse(sampleYaml(spec)).requireValid()

        // Invalid llm_provider variants
        val badBaseUrl = valid.copy(llmProvider = valid.llmProvider.copy(baseUrl = "http://remote.example.com/v1"))
        assertTrue(badBaseUrl.validate().any { it.contains("llm_provider.base_url") })
        assertThrows(IllegalArgumentException::class.java) {
            valid.applyOverrides(MaintainerConfigOverrides(setValues = mapOf("llm.base_url" to "http://remote.example.com/v1")))
        }
        val badChain = valid.copy(llmProvider = valid.llmProvider.copy(modelChain = listOf("deepseek-reasoner")))
        assertTrue(badChain.validate().any { it.contains("llm_provider.model_chain") })
        val missingKeyEnv = valid.copy(llmProvider = valid.llmProvider.copy(apiKeyEnvs = listOf("OTHER_KEY")))
        assertTrue(missingKeyEnv.validate().any { it.contains("DEEPSEEK_API_KEY") })
        val badMaxTokens = valid.copy(llmProvider = valid.llmProvider.copy(maxOutputTokens = 0))
        assertTrue(badMaxTokens.validate().any { it.contains("max_output_tokens") })
        val badJsonFlag = valid.copy(llmProvider = valid.llmProvider.copy(omitJsonObjectResponseFormat = false))
        assertTrue(badJsonFlag.validate().any { it.contains("omit_json_object_response_format") })

        // Missing Vital Gate
        val missingVital = valid.copy(gates = valid.gates.copy(vitalRequired = valid.gates.vitalRequired.drop(1)))
        assertTrue(missingVital.validate().any { it.contains("GATE-BUILD-TEST") || it.contains("missing canonical Vital Gate") })

        // Missing Extended Gate
        val missingExt = valid.copy(gates = valid.gates.copy(extendedBlocking = listOf(MaintainerConfig.GATE_PUBLIC_API_COMPAT)))
        assertTrue(missingExt.validate().any { it.contains("GATE-SUPPLYCHAIN-HYGIENE") })

        // Allowing new cycles is rejected
        val badCycles = valid.copy(gates = valid.gates.copy(thresholds = valid.gates.thresholds + ("max_new_cycles" to 1.0)))
        assertTrue(badCycles.validate().any { it.contains("max_new_cycles") })

        // Invalid custom gate id
        val badCustom = valid.copy(
            gates = valid.gates.copy(
                customGates = listOf(CustomGateConfig("GATE-BAD-ID", "Bad", true, "desc", "echo ok")),
            ),
        )
        assertTrue(badCustom.validate().any { it.contains("GATE-BAD-ID") })

        // Attempting to disable a Vital Gate throws
        assertThrows(IllegalArgumentException::class.java) {
            valid.applyOverrides(MaintainerConfigOverrides(disabledGates = setOf(MaintainerConfig.GATE_RUL_CODEGRAPH)))
        }

        // Unknown custom gate throws
        assertThrows(IllegalArgumentException::class.java) {
            valid.applyOverrides(MaintainerConfigOverrides(enabledGates = setOf("GATE-CUSTOM-MISSING")))
        }

        // Duplicate YAML keys rejected by SnakeYAML LoaderOptions
        assertThrows(Exception::class.java) {
            MaintainerConfig.parse(sampleYaml(spec) + "\nschema_version: \"1.0\"\n")
        }

        // Invalid prompt_caching / context_compaction overrides fail closed
        assertThrows(IllegalArgumentException::class.java) {
            valid.applyOverrides(MaintainerConfigOverrides(env = mapOf("OSM_PROMPT_CACHE_RETENTION" to "1h")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            valid.applyOverrides(MaintainerConfigOverrides(setValues = mapOf("context_compaction.max_history_chars" to "64")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            valid.applyOverrides(MaintainerConfigOverrides(setValues = mapOf("context_compaction.keep_recent_turns" to "0")))
        }
    }

    @Test
    fun `validates all 7 checked-in maintainers yaml and runtime manifest files in repository root`() {
        val repoRoot = Path.of(".").toAbsolutePath().normalize()
        val configs = MaintainerConfig.loadAll(repoRoot)
        assertEquals(7, configs.size)

        for (cfg in configs) {
            assertTrue(cfg.validate(requireKnownProject = true).isEmpty())
            assertEquals("deepseek", cfg.llmProvider.provider)
            assertEquals("https://api.deepseek.com/v1", cfg.llmProvider.baseUrl)
            assertEquals("deepseek-flash", cfg.llmProvider.defaultModel)
            assertEquals(listOf("deepseek-flash"), cfg.llmProvider.modelChain)
            assertEquals(listOf("DEEPSEEK_API_KEY"), cfg.llmProvider.apiKeyEnvs)
            assertEquals("OSM_DEEPSEEK_MODELS", cfg.llmProvider.modelsEnv)
            assertEquals(262_144, cfg.llmProvider.maxOutputTokens)
            assertTrue(cfg.llmProvider.omitJsonObjectResponseFormat)
            assertEquals(12, cfg.gates.vitalRequired.toSet().size)
            assertTrue(cfg.gates.customGates.isNotEmpty())
            val manifest = RuntimeDriftDetector.loadManifest(
                repoRoot.resolve(cfg.dogfood.manifestPath),
                cfg.project,
                cfg.dogfood.runtimeName,
            )
            assertEquals(cfg.project, manifest.project)
            assertTrue(manifest.generation >= 0)
            assertTrue(manifest.status in RuntimeManifest.VALID_STATUSES)
            if (cfg.project == "embabel-agent") {
                assertTrue(cfg.promptCaching.enabled)
                assertEquals("in_memory", cfg.promptCaching.promptCacheRetention)
                assertEquals("osm", cfg.promptCaching.promptCacheKeyPrefix)
                assertTrue(cfg.contextCompaction.enabled)
                assertEquals(240_000, cfg.contextCompaction.maxHistoryChars)
                assertEquals(4, cfg.contextCompaction.keepRecentTurns)
            }
        }
    }

    private data class PairSpec(
        val project: String,
        val language: String,
        val langTag: String,
        val upstreamRepo: String,
        val forkRepo: String,
        val forkEnvVar: String,
        val ingestLang: String,
    )

    companion object {
        internal fun sampleYaml(
            project: String = "embabel-agent",
            language: String = "jvm-kotlin",
            langTag: String = "JVM",
            upstreamRepo: String = "embabel/embabel-agent",
            forkRepo: String = "AIKitLLC/embabel-agent",
            forkEnvVar: String = "EMBABEL_FORK_DIR",
            ingestLang: String = "jvm",
            includeDisabledCustom: Boolean = false,
            maxGenerations: Int = 3,
            rollbackOnGateFailure: Boolean = true,
            rerunAfterPatch: Boolean = true,
            watchedPaths: List<String> = listOf("src"),
        ): String = sampleYaml(
            PairSpec(project, language, langTag, upstreamRepo, forkRepo, forkEnvVar, ingestLang),
            includeDisabledCustom = includeDisabledCustom,
            maxGenerations = maxGenerations,
            rollbackOnGateFailure = rollbackOnGateFailure,
            rerunAfterPatch = rerunAfterPatch,
            watchedPaths = watchedPaths,
        )

        private fun sampleYaml(
            spec: PairSpec,
            includeDisabledCustom: Boolean = false,
            maxGenerations: Int = 3,
            rollbackOnGateFailure: Boolean = true,
            rerunAfterPatch: Boolean = true,
            watchedPaths: List<String> = listOf("src"),
        ): String {
            val optionalGate = if (includeDisabledCustom) {
                listOf(
                    "    - id: \"GATE-CUSTOM-OPTIONAL\"",
                    "      name: \"Optional extra check\"",
                    "      blocking: true",
                    "      enabled: false",
                    "      description: \"Enabled only when operator passes --enable-gate.\"",
                    "      verify_cmd: \"echo optional-ok\"",
                ).joinToString("\n")
            } else {
                listOf(
                    "    - id: \"GATE-CUSTOM-NONBLOCKING\"",
                    "      name: \"Advisory telemetry check\"",
                    "      blocking: false",
                    "      description: \"Advisory check that warns without blocking rollback.\"",
                    "      verify_cmd: \"echo advisory-ok\"",
                ).joinToString("\n")
            }
            return """
schema_version: "1.0"
project: "${spec.project}"
language: "${spec.language}"
lang_tag: "${spec.langTag}"
upstream_repo: "${spec.upstreamRepo}"
fork_repo: "${spec.forkRepo}"
llm_provider:
  provider: "deepseek"
  base_url: "https://api.deepseek.com/v1"
  default_model: "deepseek-flash"
  model_chain:
    - "deepseek-flash"
  api_key_envs:
    - "DEEPSEEK_API_KEY"
  models_env: "OSM_DEEPSEEK_MODELS"
  max_output_tokens: 262144
  omit_json_object_response_format: true
dogfood:
  runtime_name: "${spec.project}-runtime"
  runtime_artifact: "artifact-${spec.project}"
  fork_env_var: "${spec.forkEnvVar}"
  manifest_path: "triage-state/${spec.project}/runtime-manifest.json"
  drift_detection:
    check_git_head_sha: true
    check_source_tree_hash: true
    check_upstream_lag: true
    watched_paths:
${watchedPaths.joinToString("\n") { "      - \"$it\"" }}
  lifecycle_commands:
    build_fork_runtime: "echo build_fork"
    link_or_install_runtime: "echo link_runtime"
    build_maintainer: "echo build_maintainer"
    run_maintainer_selfcheck: "echo selfcheck"
    run_maintainer_improve: "echo improve"
  self_rebuild_policy:
    auto_rebuild_on_drift: true
    rerun_after_patch: $rerunAfterPatch
    max_generations: $maxGenerations
    rollback_on_gate_failure: $rollbackOnGateFailure
rul_codegraph_mcp:
  enabled: true
  binary_path: "~/.local/bin/rulite-mcp"
  bootstrap_script: "scripts/build-rulite-mcp.sh"
  ingest_lang: "${spec.ingestLang}"
  receipt_path: "triage-state/${spec.project}/benchmarks/codegraph-receipt.json"
  mandatory_turn1_blast_radius: true
  blast_radius_k: 5
  blast_radius_hops: 2
  max_blast_radius_nodes: 25
  min_codegraph_calls: 2
  protected_hub_patterns:
    - "*Agent*"
  seed_queries:
    - "agent persistence"
gates:
  vital_required:
    - "GATE-BUILD-TEST"
    - "GATE-LINT-FORMAT"
    - "GATE-ARCADE-L1-L2"
    - "GATE-ARCADE-ATTEST"
    - "GATE-REDTEAM-DOCTRINE"
    - "GATE-DEFECT-PERSISTENCE-SYMMETRY"
    - "GATE-DEFECT-MULTIPASS-GUARD"
    - "GATE-DEFECT-EXCEPTION-CONTRACT"
    - "GATE-DEFECT-OBSERVABILITY-TRAJECTORY"
    - "GATE-RUL-CODEGRAPH"
    - "GATE-DOGFOOD-SELFHOST"
    - "GATE-SELF-REBUILD-RERUN"
  extended_blocking:
    - "GATE-PUBLIC-API-COMPAT"
    - "GATE-SUPPLYCHAIN-HYGIENE"
  thresholds:
    max_new_cycles: 0
    max_new_high_smells: 0
    min_balanced_architecture_score_delta: 0.0
    max_changed_files_per_task: 15
    max_changed_lines_per_task: 400
    max_sync_lag_hours: 168
    min_codegraph_calls: 2
  custom_gates:
    - id: "GATE-CUSTOM-SMOKE"
      name: "Blocking smoke check"
      blocking: true
      description: "Verifies runtime contract."
      verify_cmd: "echo smoke-ok"
$optionalGate
""".trimStart()
        }
    }
}
