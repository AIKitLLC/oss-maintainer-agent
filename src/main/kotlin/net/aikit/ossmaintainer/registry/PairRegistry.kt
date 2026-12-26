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

import net.aikit.ossmaintainer.config.ContextCompactionSettings
import net.aikit.ossmaintainer.config.PromptCachingSettings
import net.aikit.ossmaintainer.domain.RepoRef
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.nio.file.Files
import java.nio.file.Path

data class GuildChannelConfig(
    val name: String,
    val languageTags: List<String>,
    val includesCrossFrameworkLessons: Boolean,
    val description: String,
)

data class BranchPatterns(
    val sync: String,
    val arcade: String,
    val autoFix: String,
    val issueFix: String,
)

data class LanguageAdapter(
    val key: String,
    val langTag: String,
    val buildTestCmd: String,
    val lintFormatCmd: String,
    val arcadeLanguage: String,
    val arcadeLevels: Map<String, String>,
)

data class VitalGateBuildTest(
    val id: String,
    val description: String,
    val passRequired: Boolean,
)

data class VitalGateLintFormat(
    val id: String,
    val description: String,
    val passRequired: Boolean,
)

data class VitalGateArcadeL1L2(
    val id: String,
    val description: String,
    val maxNewCycles: Int,
    val maxNewHighSmells: Int,
    val minBalancedArchitectureScoreDelta: Double,
)

data class VitalGateArcadeAttest(
    val id: String,
    val description: String,
    val decisionRecord: String,
    val allowedVerdicts: List<String>,
)

data class VitalGateRedteamDoctrine(
    val id: String,
    val description: String,
    val unresolvedSymbols: Int,
    val secretsFound: Int,
    val unmappedClaims: Int,
    val newSmells: Int,
)

data class DefectInvariantGate(
    val key: String,
    val id: String,
    val description: String,
    val passRequired: Boolean,
)

data class VitalGateRulCodegraph(
    val id: String,
    val description: String,
    val receiptFile: String,
    val minCodegraphCalls: Int,
    val mandatoryTurn1BlastRadius: Boolean,
    val passRequired: Boolean,
)

data class VitalGateDogfoodSelfhost(
    val id: String,
    val description: String,
    val passRequired: Boolean,
)

data class VitalGateSelfRebuildRerun(
    val id: String,
    val description: String,
    val rerunAfterPatch: Boolean,
    val rollbackOnGateFailure: Boolean,
    val passRequired: Boolean,
)

data class VitalGatesConfig(
    val buildTest: VitalGateBuildTest,
    val lintFormat: VitalGateLintFormat,
    val arcadeL1L2: VitalGateArcadeL1L2,
    val arcadeAttest: VitalGateArcadeAttest,
    val redteamDoctrine: VitalGateRedteamDoctrine,
    val defectInvariants: Map<String, DefectInvariantGate>,
    val rulCodegraph: VitalGateRulCodegraph,
    val dogfoodSelfhost: VitalGateDogfoodSelfhost,
    val selfRebuildRerun: VitalGateSelfRebuildRerun,
) {
    /** Canonical ordered list of all 12 Vital Gate IDs (5 core + 4 Defect Invariants + 3 Dogfood/Codegraph). */
    fun allGateIds(): List<String> = buildList {
        add(buildTest.id)
        add(lintFormat.id)
        add(arcadeL1L2.id)
        add(arcadeAttest.id)
        add(redteamDoctrine.id)
        defectInvariants.values.forEach { add(it.id) }
        add(rulCodegraph.id)
        add(dogfoodSelfhost.id)
        add(selfRebuildRerun.id)
    }
}

data class ExtendedGateSpec(
    val id: String,
    val description: String,
    val blocking: Boolean,
)

data class ExtendedGatesConfig(
    val publicApiCompat: ExtendedGateSpec,
    val supplychainHygiene: ExtendedGateSpec,
    val customGatePrefix: String,
)

data class RulCodegraphMcpConfig(
    val binaryPath: String,
    val bootstrapScript: String,
    val mandatoryTurn1BlastRadius: Boolean,
    val minCodegraphCalls: Int,
)

data class SelfDogfoodPolicy(
    val autoDetectDrift: Boolean,
    val autoBuildNewRuntime: Boolean,
    val autoRerunOnNewBuild: Boolean,
    val maxGenerations: Int,
    val rollbackOnGateFailure: Boolean,
)

data class StudioMcpConfig(
    val studioOrigin: String,
    val mcpV2Endpoint: String,
    val mcpV2ReadEndpoint: String,
    val oauthCloudStartPath: String,
    val oauthCloudPollPath: String,
    val nonFriction1ClickOauth: Boolean,
    val mandatoryOrgProjectScope: Boolean,
    val inboundServerName: String,
    val registrationReceipt: String,
    val exposedTools: List<String>,
)

data class LlmProviderConfig(
    val provider: String,
    val baseUrl: String,
    val defaultModel: String,
    val modelChain: List<String>,
    val apiKeyEnvs: List<String>,
    val modelsEnv: String,
    val maxOutputTokens: Int,
    val omitJsonObjectResponseFormat: Boolean,
)

data class ForkAutoMergePolicy(
    val enabled: Boolean,
    val targetScope: String,
    val allowedBranchPatterns: List<String>,
    val requiredVitalGatesPassRate: Double,
)

data class MergePolicy(
    val forkInternalAutoMerge: ForkAutoMergePolicy,
    val upstreamAutomation: Boolean,
    val upstreamApprover: String,
    val workflowTriggers: List<String>,
    val allowCronSchedule: Boolean,
)

data class ExcludedIssue(
    val number: Int,
    val state: String,
    val closedAt: String,
    val title: String,
    val reason: String,
)

data class PairStatePaths(
    val metrics: String,
    val lessons: String,
    val xrefIndex: String,
    val benchmarksDir: String,
)

data class AdapterOverrides(
    val buildTestCmd: String? = null,
    val lintFormatCmd: String? = null,
)

data class RepoPair(
    val id: String,
    val language: String,
    val langTag: String,
    val upstreamRepo: String,
    val upstreamDefaultBranch: String,
    val forkRepo: String,
    val forkDefaultBranch: String,
    val maintainerRepo: String,
    val referencePair: Boolean,
    val guild: List<String>,
    val targetIssues: List<Int>,
    val excludedClosedIssues: List<ExcludedIssue>,
    val maintainerConfig: String,
    val runtimeManifest: String,
    val codegraphReceipt: String,
    val customGates: List<String>,
    val statePaths: PairStatePaths,
    val buildFiles: List<String>,
    val adapterOverrides: AdapterOverrides = AdapterOverrides(),
    val notes: String = "",
)

/**
 * Loader and strict validator for `registry.yaml`, the single Source of Truth for the
 * 7 multi-repo upstream/fork pairs, language adapters, 12 Vital Gates, Extended & Custom
 * Gates, `rul-codegraph` MCP config, self-dogfooding policy, AI Kit Studio MCP v2 config,
 * default DeepSeek Flash LLM provider config, Guild channels, state paths, branch patterns,
 * and merge/upstream governance policy.
 *
 * Uses SnakeYAML's [SafeConstructor] (transitive compile dependency via `spring-boot-starter`)
 * so no custom classes can ever be instantiated during YAML parsing.
 */
data class PairRegistry(
    val schemaVersion: String,
    val sevenAxes: List<String>,
    val guildChannels: List<GuildChannelConfig>,
    val branchPatterns: BranchPatterns,
    val languageAdapters: Map<String, LanguageAdapter>,
    val vitalGates: VitalGatesConfig,
    val extendedGates: ExtendedGatesConfig,
    val rulCodegraphMcp: RulCodegraphMcpConfig,
    val selfDogfoodPolicy: SelfDogfoodPolicy,
    val studioMcp: StudioMcpConfig,
    val llmProvider: LlmProviderConfig,
    val mergePolicy: MergePolicy,
    val pairs: List<RepoPair>,
    val promptCaching: PromptCachingSettings = PromptCachingSettings(),
    val contextCompaction: ContextCompactionSettings = ContextCompactionSettings(),
) {
    fun pairById(id: String): RepoPair =
        pairs.firstOrNull { it.id == id }
            ?: throw NoSuchElementException("Unknown pair id '$id' in registry.yaml")

    fun pairsByLangTag(langTag: String): List<RepoPair> =
        pairs.filter { it.langTag == langTag }

    fun pairsForGuild(guildName: String): List<RepoPair> =
        pairs.filter { guildName in it.guild }

    fun adapterFor(pair: RepoPair): LanguageAdapter =
        languageAdapters[pair.language]
            ?: throw NoSuchElementException("Unknown language adapter '${pair.language}' for pair '${pair.id}'")

    fun effectiveBuildTestCmd(pair: RepoPair): String =
        pair.adapterOverrides.buildTestCmd?.takeIf { it.isNotBlank() } ?: adapterFor(pair).buildTestCmd

    fun effectiveLintFormatCmd(pair: RepoPair): String =
        pair.adapterOverrides.lintFormatCmd?.takeIf { it.isNotBlank() } ?: adapterFor(pair).lintFormatCmd

    fun isUpstreamRepo(repoFullName: String): Boolean =
        pairs.any { it.upstreamRepo.equals(repoFullName.trim(), ignoreCase = true) }

    fun isForkRepo(repoFullName: String): Boolean =
        pairs.any { it.forkRepo.equals(repoFullName.trim(), ignoreCase = true) }

    /**
     * Fork internal auto-merge is permitted ONLY on a registered fork repo (never upstream),
     * ONLY on branches matching `fork_internal_auto_merge.allowed_branch_patterns`
     * (`auto/arcade-*` or `auto/fix-*`), and ONLY when 100% of Vital Gates pass.
     */
    fun canAutoMergeOnFork(
        targetRepo: String,
        branchName: String,
        vitalGatesPassRate: Double,
    ): Boolean {
        val policy = mergePolicy.forkInternalAutoMerge
        if (!policy.enabled) return false
        if (policy.targetScope != "fork_only") return false
        val normalizedRepo = targetRepo.trim()
        if (isUpstreamRepo(normalizedRepo) || !isForkRepo(normalizedRepo)) return false
        if (vitalGatesPassRate.isNaN() || vitalGatesPassRate < policy.requiredVitalGatesPassRate) return false
        val normalizedBranch = branchName.trim()
        return policy.allowedBranchPatterns.any { matchesBranchPrefixGlob(it, normalizedBranch) }
    }

    fun validate(): List<String> {
        val errors = mutableListOf<String>()

        if (schemaVersion != EXPECTED_SCHEMA_VERSION) {
            errors += "schema_version must be '$EXPECTED_SCHEMA_VERSION', got '$schemaVersion'"
        }
        if (sevenAxes != EXPECTED_SEVEN_AXES) {
            errors += "seven_axes must be $EXPECTED_SEVEN_AXES, got $sevenAxes"
        }

        val definedGuilds = guildChannels.map { it.name }.toSet()
        if (definedGuilds != EXPECTED_GUILDS) {
            errors += "guild_channels must define $EXPECTED_GUILDS, got $definedGuilds"
        }
        guildChannels.forEach { channel ->
            if (!channel.includesCrossFrameworkLessons) {
                errors += "guild_channel '${channel.name}' must include cross-framework lessons"
            }
            if ("ALL" !in channel.languageTags) {
                errors += "guild_channel '${channel.name}' must include 'ALL' language tag for PROB-ALL-* bridging"
            }
        }

        if (branchPatterns.sync != "sync/upstream-*") {
            errors += "branch_patterns.sync must be 'sync/upstream-*', got '${branchPatterns.sync}'"
        }
        if (branchPatterns.arcade != "auto/arcade-*") {
            errors += "branch_patterns.arcade must be 'auto/arcade-*', got '${branchPatterns.arcade}'"
        }
        if (branchPatterns.autoFix != "auto/fix-*") {
            errors += "branch_patterns.auto_fix must be 'auto/fix-*', got '${branchPatterns.autoFix}'"
        }
        if (branchPatterns.issueFix != "fix/issue-<n>-<slug>") {
            errors += "branch_patterns.issue_fix must be 'fix/issue-<n>-<slug>', got '${branchPatterns.issueFix}'"
        }

        if (languageAdapters.keys != EXPECTED_LANGUAGES) {
            errors += "language_adapters must define $EXPECTED_LANGUAGES, got ${languageAdapters.keys}"
        }
        languageAdapters.forEach { (key, adapter) ->
            val expectedArcade = EXPECTED_ARCADE_LANGUAGES[key]
            if (expectedArcade != null && adapter.arcadeLanguage != expectedArcade) {
                errors += "language_adapters.$key.arcade_language must be '$expectedArcade', got '${adapter.arcadeLanguage}'"
            }
            if (adapter.buildTestCmd.isBlank()) errors += "language_adapters.$key.build_test_cmd must not be blank"
            if (adapter.lintFormatCmd.isBlank()) errors += "language_adapters.$key.lint_format_cmd must not be blank"
            if (adapter.arcadeLevels.keys != setOf("L1", "L2")) {
                errors += "language_adapters.$key.arcade_levels must define L1 and L2"
            }
        }

        validateVitalGates(errors)
        validateExtendedAndDogfoodPolicies(errors)
        validateStudioMcp(errors)
        validateLlmProvider(errors)
        errors += promptCaching.validate("prompt_caching")
        errors += contextCompaction.validate("context_compaction")
        validateMergePolicy(errors)
        validatePairs(definedGuilds, errors)

        return errors
    }

    fun requireValid(): PairRegistry {
        val errors = validate()
        require(errors.isEmpty()) {
            "Invalid registry.yaml (${errors.size} violation(s)):\n- ${errors.joinToString("\n- ")}"
        }
        return this
    }

    private fun validateVitalGates(errors: MutableList<String>) {
        if (vitalGates.buildTest.id != "GATE-BUILD-TEST" || !vitalGates.buildTest.passRequired) {
            errors += "vital_gates.build_test must be GATE-BUILD-TEST with pass_required=true"
        }
        if (vitalGates.lintFormat.id != "GATE-LINT-FORMAT" || !vitalGates.lintFormat.passRequired) {
            errors += "vital_gates.lint_format must be GATE-LINT-FORMAT with pass_required=true"
        }
        val arcade = vitalGates.arcadeL1L2
        if (arcade.id != "GATE-ARCADE-L1-L2" ||
            arcade.maxNewCycles != 0 ||
            arcade.maxNewHighSmells != 0 ||
            arcade.minBalancedArchitectureScoreDelta < 0.0
        ) {
            errors += "vital_gates.arcade_l1_l2 must enforce GATE-ARCADE-L1-L2 with 0 new cycles, 0 new high smells, >=0.0 score delta"
        }
        val attest = vitalGates.arcadeAttest
        if (attest.id != "GATE-ARCADE-ATTEST" ||
            attest.decisionRecord != "decision-record.json" ||
            attest.allowedVerdicts != listOf("pass")
        ) {
            errors += "vital_gates.arcade_attest must enforce GATE-ARCADE-ATTEST with decision-record.json and allowed_verdicts=['pass']"
        }
        val doctrine = vitalGates.redteamDoctrine
        if (doctrine.id != "GATE-REDTEAM-DOCTRINE" ||
            doctrine.unresolvedSymbols != 0 ||
            doctrine.secretsFound != 0 ||
            doctrine.unmappedClaims != 0 ||
            doctrine.newSmells != 0
        ) {
            errors += "vital_gates.redteam_doctrine must enforce zero unresolvedSymbols/secretsFound/unmappedClaims/newSmells"
        }
        val actualDefectIds = vitalGates.defectInvariants.values.map { it.id }.toSet()
        if (actualDefectIds != EXPECTED_DEFECT_GATE_IDS) {
            errors += "vital_gates.defect_invariants must define $EXPECTED_DEFECT_GATE_IDS, got $actualDefectIds"
        }
        vitalGates.defectInvariants.forEach { (key, gate) ->
            if (!gate.passRequired) {
                errors += "vital_gates.defect_invariants.$key must have pass_required=true"
            }
        }
        val cg = vitalGates.rulCodegraph
        if (cg.id != "GATE-RUL-CODEGRAPH" ||
            cg.receiptFile != "codegraph-receipt.json" ||
            cg.minCodegraphCalls < 1 ||
            !cg.mandatoryTurn1BlastRadius ||
            !cg.passRequired
        ) {
            errors += "vital_gates.rul_codegraph must enforce GATE-RUL-CODEGRAPH with codegraph-receipt.json, min_codegraph_calls>=1, mandatory_turn1_blast_radius=true, pass_required=true"
        }
        if (vitalGates.dogfoodSelfhost.id != "GATE-DOGFOOD-SELFHOST" || !vitalGates.dogfoodSelfhost.passRequired) {
            errors += "vital_gates.dogfood_selfhost must be GATE-DOGFOOD-SELFHOST with pass_required=true"
        }
        val rebuild = vitalGates.selfRebuildRerun
        if (rebuild.id != "GATE-SELF-REBUILD-RERUN" ||
            !rebuild.rerunAfterPatch ||
            !rebuild.rollbackOnGateFailure ||
            !rebuild.passRequired
        ) {
            errors += "vital_gates.self_rebuild_rerun must enforce GATE-SELF-REBUILD-RERUN with rerun_after_patch=true, rollback_on_gate_failure=true, pass_required=true"
        }
        if (vitalGates.allGateIds().toSet() != EXPECTED_ALL_VITAL_GATE_IDS) {
            errors += "vital_gates must expose all 12 canonical Vital Gate IDs $EXPECTED_ALL_VITAL_GATE_IDS, got ${vitalGates.allGateIds()}"
        }
    }

    private fun validateExtendedAndDogfoodPolicies(errors: MutableList<String>) {
        if (extendedGates.publicApiCompat.id != "GATE-PUBLIC-API-COMPAT" || !extendedGates.publicApiCompat.blocking) {
            errors += "extended_gates.public_api_compat must be GATE-PUBLIC-API-COMPAT with blocking=true"
        }
        if (extendedGates.supplychainHygiene.id != "GATE-SUPPLYCHAIN-HYGIENE" || !extendedGates.supplychainHygiene.blocking) {
            errors += "extended_gates.supplychain_hygiene must be GATE-SUPPLYCHAIN-HYGIENE with blocking=true"
        }
        if (extendedGates.customGatePrefix != "GATE-CUSTOM-") {
            errors += "extended_gates.custom_gate_prefix must be 'GATE-CUSTOM-', got '${extendedGates.customGatePrefix}'"
        }

        if (rulCodegraphMcp.binaryPath != "~/.local/bin/rulite-mcp") {
            errors += "rul_codegraph_mcp.binary_path must be '~/.local/bin/rulite-mcp', got '${rulCodegraphMcp.binaryPath}'"
        }
        if (rulCodegraphMcp.bootstrapScript != "scripts/build-rulite-mcp.sh") {
            errors += "rul_codegraph_mcp.bootstrap_script must be 'scripts/build-rulite-mcp.sh', got '${rulCodegraphMcp.bootstrapScript}'"
        }
        if (!rulCodegraphMcp.mandatoryTurn1BlastRadius) {
            errors += "rul_codegraph_mcp.mandatory_turn1_blast_radius must be true"
        }
        if (rulCodegraphMcp.minCodegraphCalls < 2) {
            errors += "rul_codegraph_mcp.min_codegraph_calls must be >= 2"
        }

        if (!selfDogfoodPolicy.autoDetectDrift) {
            errors += "self_dogfood_policy.auto_detect_drift must be true"
        }
        if (!selfDogfoodPolicy.autoBuildNewRuntime) {
            errors += "self_dogfood_policy.auto_build_new_runtime must be true"
        }
        if (!selfDogfoodPolicy.autoRerunOnNewBuild) {
            errors += "self_dogfood_policy.auto_rerun_on_new_build must be true"
        }
        if (selfDogfoodPolicy.maxGenerations < 2) {
            errors += "self_dogfood_policy.max_generations must be >= 2"
        }
        if (!selfDogfoodPolicy.rollbackOnGateFailure) {
            errors += "self_dogfood_policy.rollback_on_gate_failure must be true"
        }
    }

    private fun validateStudioMcp(errors: MutableList<String>) {
        if (!studioMcp.studioOrigin.startsWith("https://")) {
            errors += "studio_mcp.studio_origin must use https://, got '${studioMcp.studioOrigin}'"
        }
        if (studioMcp.mcpV2Endpoint != "/mcp/v2") {
            errors += "studio_mcp.mcp_v2_endpoint must be '/mcp/v2', got '${studioMcp.mcpV2Endpoint}'"
        }
        if (studioMcp.mcpV2ReadEndpoint != "/mcp/v2/read") {
            errors += "studio_mcp.mcp_v2_read_endpoint must be '/mcp/v2/read', got '${studioMcp.mcpV2ReadEndpoint}'"
        }
        if (studioMcp.oauthCloudStartPath != "/oauth/cloud/start") {
            errors += "studio_mcp.oauth_cloud_start_path must be '/oauth/cloud/start', got '${studioMcp.oauthCloudStartPath}'"
        }
        if (studioMcp.oauthCloudPollPath != "/oauth/cloud/poll") {
            errors += "studio_mcp.oauth_cloud_poll_path must be '/oauth/cloud/poll', got '${studioMcp.oauthCloudPollPath}'"
        }
        if (!studioMcp.nonFriction1ClickOauth) {
            errors += "studio_mcp.non_friction_1click_oauth must be true (BP-M10)"
        }
        if (!studioMcp.mandatoryOrgProjectScope) {
            errors += "studio_mcp.mandatory_org_project_scope must be true (ADR-025)"
        }
        if (studioMcp.inboundServerName != EXPECTED_STUDIO_MCP_SERVER_NAME) {
            errors += "studio_mcp.inbound_server_name must be '$EXPECTED_STUDIO_MCP_SERVER_NAME', got '${studioMcp.inboundServerName}'"
        }
        if (studioMcp.registrationReceipt != EXPECTED_STUDIO_MCP_RECEIPT) {
            errors += "studio_mcp.registration_receipt must be '$EXPECTED_STUDIO_MCP_RECEIPT', got '${studioMcp.registrationReceipt}'"
        }
        if (studioMcp.exposedTools.toSet() != EXPECTED_STUDIO_MCP_TOOLS.toSet() ||
            studioMcp.exposedTools.size != EXPECTED_STUDIO_MCP_TOOLS.size
        ) {
            errors += "studio_mcp.exposed_tools must be $EXPECTED_STUDIO_MCP_TOOLS, got ${studioMcp.exposedTools}"
        }
    }

    private fun validateLlmProvider(errors: MutableList<String>) {
        if (llmProvider.provider != "deepseek") {
            errors += "llm_provider.provider must be 'deepseek', got '${llmProvider.provider}'"
        }
        if (!llmProvider.baseUrl.startsWith("https://")) {
            errors += "llm_provider.base_url must use https://, got '${llmProvider.baseUrl}'"
        }
        if (llmProvider.defaultModel != "deepseek-flash") {
            errors += "llm_provider.default_model must be 'deepseek-flash', got '${llmProvider.defaultModel}'"
        }
        if (llmProvider.modelChain.isEmpty() || llmProvider.modelChain.first() != llmProvider.defaultModel) {
            errors += "llm_provider.model_chain must be non-empty and start with default_model '${llmProvider.defaultModel}'"
        }
        if (!llmProvider.apiKeyEnvs.contains("DEEPSEEK_API_KEY")) {
            errors += "llm_provider.api_key_envs must include DEEPSEEK_API_KEY, got ${llmProvider.apiKeyEnvs}"
        }
        if (llmProvider.modelsEnv != "OSM_DEEPSEEK_MODELS") {
            errors += "llm_provider.models_env must be 'OSM_DEEPSEEK_MODELS', got '${llmProvider.modelsEnv}'"
        }
        if (llmProvider.maxOutputTokens <= 0) {
            errors += "llm_provider.max_output_tokens must be > 0, got ${llmProvider.maxOutputTokens}"
        }
        if (!llmProvider.omitJsonObjectResponseFormat) {
            errors += "llm_provider.omit_json_object_response_format must be true"
        }
    }

    private fun validateMergePolicy(errors: MutableList<String>) {
        val autoMerge = mergePolicy.forkInternalAutoMerge
        if (autoMerge.targetScope != "fork_only") {
            errors += "merge_policy.fork_internal_auto_merge.target_scope must be 'fork_only'"
        }
        if (autoMerge.allowedBranchPatterns.toSet() != EXPECTED_AUTO_MERGE_BRANCHES) {
            errors += "merge_policy.fork_internal_auto_merge.allowed_branch_patterns must be $EXPECTED_AUTO_MERGE_BRANCHES"
        }
        if (autoMerge.requiredVitalGatesPassRate != 1.0) {
            errors += "merge_policy.fork_internal_auto_merge.required_vital_gates_pass_rate must be 1.0"
        }
        if (mergePolicy.upstreamAutomation) {
            errors += "merge_policy.upstream_automation must be false (upstream actions are never automated)"
        }
        if (mergePolicy.upstreamApprover != EXPECTED_UPSTREAM_APPROVER) {
            errors += "merge_policy.upstream_approver must be '$EXPECTED_UPSTREAM_APPROVER'"
        }
        if (mergePolicy.workflowTriggers != listOf("workflow_dispatch")) {
            errors += "merge_policy.workflow_triggers must be ['workflow_dispatch'], got ${mergePolicy.workflowTriggers}"
        }
        if (mergePolicy.allowCronSchedule) {
            errors += "merge_policy.allow_cron_schedule must be false"
        }
    }

    private fun validatePairs(definedGuilds: Set<String>, errors: MutableList<String>) {
        val seenIds = mutableSetOf<String>()
        pairs.forEach { pair ->
            if (!seenIds.add(pair.id)) {
                errors += "Duplicate pair id '${pair.id}'"
            }
            val upstreamParsed = runCatching { RepoRef.parse(pair.upstreamRepo) }.getOrNull()
            val forkParsed = runCatching { RepoRef.parse(pair.forkRepo) }.getOrNull()
            if (upstreamParsed == null) {
                errors += "Pair '${pair.id}' has invalid upstream_repo '${pair.upstreamRepo}'"
            }
            if (forkParsed == null) {
                errors += "Pair '${pair.id}' has invalid fork_repo '${pair.forkRepo}'"
            }
            if (runCatching { RepoRef.parse(pair.maintainerRepo) }.isFailure) {
                errors += "Pair '${pair.id}' has invalid maintainer_repo '${pair.maintainerRepo}'"
            }
            if (pair.upstreamRepo.equals(pair.forkRepo, ignoreCase = true)) {
                errors += "Pair '${pair.id}' upstream_repo and fork_repo must differ"
            }
            val adapter = languageAdapters[pair.language]
            if (adapter == null) {
                errors += "Pair '${pair.id}' references unknown language '${pair.language}'"
            } else if (pair.langTag != adapter.langTag) {
                errors += "Pair '${pair.id}' lang_tag '${pair.langTag}' does not match adapter lang_tag '${adapter.langTag}'"
            }
            if (pair.guild.isEmpty() || pair.guild.any { it !in definedGuilds }) {
                errors += "Pair '${pair.id}' references undefined guild channel in ${pair.guild}"
            }
            val expectedMaintainerConfig = "maintainers/${pair.id}/maintainer.yaml"
            if (pair.maintainerConfig != expectedMaintainerConfig) {
                errors += "Pair '${pair.id}' maintainer_config must be '$expectedMaintainerConfig'"
            }
            val expectedBase = "triage-state/${pair.id}"
            if (pair.runtimeManifest != "$expectedBase/runtime-manifest.json") {
                errors += "Pair '${pair.id}' runtime_manifest must be '$expectedBase/runtime-manifest.json'"
            }
            if (pair.codegraphReceipt != "$expectedBase/benchmarks/codegraph-receipt.json") {
                errors += "Pair '${pair.id}' codegraph_receipt must be '$expectedBase/benchmarks/codegraph-receipt.json'"
            }
            pair.customGates.forEach { gateId ->
                if (!CUSTOM_GATE_REGEX.matches(gateId)) {
                    errors += "Pair '${pair.id}' custom_gates entry '$gateId' must match ${CUSTOM_GATE_REGEX.pattern}"
                }
            }
            if (pair.statePaths.metrics != "$expectedBase/metrics.jsonl") {
                errors += "Pair '${pair.id}' state_paths.metrics must be '$expectedBase/metrics.jsonl'"
            }
            if (pair.statePaths.lessons != "$expectedBase/lessons.json") {
                errors += "Pair '${pair.id}' state_paths.lessons must be '$expectedBase/lessons.json'"
            }
            if (pair.statePaths.xrefIndex != "$expectedBase/xref-index.json") {
                errors += "Pair '${pair.id}' state_paths.xref_index must be '$expectedBase/xref-index.json'"
            }
            if (pair.statePaths.benchmarksDir != "$expectedBase/benchmarks") {
                errors += "Pair '${pair.id}' state_paths.benchmarks_dir must be '$expectedBase/benchmarks'"
            }
            val excludedNums = pair.excludedClosedIssues.map { it.number }.toSet()
            val overlap = pair.targetIssues.intersect(excludedNums)
            if (overlap.isNotEmpty()) {
                errors += "Pair '${pair.id}' lists issue(s) $overlap in both target_issues and excluded_closed_issues"
            }
            pair.excludedClosedIssues.forEach { excl ->
                if (excl.state != "closed") {
                    errors += "Pair '${pair.id}' excluded_closed_issues entry #${excl.number} must have state='closed'"
                }
            }
        }

        val actualIds = pairs.map { it.id }.toSet()
        if (actualIds != EXPECTED_PAIR_IDS) {
            errors += "pairs must contain exactly $EXPECTED_PAIR_IDS, got $actualIds"
        }
        val refs = pairs.filter { it.referencePair }.map { it.id }
        if (refs != listOf("embabel-agent")) {
            errors += "Exactly one reference_pair ['embabel-agent'] is required, got $refs"
        }
    }

    companion object {
        const val EXPECTED_SCHEMA_VERSION = "1.0"
        const val EXPECTED_GUILD_JVM_CROSS = "OSS/Agent-Harness Guild (JVM+Cross)"
        const val EXPECTED_GUILD_TS_PY_CROSS = "OSS/Agent-Harness Guild (TS+Py+Cross)"
        const val EXPECTED_UPSTREAM_APPROVER = "tuannx"
        const val EXPECTED_STUDIO_MCP_SERVER_NAME = "oss-maintainer-mcp"
        const val EXPECTED_STUDIO_MCP_RECEIPT = "triage-state/studio-mcp-registration.json"

        val EXPECTED_STUDIO_MCP_TOOLS = listOf(
            "osm.list_pairs",
            "osm.detect_drift",
            "osm.run_dogfood_selfcheck",
            "osm.self_rebuild_rerun",
            "osm.cross_compare",
            "osm.query_lessons",
        )
        val CUSTOM_GATE_REGEX = Regex("^GATE-CUSTOM-[A-Z0-9-]+$")
        val EXPECTED_SEVEN_AXES = listOf("WHY", "SKY", "Goals", "Rules", "Gates", "Arch", "Sec")
        val EXPECTED_GUILDS = setOf(EXPECTED_GUILD_JVM_CROSS, EXPECTED_GUILD_TS_PY_CROSS)
        val EXPECTED_LANGUAGES = setOf("jvm-kotlin", "jvm-java", "typescript", "python")
        val EXPECTED_ARCADE_LANGUAGES = mapOf(
            "jvm-kotlin" to "kotlin",
            "jvm-java" to "java",
            "typescript" to "typescript",
            "python" to "python",
        )
        val EXPECTED_PAIR_IDS = setOf(
            "embabel-agent",
            "spring-ai",
            "adk-java",
            "cloudflare-agents",
            "wayflow",
            "agent-spec",
            "openbot",
        )
        val EXPECTED_AUTO_MERGE_BRANCHES = setOf("auto/arcade-*", "auto/fix-*")
        val EXPECTED_DEFECT_GATE_IDS = setOf(
            "GATE-DEFECT-PERSISTENCE-SYMMETRY",
            "GATE-DEFECT-MULTIPASS-GUARD",
            "GATE-DEFECT-EXCEPTION-CONTRACT",
            "GATE-DEFECT-OBSERVABILITY-TRAJECTORY",
        )
        val EXPECTED_ALL_VITAL_GATE_IDS = setOf(
            "GATE-BUILD-TEST",
            "GATE-LINT-FORMAT",
            "GATE-ARCADE-L1-L2",
            "GATE-ARCADE-ATTEST",
            "GATE-REDTEAM-DOCTRINE",
            "GATE-DEFECT-PERSISTENCE-SYMMETRY",
            "GATE-DEFECT-MULTIPASS-GUARD",
            "GATE-DEFECT-EXCEPTION-CONTRACT",
            "GATE-DEFECT-OBSERVABILITY-TRAJECTORY",
            "GATE-RUL-CODEGRAPH",
            "GATE-DOGFOOD-SELFHOST",
            "GATE-SELF-REBUILD-RERUN",
        )

        fun load(path: Path = Path.of("registry.yaml")): PairRegistry {
            require(Files.isRegularFile(path)) { "Registry file not found: ${path.toAbsolutePath()}" }
            return parse(Files.readString(path)).requireValid()
        }

        fun parse(yamlContent: String): PairRegistry {
            val loaderOptions = LoaderOptions().apply {
                isAllowDuplicateKeys = false
                maxAliasesForCollections = 50
            }
            val yaml = Yaml(SafeConstructor(loaderOptions))
            val root = asMap(yaml.load<Any>(yamlContent), "root")

            val schemaVersion = requireString(root, "schema_version", "root")
            val sevenAxes = requireStringList(root, "seven_axes", "root")
            val guildChannels = requireListOfMaps(root, "guild_channels", "root").mapIndexed { idx, map ->
                val ctx = "guild_channels[$idx]"
                GuildChannelConfig(
                    name = requireString(map, "name", ctx),
                    languageTags = requireStringList(map, "language_tags", ctx),
                    includesCrossFrameworkLessons = requireBoolean(map, "includes_cross_framework_lessons", ctx),
                    description = requireString(map, "description", ctx),
                )
            }

            val bpMap = requireMap(root, "branch_patterns", "root")
            val branchPatterns = BranchPatterns(
                sync = requireString(bpMap, "sync", "branch_patterns"),
                arcade = requireString(bpMap, "arcade", "branch_patterns"),
                autoFix = requireString(bpMap, "auto_fix", "branch_patterns"),
                issueFix = requireString(bpMap, "issue_fix", "branch_patterns"),
            )

            val adaptersMap = requireMap(root, "language_adapters", "root")
            val languageAdapters = linkedMapOf<String, LanguageAdapter>()
            adaptersMap.forEach { (key, value) ->
                val ctx = "language_adapters.$key"
                val m = asMap(value, ctx)
                val levelsRaw = requireMap(m, "arcade_levels", ctx)
                val levels = linkedMapOf<String, String>()
                levelsRaw.forEach { (lk, lv) -> levels[lk] = lv?.toString().orEmpty() }
                languageAdapters[key] = LanguageAdapter(
                    key = key,
                    langTag = requireString(m, "lang_tag", ctx),
                    buildTestCmd = requireString(m, "build_test_cmd", ctx),
                    lintFormatCmd = requireString(m, "lint_format_cmd", ctx),
                    arcadeLanguage = requireString(m, "arcade_language", ctx),
                    arcadeLevels = levels,
                )
            }

            val vitalGates = parseVitalGates(requireMap(root, "vital_gates", "root"))
            val extendedGates = parseExtendedGates(requireMap(root, "extended_gates", "root"))
            val rulCodegraphMcp = parseRulCodegraphMcp(requireMap(root, "rul_codegraph_mcp", "root"))
            val selfDogfoodPolicy = parseSelfDogfoodPolicy(requireMap(root, "self_dogfood_policy", "root"))
            val studioMcp = parseStudioMcp(requireMap(root, "studio_mcp", "root"))
            val llmProvider = parseLlmProvider(requireMap(root, "llm_provider", "root"))
            val promptCaching = PromptCachingSettings.fromYamlMap(
                requireMap(root, "prompt_caching", "root"),
                "prompt_caching",
            )
            val contextCompaction = ContextCompactionSettings.fromYamlMap(
                requireMap(root, "context_compaction", "root"),
                "context_compaction",
            )
            val mergePolicy = parseMergePolicy(requireMap(root, "merge_policy", "root"))

            val pairs = requireListOfMaps(root, "pairs", "root").mapIndexed { idx, m ->
                val ctx = "pairs[$idx]"
                val stateMap = requireMap(m, "state_paths", ctx)
                val excluded = optionalListOfMaps(m, "excluded_closed_issues", ctx).mapIndexed { eIdx, em ->
                    val eCtx = "$ctx.excluded_closed_issues[$eIdx]"
                    ExcludedIssue(
                        number = requireInt(em, "number", eCtx),
                        state = requireString(em, "state", eCtx),
                        closedAt = requireString(em, "closed_at", eCtx),
                        title = requireString(em, "title", eCtx),
                        reason = requireString(em, "reason", eCtx),
                    )
                }
                val overridesMap = m["adapter_overrides"]?.let { asMap(it, "$ctx.adapter_overrides") }
                RepoPair(
                    id = requireString(m, "id", ctx),
                    language = requireString(m, "language", ctx),
                    langTag = requireString(m, "lang_tag", ctx),
                    upstreamRepo = requireString(m, "upstream_repo", ctx),
                    upstreamDefaultBranch = requireString(m, "upstream_default_branch", ctx),
                    forkRepo = requireString(m, "fork_repo", ctx),
                    forkDefaultBranch = requireString(m, "fork_default_branch", ctx),
                    maintainerRepo = requireString(m, "maintainer_repo", ctx),
                    referencePair = requireBoolean(m, "reference_pair", ctx),
                    guild = requireStringList(m, "guild", ctx),
                    targetIssues = optionalIntList(m, "target_issues", ctx),
                    excludedClosedIssues = excluded,
                    maintainerConfig = requireString(m, "maintainer_config", ctx),
                    runtimeManifest = requireString(m, "runtime_manifest", ctx),
                    codegraphReceipt = requireString(m, "codegraph_receipt", ctx),
                    customGates = optionalStringList(m, "custom_gates", ctx),
                    statePaths = PairStatePaths(
                        metrics = requireString(stateMap, "metrics", "$ctx.state_paths"),
                        lessons = requireString(stateMap, "lessons", "$ctx.state_paths"),
                        xrefIndex = requireString(stateMap, "xref_index", "$ctx.state_paths"),
                        benchmarksDir = requireString(stateMap, "benchmarks_dir", "$ctx.state_paths"),
                    ),
                    buildFiles = optionalStringList(m, "build_files", ctx),
                    adapterOverrides = AdapterOverrides(
                        buildTestCmd = overridesMap?.get("build_test_cmd")?.toString(),
                        lintFormatCmd = overridesMap?.get("lint_format_cmd")?.toString(),
                    ),
                    notes = m["notes"]?.toString().orEmpty(),
                )
            }

            return PairRegistry(
                schemaVersion = schemaVersion,
                sevenAxes = sevenAxes,
                guildChannels = guildChannels,
                branchPatterns = branchPatterns,
                languageAdapters = languageAdapters,
                vitalGates = vitalGates,
                extendedGates = extendedGates,
                rulCodegraphMcp = rulCodegraphMcp,
                selfDogfoodPolicy = selfDogfoodPolicy,
                studioMcp = studioMcp,
                llmProvider = llmProvider,
                mergePolicy = mergePolicy,
                pairs = pairs,
                promptCaching = promptCaching,
                contextCompaction = contextCompaction,
            )
        }

        private fun parseVitalGates(m: Map<String, Any?>): VitalGatesConfig {
            val bt = requireMap(m, "build_test", "vital_gates")
            val lf = requireMap(m, "lint_format", "vital_gates")
            val al = requireMap(m, "arcade_l1_l2", "vital_gates")
            val aa = requireMap(m, "arcade_attest", "vital_gates")
            val rd = requireMap(m, "redteam_doctrine", "vital_gates")
            val diRaw = requireMap(m, "defect_invariants", "vital_gates")
            val cg = requireMap(m, "rul_codegraph", "vital_gates")
            val df = requireMap(m, "dogfood_selfhost", "vital_gates")
            val sr = requireMap(m, "self_rebuild_rerun", "vital_gates")
            val defectInvariants = linkedMapOf<String, DefectInvariantGate>()
            diRaw.forEach { (key, value) ->
                val ctx = "vital_gates.defect_invariants.$key"
                val dm = asMap(value, ctx)
                defectInvariants[key] = DefectInvariantGate(
                    key = key,
                    id = requireString(dm, "id", ctx),
                    description = requireString(dm, "description", ctx),
                    passRequired = requireBoolean(dm, "pass_required", ctx),
                )
            }
            return VitalGatesConfig(
                buildTest = VitalGateBuildTest(
                    id = requireString(bt, "id", "vital_gates.build_test"),
                    description = requireString(bt, "description", "vital_gates.build_test"),
                    passRequired = requireBoolean(bt, "pass_required", "vital_gates.build_test"),
                ),
                lintFormat = VitalGateLintFormat(
                    id = requireString(lf, "id", "vital_gates.lint_format"),
                    description = requireString(lf, "description", "vital_gates.lint_format"),
                    passRequired = requireBoolean(lf, "pass_required", "vital_gates.lint_format"),
                ),
                arcadeL1L2 = VitalGateArcadeL1L2(
                    id = requireString(al, "id", "vital_gates.arcade_l1_l2"),
                    description = requireString(al, "description", "vital_gates.arcade_l1_l2"),
                    maxNewCycles = requireInt(al, "max_new_cycles", "vital_gates.arcade_l1_l2"),
                    maxNewHighSmells = requireInt(al, "max_new_high_smells", "vital_gates.arcade_l1_l2"),
                    minBalancedArchitectureScoreDelta = requireDouble(
                        al,
                        "min_balanced_architecture_score_delta",
                        "vital_gates.arcade_l1_l2",
                    ),
                ),
                arcadeAttest = VitalGateArcadeAttest(
                    id = requireString(aa, "id", "vital_gates.arcade_attest"),
                    description = requireString(aa, "description", "vital_gates.arcade_attest"),
                    decisionRecord = requireString(aa, "decision_record", "vital_gates.arcade_attest"),
                    allowedVerdicts = requireStringList(aa, "allowed_verdicts", "vital_gates.arcade_attest"),
                ),
                redteamDoctrine = VitalGateRedteamDoctrine(
                    id = requireString(rd, "id", "vital_gates.redteam_doctrine"),
                    description = requireString(rd, "description", "vital_gates.redteam_doctrine"),
                    unresolvedSymbols = requireInt(rd, "unresolvedSymbols", "vital_gates.redteam_doctrine"),
                    secretsFound = requireInt(rd, "secretsFound", "vital_gates.redteam_doctrine"),
                    unmappedClaims = requireInt(rd, "unmappedClaims", "vital_gates.redteam_doctrine"),
                    newSmells = requireInt(rd, "newSmells", "vital_gates.redteam_doctrine"),
                ),
                defectInvariants = defectInvariants,
                rulCodegraph = VitalGateRulCodegraph(
                    id = requireString(cg, "id", "vital_gates.rul_codegraph"),
                    description = requireString(cg, "description", "vital_gates.rul_codegraph"),
                    receiptFile = requireString(cg, "receipt_file", "vital_gates.rul_codegraph"),
                    minCodegraphCalls = requireInt(cg, "min_codegraph_calls", "vital_gates.rul_codegraph"),
                    mandatoryTurn1BlastRadius = requireBoolean(cg, "mandatory_turn1_blast_radius", "vital_gates.rul_codegraph"),
                    passRequired = requireBoolean(cg, "pass_required", "vital_gates.rul_codegraph"),
                ),
                dogfoodSelfhost = VitalGateDogfoodSelfhost(
                    id = requireString(df, "id", "vital_gates.dogfood_selfhost"),
                    description = requireString(df, "description", "vital_gates.dogfood_selfhost"),
                    passRequired = requireBoolean(df, "pass_required", "vital_gates.dogfood_selfhost"),
                ),
                selfRebuildRerun = VitalGateSelfRebuildRerun(
                    id = requireString(sr, "id", "vital_gates.self_rebuild_rerun"),
                    description = requireString(sr, "description", "vital_gates.self_rebuild_rerun"),
                    rerunAfterPatch = requireBoolean(sr, "rerun_after_patch", "vital_gates.self_rebuild_rerun"),
                    rollbackOnGateFailure = requireBoolean(sr, "rollback_on_gate_failure", "vital_gates.self_rebuild_rerun"),
                    passRequired = requireBoolean(sr, "pass_required", "vital_gates.self_rebuild_rerun"),
                ),
            )
        }

        private fun parseExtendedGates(m: Map<String, Any?>): ExtendedGatesConfig {
            val api = requireMap(m, "public_api_compat", "extended_gates")
            val sc = requireMap(m, "supplychain_hygiene", "extended_gates")
            return ExtendedGatesConfig(
                publicApiCompat = ExtendedGateSpec(
                    id = requireString(api, "id", "extended_gates.public_api_compat"),
                    description = requireString(api, "description", "extended_gates.public_api_compat"),
                    blocking = requireBoolean(api, "blocking", "extended_gates.public_api_compat"),
                ),
                supplychainHygiene = ExtendedGateSpec(
                    id = requireString(sc, "id", "extended_gates.supplychain_hygiene"),
                    description = requireString(sc, "description", "extended_gates.supplychain_hygiene"),
                    blocking = requireBoolean(sc, "blocking", "extended_gates.supplychain_hygiene"),
                ),
                customGatePrefix = requireString(m, "custom_gate_prefix", "extended_gates"),
            )
        }

        private fun parseRulCodegraphMcp(m: Map<String, Any?>): RulCodegraphMcpConfig =
            RulCodegraphMcpConfig(
                binaryPath = requireString(m, "binary_path", "rul_codegraph_mcp"),
                bootstrapScript = requireString(m, "bootstrap_script", "rul_codegraph_mcp"),
                mandatoryTurn1BlastRadius = requireBoolean(m, "mandatory_turn1_blast_radius", "rul_codegraph_mcp"),
                minCodegraphCalls = requireInt(m, "min_codegraph_calls", "rul_codegraph_mcp"),
            )

        private fun parseSelfDogfoodPolicy(m: Map<String, Any?>): SelfDogfoodPolicy =
            SelfDogfoodPolicy(
                autoDetectDrift = requireBoolean(m, "auto_detect_drift", "self_dogfood_policy"),
                autoBuildNewRuntime = requireBoolean(m, "auto_build_new_runtime", "self_dogfood_policy"),
                autoRerunOnNewBuild = requireBoolean(m, "auto_rerun_on_new_build", "self_dogfood_policy"),
                maxGenerations = requireInt(m, "max_generations", "self_dogfood_policy"),
                rollbackOnGateFailure = requireBoolean(m, "rollback_on_gate_failure", "self_dogfood_policy"),
            )

        private fun parseStudioMcp(m: Map<String, Any?>): StudioMcpConfig =
            StudioMcpConfig(
                studioOrigin = requireString(m, "studio_origin", "studio_mcp"),
                mcpV2Endpoint = requireString(m, "mcp_v2_endpoint", "studio_mcp"),
                mcpV2ReadEndpoint = requireString(m, "mcp_v2_read_endpoint", "studio_mcp"),
                oauthCloudStartPath = requireString(m, "oauth_cloud_start_path", "studio_mcp"),
                oauthCloudPollPath = requireString(m, "oauth_cloud_poll_path", "studio_mcp"),
                nonFriction1ClickOauth = requireBoolean(m, "non_friction_1click_oauth", "studio_mcp"),
                mandatoryOrgProjectScope = requireBoolean(m, "mandatory_org_project_scope", "studio_mcp"),
                inboundServerName = requireString(m, "inbound_server_name", "studio_mcp"),
                registrationReceipt = requireString(m, "registration_receipt", "studio_mcp"),
                exposedTools = requireStringList(m, "exposed_tools", "studio_mcp"),
            )

        private fun parseLlmProvider(m: Map<String, Any?>): LlmProviderConfig =
            LlmProviderConfig(
                provider = requireString(m, "provider", "llm_provider"),
                baseUrl = requireString(m, "base_url", "llm_provider"),
                defaultModel = requireString(m, "default_model", "llm_provider"),
                modelChain = requireStringList(m, "model_chain", "llm_provider"),
                apiKeyEnvs = requireStringList(m, "api_key_envs", "llm_provider"),
                modelsEnv = requireString(m, "models_env", "llm_provider"),
                maxOutputTokens = requireInt(m, "max_output_tokens", "llm_provider"),
                omitJsonObjectResponseFormat = requireBoolean(
                    m,
                    "omit_json_object_response_format",
                    "llm_provider",
                ),
            )

        private fun parseMergePolicy(m: Map<String, Any?>): MergePolicy {
            val fm = requireMap(m, "fork_internal_auto_merge", "merge_policy")
            return MergePolicy(
                forkInternalAutoMerge = ForkAutoMergePolicy(
                    enabled = requireBoolean(fm, "enabled", "merge_policy.fork_internal_auto_merge"),
                    targetScope = requireString(fm, "target_scope", "merge_policy.fork_internal_auto_merge"),
                    allowedBranchPatterns = requireStringList(
                        fm,
                        "allowed_branch_patterns",
                        "merge_policy.fork_internal_auto_merge",
                    ),
                    requiredVitalGatesPassRate = requireDouble(
                        fm,
                        "required_vital_gates_pass_rate",
                        "merge_policy.fork_internal_auto_merge",
                    ),
                ),
                upstreamAutomation = requireBoolean(m, "upstream_automation", "merge_policy"),
                upstreamApprover = requireString(m, "upstream_approver", "merge_policy"),
                workflowTriggers = requireStringList(m, "workflow_triggers", "merge_policy"),
                allowCronSchedule = requireBoolean(m, "allow_cron_schedule", "merge_policy"),
            )
        }

        private fun matchesBranchPrefixGlob(pattern: String, branchName: String): Boolean {
            if (!pattern.endsWith("*")) return branchName == pattern
            val prefix = pattern.removeSuffix("*")
            return branchName.startsWith(prefix) && branchName.length > prefix.length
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

        private fun requireInt(map: Map<String, Any?>, key: String, ctx: String): Int {
            val value = map[key] ?: throw IllegalArgumentException("Missing required integer '$key' at $ctx")
            require(value is Number && value.toDouble() % 1.0 == 0.0) {
                "Expected integer for '$key' at $ctx, got $value"
            }
            return value.toInt()
        }

        private fun requireDouble(map: Map<String, Any?>, key: String, ctx: String): Double {
            val value = map[key] ?: throw IllegalArgumentException("Missing required number '$key' at $ctx")
            require(value is Number) { "Expected number for '$key' at $ctx, got $value" }
            return value.toDouble()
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

        private fun optionalIntList(map: Map<String, Any?>, key: String, ctx: String): List<Int> {
            val value = map[key] ?: return emptyList()
            require(value is List<*>) { "Expected list for '$key' at $ctx" }
            return value.map { item ->
                require(item is Number && item.toDouble() % 1.0 == 0.0) {
                    "Expected integer item in list '$key' at $ctx, got $item"
                }
                item.toInt()
            }
        }

        private fun requireListOfMaps(map: Map<String, Any?>, key: String, ctx: String): List<Map<String, Any?>> {
            val value = map[key] ?: throw IllegalArgumentException("Missing required list '$key' at $ctx")
            require(value is List<*>) { "Expected list for '$key' at $ctx" }
            return value.mapIndexed { idx, item -> asMap(item, "$ctx.$key[$idx]") }
        }

        private fun optionalListOfMaps(map: Map<String, Any?>, key: String, ctx: String): List<Map<String, Any?>> {
            val value = map[key] ?: return emptyList()
            require(value is List<*>) { "Expected list for '$key' at $ctx" }
            return value.mapIndexed { idx, item -> asMap(item, "$ctx.$key[$idx]") }
        }
    }
}
