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

import net.aikit.ossmaintainer.config.ContextCompactionSettings
import net.aikit.ossmaintainer.config.PromptCachingSettings
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.llm.LlmProviderEndpoint
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

data class DriftDetectionConfig(
    val checkGitHeadSha: Boolean,
    val checkSourceTreeHash: Boolean,
    val checkUpstreamLag: Boolean,
    val watchedPaths: List<String>,
)

data class LifecycleCommandsConfig(
    val buildForkRuntime: String,
    val linkOrInstallRuntime: String,
    val buildMaintainer: String,
    val runMaintainerSelfcheck: String,
    val runMaintainerImprove: String,
)

data class SelfRebuildPolicyConfig(
    val autoRebuildOnDrift: Boolean,
    val rerunAfterPatch: Boolean,
    val maxGenerations: Int,
    val rollbackOnGateFailure: Boolean,
)

data class DogfoodConfig(
    val runtimeName: String,
    val runtimeArtifact: String,
    val forkEnvVar: String,
    val manifestPath: String,
    val driftDetection: DriftDetectionConfig,
    val lifecycleCommands: LifecycleCommandsConfig,
    val selfRebuildPolicy: SelfRebuildPolicyConfig,
)

data class RulCodegraphMcpConfig(
    val enabled: Boolean,
    val binaryPath: String,
    val bootstrapScript: String,
    val ingestLang: String,
    val receiptPath: String,
    val mandatoryTurn1BlastRadius: Boolean,
    val blastRadiusK: Int,
    val blastRadiusHops: Int,
    val maxBlastRadiusNodes: Int,
    val minCodegraphCalls: Int,
    val protectedHubPatterns: List<String>,
    val seedQueries: List<String>,
) {
    /** Maps config language identifiers to the exact `lang` value accepted by `rulite-mcp` `graph_ingest`. */
    fun effectiveIngestLang(): String = when (ingestLang.trim().lowercase()) {
        "typescript", "ts" -> "ts"
        "python", "py" -> "python"
        "kotlin", "java", "jvm" -> ingestLang.trim().lowercase()
        else -> ingestLang.trim().lowercase()
    }
}

data class CustomGateConfig(
    val id: String,
    val name: String,
    val blocking: Boolean,
    val description: String,
    val verifyCmd: String,
    val enabled: Boolean = true,
)

data class GatesConfig(
    val vitalRequired: List<String>,
    val extendedBlocking: List<String>,
    val thresholds: Map<String, Double>,
    val customGates: List<CustomGateConfig>,
) {
    fun intThreshold(key: String, defaultValue: Int): Int =
        thresholds[key]?.toInt() ?: defaultValue

    fun doubleThreshold(key: String, defaultValue: Double): Double =
        thresholds[key] ?: defaultValue

    fun enabledCustomGates(): List<CustomGateConfig> =
        customGates.filter { it.enabled }
}

/**
 * Operator runtime overrides applied on top of a pair's `maintainers/<project>/maintainer.yaml`
 * without editing repository source files.
 */
data class MaintainerConfigOverrides(
    val setValues: Map<String, String> = emptyMap(),
    val enabledGates: Set<String> = emptySet(),
    val disabledGates: Set<String> = emptySet(),
    val forkDirOverride: Path? = null,
    val env: Map<String, String> = emptyMap(),
) {
    fun isEmpty(): Boolean =
        setValues.isEmpty() && enabledGates.isEmpty() && disabledGates.isEmpty() &&
            forkDirOverride == null && env.isEmpty()
}

data class LlmProviderConfig(
    val provider: String = DEFAULT_PROVIDER,
    val baseUrl: String = DEFAULT_BASE_URL,
    val defaultModel: String = DEFAULT_MODEL,
    val modelChain: List<String> = DEFAULT_MODEL_CHAIN,
    val apiKeyEnvs: List<String> = DEFAULT_API_KEY_ENVS,
    val modelsEnv: String = DEFAULT_MODELS_ENV,
    val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
    val omitJsonObjectResponseFormat: Boolean = true,
) {
    companion object {
        const val DEFAULT_PROVIDER = "deepseek"
        const val DEFAULT_BASE_URL = LlmProviderEndpoint.DeepSeekApi.DEFAULT_BASE_URL
        const val DEFAULT_MODEL = LlmProviderEndpoint.DeepSeekApi.DEFAULT_MODEL
        val DEFAULT_MODEL_CHAIN: List<String> = listOf("deepseek-flash")
        val DEFAULT_API_KEY_ENVS: List<String> = listOf("DEEPSEEK_API_KEY")
        const val DEFAULT_MODELS_ENV = "OSM_DEEPSEEK_MODELS"
        const val DEFAULT_MAX_OUTPUT_TOKENS = LlmProviderEndpoint.DeepSeekApi.MAX_OUTPUT_TOKENS
    }
}

/**
 * Per-pair customizable configuration loaded from `maintainers/<project>/maintainer.yaml`.
 *
 * Parses via SnakeYAML [SafeConstructor] with duplicate keys disabled so untrusted YAML
 * can never instantiate arbitrary JVM classes.
 */
data class MaintainerConfig(
    val schemaVersion: String,
    val project: String,
    val language: String,
    val langTag: String,
    val upstreamRepo: String,
    val forkRepo: String,
    val maintainerRepo: String? = null,
    val llmProvider: LlmProviderConfig = LlmProviderConfig(),
    val dogfood: DogfoodConfig,
    val rulCodegraphMcp: RulCodegraphMcpConfig,
    val gates: GatesConfig,
    val promptCaching: PromptCachingSettings = PromptCachingSettings(),
    val contextCompaction: ContextCompactionSettings = ContextCompactionSettings(),
) {
    fun resolveForkDir(overrides: MaintainerConfigOverrides = MaintainerConfigOverrides()): Path? {
        if (overrides.forkDirOverride != null) return overrides.forkDirOverride
        val fromSet = overrides.setValues["fork_dir"]?.takeIf { it.isNotBlank() }
        if (fromSet != null) return Path.of(fromSet)
        val fromEnv = overrides.env[dogfood.forkEnvVar]?.takeIf { it.isNotBlank() }
        if (fromEnv != null) return Path.of(fromEnv)
        return null
    }

    /**
     * Merges CLI `--set`, `--enable-gate`, `--disable-gate`, and environment overrides,
     * returning a validated copy without mutating the source config.
     */
    fun applyOverrides(overrides: MaintainerConfigOverrides): MaintainerConfig {
        if (overrides.isEmpty()) return this

        val thresholds = linkedMapOf<String, Double>().apply { putAll(gates.thresholds) }
        var llm = llmProvider
        var policy = dogfood.selfRebuildPolicy
        var codegraph = rulCodegraphMcp
        var dogfoodCfg = dogfood
        var customGates = gates.customGates
        var caching = promptCaching.withEnvOverrides { overrides.env[it] }
        var compaction = contextCompaction.withEnvOverrides { overrides.env[it] }

        // 1. Environment overrides (lowest precedence among overrides).
        overrides.env.forEach { (key, value) ->
            if (value.isBlank()) return@forEach
            when {
                key == llm.modelsEnv || key == LlmProviderConfig.DEFAULT_MODELS_ENV -> {
                    val models = value.split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                    if (models.isNotEmpty()) {
                        llm = llm.copy(defaultModel = models.first(), modelChain = models)
                    }
                }

                key.startsWith("OSM_THRESHOLD_") -> {
                    val thresholdKey = key.removePrefix("OSM_THRESHOLD_").lowercase()
                    thresholds[thresholdKey] = parseDoubleOverride(value, "env $key")
                }

                key == "OSM_MAX_GENERATIONS" ->
                    policy = policy.copy(maxGenerations = parseIntOverride(value, "env $key"))

                key == "OSM_AUTO_REBUILD_ON_DRIFT" ->
                    policy = policy.copy(autoRebuildOnDrift = parseBoolOverride(value, "env $key"))

                key == "OSM_RERUN_AFTER_PATCH" ->
                    policy = policy.copy(rerunAfterPatch = parseBoolOverride(value, "env $key"))

                key == "OSM_ROLLBACK_ON_GATE_FAILURE" ->
                    policy = policy.copy(rollbackOnGateFailure = parseBoolOverride(value, "env $key"))

                key == "OSM_CODEGRAPH_MAX_BLAST_RADIUS" ->
                    codegraph = codegraph.copy(maxBlastRadiusNodes = parseIntOverride(value, "env $key"))

                key == "OSM_CODEGRAPH_MIN_CALLS" -> {
                    val minCalls = parseIntOverride(value, "env $key")
                    codegraph = codegraph.copy(minCodegraphCalls = minCalls)
                    thresholds["min_codegraph_calls"] = minCalls.toDouble()
                }

                key == "OSM_CODEGRAPH_ENABLED" ->
                    codegraph = codegraph.copy(enabled = parseBoolOverride(value, "env $key"))

                key == "OSM_ENABLE_GATES" -> {
                    val ids = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                    customGates = updateCustomGateEnabled(customGates, ids, enabled = true, source = "env $key")
                }

                key == "OSM_DISABLE_GATES" -> {
                    val ids = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                    customGates = updateCustomGateEnabled(customGates, ids, enabled = false, source = "env $key")
                }
            }
        }

        // 2. Explicit `--set key=value` overrides.
        overrides.setValues.forEach { (key, value) ->
            when {
                key == "fork_dir" -> Unit // Handled by resolveForkDir()
                key == "llm.default_model" -> {
                    val model = value.trim()
                    val chain = if (model.isBlank()) {
                        llm.modelChain
                    } else {
                        listOf(model) + llm.modelChain.filterNot { it == model }
                    }
                    llm = llm.copy(defaultModel = model, modelChain = chain)
                }

                key == "llm.base_url" ->
                    llm = llm.copy(baseUrl = value.trim())

                key.startsWith("threshold.") -> {
                    val name = key.removePrefix("threshold.")
                    require(name.isNotBlank()) { "Override key '$key' must specify a threshold name" }
                    thresholds[name] = parseDoubleOverride(value, "--set $key")
                    if (name == "min_codegraph_calls") {
                        codegraph = codegraph.copy(minCodegraphCalls = parseIntOverride(value, "--set $key"))
                    }
                    if (name == "max_blast_radius_nodes") {
                        codegraph = codegraph.copy(maxBlastRadiusNodes = parseIntOverride(value, "--set $key"))
                    }
                }

                key == "policy.auto_rebuild_on_drift" ->
                    policy = policy.copy(autoRebuildOnDrift = parseBoolOverride(value, "--set $key"))

                key == "policy.rerun_after_patch" ->
                    policy = policy.copy(rerunAfterPatch = parseBoolOverride(value, "--set $key"))

                key == "policy.max_generations" ->
                    policy = policy.copy(maxGenerations = parseIntOverride(value, "--set $key"))

                key == "policy.rollback_on_gate_failure" ->
                    policy = policy.copy(rollbackOnGateFailure = parseBoolOverride(value, "--set $key"))

                key == "rul_codegraph.enabled" ->
                    codegraph = codegraph.copy(enabled = parseBoolOverride(value, "--set $key"))

                key == "rul_codegraph.binary_path" ->
                    codegraph = codegraph.copy(binaryPath = value.trim())

                key == "rul_codegraph.blast_radius_k" ->
                    codegraph = codegraph.copy(blastRadiusK = parseIntOverride(value, "--set $key"))

                key == "rul_codegraph.blast_radius_hops" ->
                    codegraph = codegraph.copy(blastRadiusHops = parseIntOverride(value, "--set $key"))

                key == "rul_codegraph.max_blast_radius_nodes" ->
                    codegraph = codegraph.copy(maxBlastRadiusNodes = parseIntOverride(value, "--set $key"))

                key == "rul_codegraph.min_codegraph_calls" -> {
                    val minCalls = parseIntOverride(value, "--set $key")
                    codegraph = codegraph.copy(minCodegraphCalls = minCalls)
                    thresholds["min_codegraph_calls"] = minCalls.toDouble()
                }

                key == "dogfood.manifest_path" ->
                    dogfoodCfg = dogfoodCfg.copy(manifestPath = value.trim())

                key == "dogfood.fork_env_var" ->
                    dogfoodCfg = dogfoodCfg.copy(forkEnvVar = value.trim())

                key == "prompt_caching.enabled" ->
                    caching = caching.copy(enabled = parseBoolOverride(value, "--set $key"))

                key == "prompt_caching.prompt_cache_retention" ->
                    caching = caching.copy(
                        promptCacheRetention = PromptCachingSettings.parseRetentionOverride(value, "--set $key"),
                    )

                key == "prompt_caching.prompt_cache_key_prefix" ->
                    caching = caching.copy(promptCacheKeyPrefix = value.trim())

                key == "context_compaction.enabled" ->
                    compaction = compaction.copy(enabled = parseBoolOverride(value, "--set $key"))

                key == "context_compaction.max_history_chars" ->
                    compaction = compaction.copy(maxHistoryChars = parseIntOverride(value, "--set $key"))

                key == "context_compaction.keep_recent_turns" ->
                    compaction = compaction.copy(keepRecentTurns = parseIntOverride(value, "--set $key"))

                else -> throw IllegalArgumentException("Unsupported override key '$key' for project '$project'")
            }
        }

        // 3. Explicit `--enable-gate` / `--disable-gate` flags.
        if (overrides.enabledGates.isNotEmpty()) {
            customGates = updateCustomGateEnabled(customGates, overrides.enabledGates, enabled = true, source = "--enable-gate")
        }
        if (overrides.disabledGates.isNotEmpty()) {
            customGates = updateCustomGateEnabled(customGates, overrides.disabledGates, enabled = false, source = "--disable-gate")
        }

        return copy(
            llmProvider = llm,
            dogfood = dogfoodCfg.copy(selfRebuildPolicy = policy),
            rulCodegraphMcp = codegraph,
            gates = gates.copy(
                thresholds = thresholds.toSortedMap(),
                customGates = customGates,
            ),
            promptCaching = caching,
            contextCompaction = compaction,
        ).requireValid()
    }

    fun validate(requireKnownProject: Boolean = false): List<String> {
        val errors = mutableListOf<String>()

        if (schemaVersion != EXPECTED_SCHEMA_VERSION) {
            errors += "schema_version must be '$EXPECTED_SCHEMA_VERSION', got '$schemaVersion'"
        }
        if (!PROJECT_ID_REGEX.matches(project)) {
            errors += "project '$project' must match ${PROJECT_ID_REGEX.pattern}"
        }
        if (requireKnownProject && project !in KNOWN_PROJECT_IDS) {
            errors += "project '$project' is not one of the 7 registered pairs $KNOWN_PROJECT_IDS"
        }
        val expectedLangTag = EXPECTED_LANGUAGE_TAGS[language]
        if (expectedLangTag == null) {
            errors += "language '$language' must be one of ${EXPECTED_LANGUAGE_TAGS.keys}"
        } else if (langTag != expectedLangTag) {
            errors += "lang_tag '$langTag' does not match language '$language' (expected '$expectedLangTag')"
        }

        val upstream = runCatching { RepoRef.parse(upstreamRepo) }.getOrNull()
        val fork = runCatching { RepoRef.parse(forkRepo) }.getOrNull()
        if (upstream == null) errors += "upstream_repo '$upstreamRepo' must be valid owner/repo"
        if (fork == null) errors += "fork_repo '$forkRepo' must be valid owner/repo"
        if (upstreamRepo.equals(forkRepo, ignoreCase = true)) {
            errors += "upstream_repo and fork_repo must differ for project '$project'"
        }
        maintainerRepo?.let { slug ->
            if (runCatching { RepoRef.parse(slug) }.isFailure) {
                errors += "maintainer_repo '$slug' must be a valid owner/repo slug for project '$project'"
            }
        }

        if (llmProvider.provider.isBlank()) {
            errors += "llm_provider.provider must not be blank"
        }
        if (!isValidLlmBaseUrl(llmProvider.baseUrl)) {
            errors += "llm_provider.base_url '${llmProvider.baseUrl}' must use https:// or loopback http://"
        }
        if (llmProvider.defaultModel.isBlank()) {
            errors += "llm_provider.default_model must not be blank"
        }
        if (llmProvider.modelChain.isEmpty() || llmProvider.modelChain.any { it.isBlank() }) {
            errors += "llm_provider.model_chain must be a non-empty list of non-blank model IDs"
        } else if (llmProvider.modelChain.first() != llmProvider.defaultModel) {
            errors += "llm_provider.model_chain must start with default_model '${llmProvider.defaultModel}' (got '${llmProvider.modelChain.first()}')"
        }
        val missingKeyEnvs = LlmProviderConfig.DEFAULT_API_KEY_ENVS - llmProvider.apiKeyEnvs.toSet()
        if (missingKeyEnvs.isNotEmpty()) {
            errors += "llm_provider.api_key_envs must include ${missingKeyEnvs.sorted()}"
        }
        llmProvider.apiKeyEnvs.forEach { envName ->
            if (!ENV_VAR_REGEX.matches(envName)) {
                errors += "llm_provider.api_key_envs entry '$envName' must be a valid uppercase env var name"
            }
        }
        if (!ENV_VAR_REGEX.matches(llmProvider.modelsEnv)) {
            errors += "llm_provider.models_env '${llmProvider.modelsEnv}' must be a valid uppercase env var name"
        }
        if (llmProvider.maxOutputTokens <= 0) {
            errors += "llm_provider.max_output_tokens must be > 0"
        }
        if (llmProvider.provider == LlmProviderConfig.DEFAULT_PROVIDER && !llmProvider.omitJsonObjectResponseFormat) {
            errors += "llm_provider.omit_json_object_response_format must be true for '${LlmProviderConfig.DEFAULT_PROVIDER}'"
        }

        if (dogfood.runtimeName.isBlank()) errors += "dogfood.runtime_name must not be blank"
        if (dogfood.runtimeArtifact.isBlank()) errors += "dogfood.runtime_artifact must not be blank"
        if (!ENV_VAR_REGEX.matches(dogfood.forkEnvVar)) {
            errors += "dogfood.fork_env_var '${dogfood.forkEnvVar}' must be a valid uppercase env var name"
        }
        if (dogfood.manifestPath.isBlank()) errors += "dogfood.manifest_path must not be blank"
        if (dogfood.driftDetection.watchedPaths.isEmpty()) {
            errors += "dogfood.drift_detection.watched_paths must not be empty"
        }
        if (dogfood.lifecycleCommands.buildForkRuntime.isBlank()) {
            errors += "dogfood.lifecycle_commands.build_fork_runtime must not be blank"
        }
        if (dogfood.lifecycleCommands.linkOrInstallRuntime.isBlank()) {
            errors += "dogfood.lifecycle_commands.link_or_install_runtime must not be blank"
        }
        if (dogfood.lifecycleCommands.buildMaintainer.isBlank()) {
            errors += "dogfood.lifecycle_commands.build_maintainer must not be blank"
        }
        if (dogfood.lifecycleCommands.runMaintainerSelfcheck.isBlank()) {
            errors += "dogfood.lifecycle_commands.run_maintainer_selfcheck must not be blank"
        }
        if (dogfood.lifecycleCommands.runMaintainerImprove.isBlank()) {
            errors += "dogfood.lifecycle_commands.run_maintainer_improve must not be blank"
        }
        if (dogfood.selfRebuildPolicy.maxGenerations < 1) {
            errors += "dogfood.self_rebuild_policy.max_generations must be >= 1"
        }

        if (rulCodegraphMcp.binaryPath.isBlank()) errors += "rul_codegraph_mcp.binary_path must not be blank"
        if (rulCodegraphMcp.bootstrapScript.isBlank()) errors += "rul_codegraph_mcp.bootstrap_script must not be blank"
        if (rulCodegraphMcp.ingestLang !in VALID_INGEST_LANGS) {
            errors += "rul_codegraph_mcp.ingest_lang '${rulCodegraphMcp.ingestLang}' must be one of $VALID_INGEST_LANGS"
        }
        if (rulCodegraphMcp.receiptPath.isBlank()) errors += "rul_codegraph_mcp.receipt_path must not be blank"
        if (rulCodegraphMcp.blastRadiusK < 1) errors += "rul_codegraph_mcp.blast_radius_k must be >= 1"
        if (rulCodegraphMcp.blastRadiusHops < 1) errors += "rul_codegraph_mcp.blast_radius_hops must be >= 1"
        if (rulCodegraphMcp.maxBlastRadiusNodes < 1) errors += "rul_codegraph_mcp.max_blast_radius_nodes must be >= 1"
        if (rulCodegraphMcp.minCodegraphCalls < 0) errors += "rul_codegraph_mcp.min_codegraph_calls must be >= 0"

        val missingVital = VITAL_GATE_IDS - gates.vitalRequired.toSet()
        if (missingVital.isNotEmpty()) {
            errors += "gates.vital_required is missing canonical Vital Gate(s): ${missingVital.sorted()}"
        }
        val missingExtended = EXTENDED_BLOCKING_GATE_IDS - gates.extendedBlocking.toSet()
        if (missingExtended.isNotEmpty()) {
            errors += "gates.extended_blocking is missing required extended gate(s): ${missingExtended.sorted()}"
        }
        gates.thresholds.forEach { (k, v) ->
            if (!v.isFinite()) errors += "gates.thresholds.$k must be a finite number"
        }
        if (gates.intThreshold("max_new_cycles", 0) > 0) {
            errors += "gates.thresholds.max_new_cycles must be <= 0"
        }
        if (gates.intThreshold("max_new_high_smells", 0) > 0) {
            errors += "gates.thresholds.max_new_high_smells must be <= 0"
        }
        if (gates.doubleThreshold("min_balanced_architecture_score_delta", 0.0) < 0.0) {
            errors += "gates.thresholds.min_balanced_architecture_score_delta must be >= 0.0"
        }

        val seenCustomIds = mutableSetOf<String>()
        gates.customGates.forEach { gate ->
            if (!CUSTOM_GATE_ID_REGEX.matches(gate.id)) {
                errors += "custom gate id '${gate.id}' must match ${CUSTOM_GATE_ID_REGEX.pattern}"
            }
            if (!seenCustomIds.add(gate.id)) {
                errors += "duplicate custom gate id '${gate.id}'"
            }
            if (gate.name.isBlank()) errors += "custom gate '${gate.id}' name must not be blank"
            if (gate.description.isBlank()) errors += "custom gate '${gate.id}' description must not be blank"
            if (gate.verifyCmd.isBlank()) errors += "custom gate '${gate.id}' verify_cmd must not be blank"
        }

        errors += promptCaching.validate("prompt_caching")
        errors += contextCompaction.validate("context_compaction")

        return errors
    }

    fun requireValid(requireKnownProject: Boolean = false): MaintainerConfig {
        val errors = validate(requireKnownProject = requireKnownProject)
        require(errors.isEmpty()) {
            "Invalid maintainer.yaml for '$project' (${errors.size} violation(s)):\n- ${errors.joinToString("\n- ")}"
        }
        return this
    }

    private fun updateCustomGateEnabled(
        gates: List<CustomGateConfig>,
        targetIds: Set<String>,
        enabled: Boolean,
        source: String,
    ): List<CustomGateConfig> {
        val vitalSet = VITAL_GATE_IDS + EXTENDED_BLOCKING_GATE_IDS
        targetIds.forEach { id ->
            if (!enabled && id in vitalSet) {
                throw IllegalArgumentException("Cannot disable required gate '$id' via $source")
            }
            require(CUSTOM_GATE_ID_REGEX.matches(id)) {
                "Invalid custom gate id '$id' in $source (expected ${CUSTOM_GATE_ID_REGEX.pattern})"
            }
            if (gates.none { it.id == id }) {
                throw IllegalArgumentException("Unknown custom gate '$id' in $source for project '$project'")
            }
        }
        return gates.map { gate -> if (gate.id in targetIds) gate.copy(enabled = enabled) else gate }
    }

    companion object {
        const val EXPECTED_SCHEMA_VERSION = "1.0"

        const val GATE_BUILD_TEST = "GATE-BUILD-TEST"
        const val GATE_LINT_FORMAT = "GATE-LINT-FORMAT"
        const val GATE_ARCADE_L1_L2 = "GATE-ARCADE-L1-L2"
        const val GATE_ARCADE_ATTEST = "GATE-ARCADE-ATTEST"
        const val GATE_REDTEAM_DOCTRINE = "GATE-REDTEAM-DOCTRINE"
        const val GATE_DEFECT_PERSISTENCE_SYMMETRY = "GATE-DEFECT-PERSISTENCE-SYMMETRY"
        const val GATE_DEFECT_MULTIPASS_GUARD = "GATE-DEFECT-MULTIPASS-GUARD"
        const val GATE_DEFECT_EXCEPTION_CONTRACT = "GATE-DEFECT-EXCEPTION-CONTRACT"
        const val GATE_DEFECT_OBSERVABILITY_TRAJECTORY = "GATE-DEFECT-OBSERVABILITY-TRAJECTORY"
        const val GATE_RUL_CODEGRAPH = "GATE-RUL-CODEGRAPH"
        const val GATE_DOGFOOD_SELFHOST = "GATE-DOGFOOD-SELFHOST"
        const val GATE_SELF_REBUILD_RERUN = "GATE-SELF-REBUILD-RERUN"

        const val GATE_PUBLIC_API_COMPAT = "GATE-PUBLIC-API-COMPAT"
        const val GATE_SUPPLYCHAIN_HYGIENE = "GATE-SUPPLYCHAIN-HYGIENE"

        val VITAL_GATE_IDS: Set<String> = linkedSetOf(
            GATE_BUILD_TEST,
            GATE_LINT_FORMAT,
            GATE_ARCADE_L1_L2,
            GATE_ARCADE_ATTEST,
            GATE_REDTEAM_DOCTRINE,
            GATE_DEFECT_PERSISTENCE_SYMMETRY,
            GATE_DEFECT_MULTIPASS_GUARD,
            GATE_DEFECT_EXCEPTION_CONTRACT,
            GATE_DEFECT_OBSERVABILITY_TRAJECTORY,
            GATE_RUL_CODEGRAPH,
            GATE_DOGFOOD_SELFHOST,
            GATE_SELF_REBUILD_RERUN,
        )

        val EXTENDED_BLOCKING_GATE_IDS: Set<String> = linkedSetOf(
            GATE_PUBLIC_API_COMPAT,
            GATE_SUPPLYCHAIN_HYGIENE,
        )

        val KNOWN_PROJECT_IDS: List<String> = listOf(
            "adk-java",
            "agent-spec",
            "cloudflare-agents",
            "embabel-agent",
            "openbot",
            "spring-ai",
            "wayflow",
        )

        val EXPECTED_LANGUAGE_TAGS: Map<String, String> = mapOf(
            "jvm-kotlin" to "JVM",
            "jvm-java" to "JVM",
            "typescript" to "TS",
            "python" to "PY",
        )

        val VALID_INGEST_LANGS: Set<String> = sortedSetOf("jvm", "kotlin", "java", "ts", "typescript", "py", "python")

        val PROJECT_ID_REGEX = Regex("^[a-z0-9][a-z0-9-]*$")
        val CUSTOM_GATE_ID_REGEX = Regex("^GATE-CUSTOM-[A-Z0-9-]+$")
        val ENV_VAR_REGEX = Regex("^[A-Z][A-Z0-9_]*$")

        fun configPath(repoRoot: Path, project: String): Path =
            repoRoot.resolve("maintainers").resolve(project).resolve("maintainer.yaml")

        fun load(
            path: Path,
            overrides: MaintainerConfigOverrides = MaintainerConfigOverrides(),
            requireKnownProject: Boolean = false,
        ): MaintainerConfig {
            require(Files.isRegularFile(path)) { "Maintainer config not found: ${path.toAbsolutePath()}" }
            val parsed = parse(Files.readString(path, StandardCharsets.UTF_8))
                .requireValid(requireKnownProject = requireKnownProject)
            return parsed.applyOverrides(overrides)
        }

        fun loadForProject(
            repoRoot: Path,
            project: String,
            overrides: MaintainerConfigOverrides = MaintainerConfigOverrides(),
        ): MaintainerConfig =
            load(configPath(repoRoot, project), overrides = overrides, requireKnownProject = true)

        fun loadAll(
            repoRoot: Path,
            overrides: MaintainerConfigOverrides = MaintainerConfigOverrides(),
        ): List<MaintainerConfig> =
            KNOWN_PROJECT_IDS.sorted().map { project ->
                loadForProject(repoRoot, project, overrides)
            }

        fun parse(yamlContent: String): MaintainerConfig {
            val loaderOptions = LoaderOptions().apply {
                isAllowDuplicateKeys = false
                maxAliasesForCollections = 50
            }
            val yaml = Yaml(SafeConstructor(loaderOptions))
            val loaded = yaml.load<Any>(yamlContent)
            val root = asMap(loaded, "root")

            val llmProviderMap = requireMap(root, "llm_provider", "root")
            val promptCaching = if (root.containsKey("prompt_caching")) {
                PromptCachingSettings.fromYamlMap(
                    asMap(root["prompt_caching"], "prompt_caching"),
                    "prompt_caching",
                )
            } else {
                PromptCachingSettings()
            }
            val contextCompaction = if (root.containsKey("context_compaction")) {
                ContextCompactionSettings.fromYamlMap(
                    asMap(root["context_compaction"], "context_compaction"),
                    "context_compaction",
                )
            } else {
                ContextCompactionSettings()
            }
            val dogfoodMap = requireMap(root, "dogfood", "root")
            val driftMap = requireMap(dogfoodMap, "drift_detection", "dogfood")
            val lifecycleMap = requireMap(dogfoodMap, "lifecycle_commands", "dogfood")
            val policyMap = requireMap(dogfoodMap, "self_rebuild_policy", "dogfood")
            val codegraphMap = requireMap(root, "rul_codegraph_mcp", "root")
            val gatesMap = requireMap(root, "gates", "root")

            val thresholdsRaw = requireMap(gatesMap, "thresholds", "gates")
            val thresholds = linkedMapOf<String, Double>()
            thresholdsRaw.forEach { (k, v) ->
                require(v is Number) { "Expected numeric threshold at gates.thresholds.$k, got $v" }
                thresholds[k] = v.toDouble()
            }

            val customGates = optionalListOfMaps(gatesMap, "custom_gates", "gates").mapIndexed { idx, gm ->
                val ctx = "gates.custom_gates[$idx]"
                CustomGateConfig(
                    id = requireString(gm, "id", ctx),
                    name = requireString(gm, "name", ctx),
                    blocking = requireBoolean(gm, "blocking", ctx),
                    description = requireString(gm, "description", ctx),
                    verifyCmd = requireString(gm, "verify_cmd", ctx),
                    enabled = optionalBoolean(gm, "enabled", ctx, defaultValue = true),
                )
            }

            return MaintainerConfig(
                schemaVersion = requireString(root, "schema_version", "root"),
                project = requireString(root, "project", "root"),
                language = requireString(root, "language", "root"),
                langTag = requireString(root, "lang_tag", "root"),
                upstreamRepo = requireString(root, "upstream_repo", "root"),
                forkRepo = requireString(root, "fork_repo", "root"),
                maintainerRepo = root["maintainer_repo"]?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                llmProvider = LlmProviderConfig(
                    provider = requireString(llmProviderMap, "provider", "llm_provider"),
                    baseUrl = requireString(llmProviderMap, "base_url", "llm_provider"),
                    defaultModel = requireString(llmProviderMap, "default_model", "llm_provider"),
                    modelChain = requireStringList(llmProviderMap, "model_chain", "llm_provider"),
                    apiKeyEnvs = requireStringList(llmProviderMap, "api_key_envs", "llm_provider"),
                    modelsEnv = requireString(llmProviderMap, "models_env", "llm_provider"),
                    maxOutputTokens = requireInt(llmProviderMap, "max_output_tokens", "llm_provider"),
                    omitJsonObjectResponseFormat = requireBoolean(
                        llmProviderMap,
                        "omit_json_object_response_format",
                        "llm_provider",
                    ),
                ),
                dogfood = DogfoodConfig(
                    runtimeName = requireString(dogfoodMap, "runtime_name", "dogfood"),
                    runtimeArtifact = requireString(dogfoodMap, "runtime_artifact", "dogfood"),
                    forkEnvVar = requireString(dogfoodMap, "fork_env_var", "dogfood"),
                    manifestPath = requireString(dogfoodMap, "manifest_path", "dogfood"),
                    driftDetection = DriftDetectionConfig(
                        checkGitHeadSha = requireBoolean(driftMap, "check_git_head_sha", "dogfood.drift_detection"),
                        checkSourceTreeHash = requireBoolean(driftMap, "check_source_tree_hash", "dogfood.drift_detection"),
                        checkUpstreamLag = requireBoolean(driftMap, "check_upstream_lag", "dogfood.drift_detection"),
                        watchedPaths = requireStringList(driftMap, "watched_paths", "dogfood.drift_detection"),
                    ),
                    lifecycleCommands = LifecycleCommandsConfig(
                        buildForkRuntime = requireString(lifecycleMap, "build_fork_runtime", "dogfood.lifecycle_commands"),
                        linkOrInstallRuntime = requireString(lifecycleMap, "link_or_install_runtime", "dogfood.lifecycle_commands"),
                        buildMaintainer = requireString(lifecycleMap, "build_maintainer", "dogfood.lifecycle_commands"),
                        runMaintainerSelfcheck = requireString(lifecycleMap, "run_maintainer_selfcheck", "dogfood.lifecycle_commands"),
                        runMaintainerImprove = requireString(lifecycleMap, "run_maintainer_improve", "dogfood.lifecycle_commands"),
                    ),
                    selfRebuildPolicy = SelfRebuildPolicyConfig(
                        autoRebuildOnDrift = requireBoolean(policyMap, "auto_rebuild_on_drift", "dogfood.self_rebuild_policy"),
                        rerunAfterPatch = requireBoolean(policyMap, "rerun_after_patch", "dogfood.self_rebuild_policy"),
                        maxGenerations = requireInt(policyMap, "max_generations", "dogfood.self_rebuild_policy"),
                        rollbackOnGateFailure = requireBoolean(policyMap, "rollback_on_gate_failure", "dogfood.self_rebuild_policy"),
                    ),
                ),
                rulCodegraphMcp = RulCodegraphMcpConfig(
                    enabled = requireBoolean(codegraphMap, "enabled", "rul_codegraph_mcp"),
                    binaryPath = requireString(codegraphMap, "binary_path", "rul_codegraph_mcp"),
                    bootstrapScript = requireString(codegraphMap, "bootstrap_script", "rul_codegraph_mcp"),
                    ingestLang = requireString(codegraphMap, "ingest_lang", "rul_codegraph_mcp"),
                    receiptPath = requireString(codegraphMap, "receipt_path", "rul_codegraph_mcp"),
                    mandatoryTurn1BlastRadius = requireBoolean(
                        codegraphMap,
                        "mandatory_turn1_blast_radius",
                        "rul_codegraph_mcp",
                    ),
                    blastRadiusK = requireInt(codegraphMap, "blast_radius_k", "rul_codegraph_mcp"),
                    blastRadiusHops = requireInt(codegraphMap, "blast_radius_hops", "rul_codegraph_mcp"),
                    maxBlastRadiusNodes = requireInt(codegraphMap, "max_blast_radius_nodes", "rul_codegraph_mcp"),
                    minCodegraphCalls = requireInt(codegraphMap, "min_codegraph_calls", "rul_codegraph_mcp"),
                    protectedHubPatterns = optionalStringList(codegraphMap, "protected_hub_patterns", "rul_codegraph_mcp"),
                    seedQueries = optionalStringList(codegraphMap, "seed_queries", "rul_codegraph_mcp"),
                ),
                gates = GatesConfig(
                    vitalRequired = requireStringList(gatesMap, "vital_required", "gates"),
                    extendedBlocking = requireStringList(gatesMap, "extended_blocking", "gates"),
                    thresholds = thresholds.toSortedMap(),
                    customGates = customGates,
                ),
                promptCaching = promptCaching,
                contextCompaction = contextCompaction,
            )
        }

        private fun parseIntOverride(value: String, source: String): Int =
            value.trim().toIntOrNull()
                ?: throw IllegalArgumentException("Expected integer for $source, got '$value'")

        private fun parseDoubleOverride(value: String, source: String): Double =
            value.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
                ?: throw IllegalArgumentException("Expected finite number for $source, got '$value'")

        private fun parseBoolOverride(value: String, source: String): Boolean =
            when (value.trim().lowercase()) {
                "true", "1", "yes" -> true
                "false", "0", "no" -> false
                else -> throw IllegalArgumentException("Expected boolean for $source, got '$value'")
            }

        private fun isValidLlmBaseUrl(rawUrl: String): Boolean {
            val uri = runCatching { URI.create(rawUrl.trim()) }.getOrNull() ?: return false
            val host = uri.host?.lowercase() ?: return false
            return when (uri.scheme?.lowercase()) {
                "https" -> host.isNotBlank()
                "http" -> host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
                else -> false
            }
        }

        private fun asMap(value: Any?, ctx: String): Map<String, Any?> {
            require(value is Map<*, *>) { "Expected YAML mapping at $ctx" }
            return value.entries.associate { (k, v) ->
                requireNotNull(k) { "Null key in YAML mapping at $ctx" }.toString() to v
            }
        }

        private fun requireMap(map: Map<String, Any?>, key: String, ctx: String): Map<String, Any?> {
            require(map.containsKey(key)) { "Missing required mapping '$key' at $ctx" }
            return asMap(map[key], "$ctx.$key")
        }

        private fun requireString(map: Map<String, Any?>, key: String, ctx: String): String {
            val value = map[key] ?: throw IllegalArgumentException("Missing required string '$key' at $ctx")
            val text = value.toString()
            require(text.isNotBlank()) { "Field '$key' at $ctx must not be blank" }
            return text
        }

        private fun requireBoolean(map: Map<String, Any?>, key: String, ctx: String): Boolean {
            val value = map[key] ?: throw IllegalArgumentException("Missing required boolean '$key' at $ctx")
            require(value is Boolean) { "Expected boolean for '$key' at $ctx, got ${value::class.simpleName}" }
            return value
        }

        private fun optionalBoolean(map: Map<String, Any?>, key: String, ctx: String, defaultValue: Boolean): Boolean {
            val value = map[key] ?: return defaultValue
            require(value is Boolean) { "Expected boolean for '$key' at $ctx, got ${value::class.simpleName}" }
            return value
        }

        private fun requireInt(map: Map<String, Any?>, key: String, ctx: String): Int {
            val value = map[key] ?: throw IllegalArgumentException("Missing required integer '$key' at $ctx")
            require(value is Number && value.toDouble() % 1.0 == 0.0) {
                "Expected integer for '$key' at $ctx, got $value"
            }
            return value.toInt()
        }

        private fun requireStringList(map: Map<String, Any?>, key: String, ctx: String): List<String> {
            val value = map[key] ?: throw IllegalArgumentException("Missing required list '$key' at $ctx")
            require(value is List<*>) { "Expected list for '$key' at $ctx" }
            return value.map { item ->
                requireNotNull(item) { "Null item in list '$key' at $ctx" }.toString()
            }
        }

        private fun optionalStringList(map: Map<String, Any?>, key: String, ctx: String): List<String> {
            val value = map[key] ?: return emptyList()
            require(value is List<*>) { "Expected list for '$key' at $ctx" }
            return value.map { item ->
                requireNotNull(item) { "Null item in list '$key' at $ctx" }.toString()
            }
        }

        private fun optionalListOfMaps(map: Map<String, Any?>, key: String, ctx: String): List<Map<String, Any?>> {
            val value = map[key] ?: return emptyList()
            require(value is List<*>) { "Expected list for '$key' at $ctx" }
            return value.mapIndexed { idx, item -> asMap(item, "$ctx.$key[$idx]") }
        }
    }
}
