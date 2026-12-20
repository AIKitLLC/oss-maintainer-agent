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

import net.aikit.ossmaintainer.guard.Redactor
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

data class CommandResult(
    val exitCode: Int,
    val stdout: String = "",
    val stderr: String = "",
    val durationMs: Long = 0L,
    val timedOut: Boolean = false,
) {
    val succeeded: Boolean
        get() = !timedOut && exitCode == 0
}

interface DogfoodCommandRunner {
    fun run(
        command: String,
        workingDir: Path,
        env: Map<String, String> = emptyMap(),
        timeout: Duration = Duration.ofMinutes(10),
    ): CommandResult
}

/**
 * Live subprocess runner that scrubs credentials/tokens from parent environment,
 * enforces a hard wall-clock timeout (killing descendants on expiry), and redacts output.
 */
class ProcessDogfoodCommandRunner(
    private val maxOutputBytes: Int = DEFAULT_MAX_OUTPUT_BYTES,
) : DogfoodCommandRunner {
    override fun run(
        command: String,
        workingDir: Path,
        env: Map<String, String>,
        timeout: Duration,
    ): CommandResult {
        val startedNs = System.nanoTime()
        val pb = ProcessBuilder("bash", "-lc", command)
        pb.directory(workingDir.toFile())
        val procEnv = pb.environment()
        scrubEnvironment(procEnv)
        env.forEach { (k, v) ->
            if (!SECRET_ENV_PATTERN.containsMatchIn(k)) {
                procEnv[k] = v
            }
        }

        val process = pb.start()
        val stdoutFuture = CompletableFuture.supplyAsync { readBounded(process.inputStream, maxOutputBytes) }
        val stderrFuture = CompletableFuture.supplyAsync { readBounded(process.errorStream, maxOutputBytes) }

        val finished = process.waitFor(timeout.toMillis().coerceAtLeast(100L), TimeUnit.MILLISECONDS)
        if (!finished) {
            runCatching {
                process.descendants().forEach { handle -> runCatching { handle.destroyForcibly() } }
            }
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(1500, TimeUnit.MILLISECONDS) }
        }

        val stdout = runCatching { stdoutFuture.get(2, TimeUnit.SECONDS) }.getOrDefault("")
        val stderr = runCatching { stderrFuture.get(2, TimeUnit.SECONDS) }.getOrDefault("")
        val durationMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)

        return CommandResult(
            exitCode = if (finished) process.exitValue() else 124,
            stdout = Redactor.redact(stdout),
            stderr = Redactor.redact(stderr),
            durationMs = durationMs,
            timedOut = !finished,
        )
    }

    private fun readBounded(stream: java.io.InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var remaining = maxBytes
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (remaining > 0) {
                val toWrite = minOf(read, remaining)
                out.write(buffer, 0, toWrite)
                remaining -= toWrite
            }
        }
        return out.toString(StandardCharsets.UTF_8)
    }

    companion object {
        const val DEFAULT_MAX_OUTPUT_BYTES = 65_536
        internal val SECRET_ENV_PATTERN = Regex(
            "(TOKEN|KEY|SECRET|PASS|AUTH|CREDENTIAL|JDBC|DATABASE_URL|DSN|COOKIE|PRIVATE)",
            RegexOption.IGNORE_CASE,
        )

        internal fun scrubEnvironment(env: MutableMap<String, String>) {
            val keysToRemove = env.keys.filter { SECRET_ENV_PATTERN.containsMatchIn(it) }
            keysToRemove.forEach { env.remove(it) }
        }
    }
}

data class LifecycleStepResult(
    val step: String,
    val command: String,
    val exitCode: Int,
    val durationMs: Long,
    val passed: Boolean,
    val timedOut: Boolean = false,
    val detail: String = "",
)

data class GateStepResult(
    val id: String,
    val name: String,
    val blocking: Boolean,
    val enabled: Boolean,
    val passed: Boolean,
    val exitCode: Int = 0,
    val durationMs: Long = 0L,
    val message: String = "",
)

data class CodegraphCheckResult(
    val enabled: Boolean,
    val receiptPath: String,
    val receiptFound: Boolean,
    val passed: Boolean,
    val codegraphCalls: Int = 0,
    val maxAffectedNodes: Int = 0,
    val minRequiredCalls: Int = 0,
    val maxAllowedNodes: Int = 0,
    val message: String = "",
)

data class GenerationAttempt(
    val generation: Int,
    val forkSha: String?,
    val sourceHash: String?,
    val rebuilt: Boolean,
    val triggeredByPatch: Boolean,
    val steps: List<LifecycleStepResult>,
    val codegraphCheck: CodegraphCheckResult,
    val customGateResults: List<GateStepResult>,
    val selfhostPassed: Boolean,
    val blockingGatesPassed: Boolean,
    val passed: Boolean,
    val failureReasons: List<String>,
)

data class DogfoodCycleReport(
    val schemaVersion: String = "1.0",
    val project: String,
    val runtimeName: String,
    val mode: String,
    val dryRun: Boolean,
    val drift: DriftReport,
    val generationBefore: Int,
    val generationAfter: Int,
    val rebuilt: Boolean,
    val patchTriggeredRebuild: Boolean,
    val rolledBack: Boolean,
    val rollbackReason: String? = null,
    val manifestStatus: String,
    val lastKnownGoodSha: String?,
    val lastKnownGoodGeneration: Int,
    val gateRulCodegraphPassed: Boolean,
    val gateDogfoodSelfhostPassed: Boolean,
    val gateSelfRebuildRerunPassed: Boolean,
    val customGateResults: List<GateStepResult>,
    val allBlockingGatesPassed: Boolean,
    val forkAutoMergeEligible: Boolean,
    val upstreamAutomationAllowed: Boolean = false,
    val upstreamApprover: String = "tuannx",
    val generations: List<GenerationAttempt>,
    val failedAttempts: List<GenerationAttempt>,
    val failureReasons: List<String>,
    val warnings: List<String>,
    val timestamp: String,
)

/**
 * Closed-loop autonomous runtime drift detector -> self-rebuild -> dogfood re-run orchestrator.
 *
 * State machine for `rebuild-and-rerun`:
 * 1. Detect drift via [RuntimeDriftDetector].
 * 2. If drift detected (or after an improvement patch mutates watched fork files), bump generation
 *    (`gen N -> gen N+1`), run `build_fork_runtime` -> `link_or_install_runtime` -> `build_maintainer`.
 * 3. Run `run_maintainer_selfcheck`, `run_maintainer_improve` (when rebuilding/verifying), enabled
 *    custom gates (`GATE-CUSTOM-*`), and validate the `rul-codegraph` MCP receipt (`GATE-RUL-CODEGRAPH`).
 * 4. If `run_maintainer_improve` mutated the fork (`source_tree_hash` or `HEAD` SHA changed), bump
 *    again (`gen N+1 -> gen N+2`), rebuild the fork with its own patch, and re-run all checks on the
 *    new runtime (bounded by `max_generations`).
 * 5. Fail closed: if any build step or blocking Vital/Custom Gate fails and
 *    `rollback_on_gate_failure == true`, preserve/restore `last_known_good_sha` and
 *    `last_known_good_generation`, mark `GATE-SELF-REBUILD-RERUN` failed, and block fork auto-merge.
 */
class SelfRebuildDogfoodOrchestrator(
    private val commandRunner: DogfoodCommandRunner = ProcessDogfoodCommandRunner(),
    private val clock: Clock = Clock.systemUTC(),
    private val stepTimeout: Duration = Duration.ofMinutes(15),
) {
    private val jsonMapper: JsonMapper = JsonMapper.builder().build()

    fun execute(
        config: MaintainerConfig,
        mode: String,
        repoRoot: Path,
        forkDir: Path? = null,
        dryRun: Boolean = false,
        forceRebuild: Boolean = false,
        overrides: MaintainerConfigOverrides = MaintainerConfigOverrides(),
    ): DogfoodCycleReport {
        require(mode in VALID_RUN_MODES) { "Invalid dogfood mode '$mode'. Expected one of $VALID_RUN_MODES" }
        val effectiveConfig = config.applyOverrides(overrides).requireValid()
        val effectiveForkDir = forkDir ?: effectiveConfig.resolveForkDir(overrides)
        val manifestPath = repoRoot.resolve(effectiveConfig.dogfood.manifestPath)
        val receiptPath = repoRoot.resolve(effectiveConfig.rulCodegraphMcp.receiptPath)
        val manifest = RuntimeDriftDetector.loadManifest(
            path = manifestPath,
            project = effectiveConfig.project,
            runtimeName = effectiveConfig.dogfood.runtimeName,
        )

        val liveForkSha = RuntimeDriftDetector.readGitHeadSha(effectiveForkDir, commandRunner)
        val liveSourceHash = effectiveForkDir?.let {
            RuntimeDriftDetector.computeTreeHash(it, effectiveConfig.dogfood.driftDetection.watchedPaths)
        }
        val liveUpstreamSha = RuntimeDriftDetector.readUpstreamHeadSha(effectiveForkDir, commandRunner)

        val drift = RuntimeDriftDetector.detect(
            config = effectiveConfig,
            manifest = manifest,
            liveForkSha = liveForkSha,
            liveSourceHash = liveSourceHash,
            liveUpstreamSha = liveUpstreamSha,
            forceRebuild = forceRebuild,
        )

        val nowIso = clock.instant().toString()
        val warnings = mutableListOf<String>()

        if (mode == MODE_DETECT_DRIFT) {
            return DogfoodCycleReport(
                project = effectiveConfig.project,
                runtimeName = effectiveConfig.dogfood.runtimeName,
                mode = mode,
                dryRun = dryRun,
                drift = drift,
                generationBefore = manifest.generation,
                generationAfter = manifest.generation,
                rebuilt = false,
                patchTriggeredRebuild = false,
                rolledBack = false,
                manifestStatus = manifest.status,
                lastKnownGoodSha = manifest.lastKnownGoodSha,
                lastKnownGoodGeneration = manifest.lastKnownGoodGeneration,
                gateRulCodegraphPassed = false,
                gateDogfoodSelfhostPassed = false,
                gateSelfRebuildRerunPassed = false,
                customGateResults = emptyList(),
                allBlockingGatesPassed = !drift.hasDrift,
                forkAutoMergeEligible = false,
                generations = emptyList(),
                failedAttempts = emptyList(),
                failureReasons = emptyList(),
                warnings = warnings,
                timestamp = nowIso,
            )
        }

        if (dryRun) {
            val plannedSteps = buildList {
                if (mode == MODE_REBUILD_AND_RERUN && drift.hasDrift && effectiveConfig.dogfood.selfRebuildPolicy.autoRebuildOnDrift) {
                    add(plannedStep("build_fork_runtime", effectiveConfig.dogfood.lifecycleCommands.buildForkRuntime))
                    add(plannedStep("link_or_install_runtime", effectiveConfig.dogfood.lifecycleCommands.linkOrInstallRuntime))
                    add(plannedStep("build_maintainer", effectiveConfig.dogfood.lifecycleCommands.buildMaintainer))
                }
                add(plannedStep("run_maintainer_selfcheck", effectiveConfig.dogfood.lifecycleCommands.runMaintainerSelfcheck))
                if (mode == MODE_REBUILD_AND_RERUN) {
                    add(plannedStep("run_maintainer_improve", effectiveConfig.dogfood.lifecycleCommands.runMaintainerImprove))
                }
            }
            val plannedCustom = effectiveConfig.gates.enabledCustomGates().map { gate ->
                GateStepResult(
                    id = gate.id,
                    name = gate.name,
                    blocking = gate.blocking,
                    enabled = gate.enabled,
                    passed = true,
                    exitCode = 0,
                    message = "dry-run: planned '${gate.verifyCmd}'",
                )
            }
            val plannedCodegraph = CodegraphCheckResult(
                enabled = effectiveConfig.rulCodegraphMcp.enabled,
                receiptPath = effectiveConfig.rulCodegraphMcp.receiptPath,
                receiptFound = Files.isRegularFile(receiptPath),
                passed = true,
                minRequiredCalls = effectiveConfig.rulCodegraphMcp.minCodegraphCalls,
                maxAllowedNodes = effectiveConfig.rulCodegraphMcp.maxBlastRadiusNodes,
                message = "dry-run: would verify ${effectiveConfig.rulCodegraphMcp.receiptPath}",
            )
            val attempt = GenerationAttempt(
                generation = manifest.generation,
                forkSha = liveForkSha,
                sourceHash = liveSourceHash,
                rebuilt = false,
                triggeredByPatch = false,
                steps = plannedSteps,
                codegraphCheck = plannedCodegraph,
                customGateResults = plannedCustom,
                selfhostPassed = true,
                blockingGatesPassed = true,
                passed = true,
                failureReasons = emptyList(),
            )
            return DogfoodCycleReport(
                project = effectiveConfig.project,
                runtimeName = effectiveConfig.dogfood.runtimeName,
                mode = mode,
                dryRun = true,
                drift = drift,
                generationBefore = manifest.generation,
                generationAfter = manifest.generation,
                rebuilt = false,
                patchTriggeredRebuild = false,
                rolledBack = false,
                manifestStatus = manifest.status,
                lastKnownGoodSha = manifest.lastKnownGoodSha,
                lastKnownGoodGeneration = manifest.lastKnownGoodGeneration,
                gateRulCodegraphPassed = true,
                gateDogfoodSelfhostPassed = true,
                gateSelfRebuildRerunPassed = true,
                customGateResults = plannedCustom,
                allBlockingGatesPassed = true,
                forkAutoMergeEligible = false,
                generations = listOf(attempt),
                failedAttempts = emptyList(),
                failureReasons = emptyList(),
                warnings = listOf("dry-run mode: no commands executed and runtime-manifest.json not modified"),
                timestamp = nowIso,
            )
        }

        val baseEnv = buildEnv(effectiveConfig, repoRoot, effectiveForkDir, generation = manifest.generation)

        if (mode == MODE_SELFCHECK) {
            val attempt = runChecksOnly(
                config = effectiveConfig,
                repoRoot = repoRoot,
                receiptPath = receiptPath,
                generation = manifest.generation,
                forkSha = liveForkSha,
                sourceHash = liveSourceHash,
                env = baseEnv,
                warnings = warnings,
            )
            return DogfoodCycleReport(
                project = effectiveConfig.project,
                runtimeName = effectiveConfig.dogfood.runtimeName,
                mode = mode,
                dryRun = false,
                drift = drift,
                generationBefore = manifest.generation,
                generationAfter = manifest.generation,
                rebuilt = false,
                patchTriggeredRebuild = false,
                rolledBack = false,
                manifestStatus = manifest.status,
                lastKnownGoodSha = manifest.lastKnownGoodSha,
                lastKnownGoodGeneration = manifest.lastKnownGoodGeneration,
                gateRulCodegraphPassed = attempt.codegraphCheck.passed,
                gateDogfoodSelfhostPassed = attempt.selfhostPassed,
                gateSelfRebuildRerunPassed = attempt.passed && !drift.hasDrift,
                customGateResults = attempt.customGateResults,
                allBlockingGatesPassed = attempt.blockingGatesPassed,
                forkAutoMergeEligible = false,
                generations = listOf(attempt),
                failedAttempts = if (attempt.passed) emptyList() else listOf(attempt),
                failureReasons = attempt.failureReasons,
                warnings = warnings,
                timestamp = nowIso,
            )
        }

        // Full closed-loop state machine: rebuild-and-rerun
        val policy = effectiveConfig.dogfood.selfRebuildPolicy
        val generations = mutableListOf<GenerationAttempt>()
        val failedAttempts = mutableListOf<GenerationAttempt>()
        var currentManifest = manifest
        var nextGeneration = manifest.generation
        var anyRebuilt = false
        var patchTriggeredRebuild = false
        var needBuild = drift.hasDrift && policy.autoRebuildOnDrift
        var triggeredByPatch = false
        var generationsExecuted = 0
        var lastForkSha = liveForkSha
        var lastSourceHash = liveSourceHash
        var lastUpstreamSha = liveUpstreamSha
        var loopFailureReasons = mutableListOf<String>()

        while (true) {
            if (needBuild) {
                generationsExecuted++
                nextGeneration++
                val attemptGen = nextGeneration
                if (generationsExecuted > policy.maxGenerations) {
                    val msg = "Exceeded max_generations=${policy.maxGenerations} while attempting generation $attemptGen"
                    loopFailureReasons += msg
                    val failed = GenerationAttempt(
                        generation = attemptGen,
                        forkSha = lastForkSha,
                        sourceHash = lastSourceHash,
                        rebuilt = false,
                        triggeredByPatch = triggeredByPatch,
                        steps = emptyList(),
                        codegraphCheck = CodegraphCheckResult(
                            enabled = effectiveConfig.rulCodegraphMcp.enabled,
                            receiptPath = effectiveConfig.rulCodegraphMcp.receiptPath,
                            receiptFound = Files.isRegularFile(receiptPath),
                            passed = false,
                            minRequiredCalls = effectiveConfig.rulCodegraphMcp.minCodegraphCalls,
                            maxAllowedNodes = effectiveConfig.rulCodegraphMcp.maxBlastRadiusNodes,
                            message = msg,
                        ),
                        customGateResults = emptyList(),
                        selfhostPassed = false,
                        blockingGatesPassed = false,
                        passed = false,
                        failureReasons = listOf(msg),
                    )
                    generations += failed
                    failedAttempts += failed
                    break
                }

                // Mark manifest rebuilding before touching runtime artifacts.
                currentManifest = currentManifest.copy(status = RuntimeManifest.STATUS_REBUILDING)
                RuntimeDriftDetector.saveManifest(manifestPath, currentManifest)

                anyRebuilt = true
                val genEnv = buildEnv(effectiveConfig, repoRoot, effectiveForkDir, generation = attemptGen)
                val steps = mutableListOf<LifecycleStepResult>()
                val failures = mutableListOf<String>()

                val buildForkRes = runLifecycleStep(
                    step = "build_fork_runtime",
                    command = effectiveConfig.dogfood.lifecycleCommands.buildForkRuntime,
                    workingDir = repoRoot,
                    env = genEnv,
                )
                steps += buildForkRes
                if (!buildForkRes.passed) failures += "build_fork_runtime failed (exit=${buildForkRes.exitCode}): ${buildForkRes.detail}"

                if (failures.isEmpty()) {
                    val linkRes = runLifecycleStep(
                        step = "link_or_install_runtime",
                        command = effectiveConfig.dogfood.lifecycleCommands.linkOrInstallRuntime,
                        workingDir = repoRoot,
                        env = genEnv,
                    )
                    steps += linkRes
                    if (!linkRes.passed) failures += "link_or_install_runtime failed (exit=${linkRes.exitCode}): ${linkRes.detail}"
                }

                if (failures.isEmpty()) {
                    val buildMaintRes = runLifecycleStep(
                        step = "build_maintainer",
                        command = effectiveConfig.dogfood.lifecycleCommands.buildMaintainer,
                        workingDir = repoRoot,
                        env = genEnv,
                    )
                    steps += buildMaintRes
                    if (!buildMaintRes.passed) failures += "build_maintainer failed (exit=${buildMaintRes.exitCode}): ${buildMaintRes.detail}"
                }

                if (failures.isNotEmpty()) {
                    val failed = GenerationAttempt(
                        generation = attemptGen,
                        forkSha = lastForkSha,
                        sourceHash = lastSourceHash,
                        rebuilt = true,
                        triggeredByPatch = triggeredByPatch,
                        steps = steps,
                        codegraphCheck = CodegraphCheckResult(
                            enabled = effectiveConfig.rulCodegraphMcp.enabled,
                            receiptPath = effectiveConfig.rulCodegraphMcp.receiptPath,
                            receiptFound = Files.isRegularFile(receiptPath),
                            passed = false,
                            minRequiredCalls = effectiveConfig.rulCodegraphMcp.minCodegraphCalls,
                            maxAllowedNodes = effectiveConfig.rulCodegraphMcp.maxBlastRadiusNodes,
                            message = "skipped because runtime build failed",
                        ),
                        customGateResults = emptyList(),
                        selfhostPassed = false,
                        blockingGatesPassed = false,
                        passed = false,
                        failureReasons = failures,
                    )
                    generations += failed
                    failedAttempts += failed
                    loopFailureReasons = failures.toMutableList()
                    break
                }

                // Refresh live fork digest after build.
                lastForkSha = RuntimeDriftDetector.readGitHeadSha(effectiveForkDir, commandRunner) ?: lastForkSha
                lastSourceHash = effectiveForkDir?.let {
                    RuntimeDriftDetector.computeTreeHash(it, effectiveConfig.dogfood.driftDetection.watchedPaths)
                } ?: lastSourceHash
                lastUpstreamSha = RuntimeDriftDetector.readUpstreamHeadSha(effectiveForkDir, commandRunner) ?: lastUpstreamSha

                val selfcheckRes = runLifecycleStep(
                    step = "run_maintainer_selfcheck",
                    command = effectiveConfig.dogfood.lifecycleCommands.runMaintainerSelfcheck,
                    workingDir = repoRoot,
                    env = genEnv,
                )
                steps += selfcheckRes
                val selfhostPassed = selfcheckRes.passed
                if (!selfhostPassed) {
                    failures += "GATE-DOGFOOD-SELFHOST failed (exit=${selfcheckRes.exitCode}): ${selfcheckRes.detail}"
                }

                val preImproveSha = lastForkSha
                val preImproveHash = lastSourceHash
                val improveRes = runLifecycleStep(
                    step = "run_maintainer_improve",
                    command = effectiveConfig.dogfood.lifecycleCommands.runMaintainerImprove,
                    workingDir = repoRoot,
                    env = genEnv,
                )
                steps += improveRes
                if (!improveRes.passed) {
                    failures += "run_maintainer_improve failed (exit=${improveRes.exitCode}): ${improveRes.detail}"
                }

                val postImproveSha = RuntimeDriftDetector.readGitHeadSha(effectiveForkDir, commandRunner) ?: preImproveSha
                val postImproveHash = effectiveForkDir?.let {
                    RuntimeDriftDetector.computeTreeHash(it, effectiveConfig.dogfood.driftDetection.watchedPaths)
                } ?: preImproveHash
                val forkWasPatched = (preImproveHash != null && postImproveHash != null && postImproveHash != preImproveHash) ||
                    (preImproveSha != null && postImproveSha != null && postImproveSha != preImproveSha)

                val customResults = runCustomGates(effectiveConfig, repoRoot, genEnv, warnings)
                customResults.filter { it.blocking && !it.passed }.forEach { gate ->
                    failures += "${gate.id} failed (exit=${gate.exitCode}): ${gate.message}"
                }

                val codegraphCheck = evaluateCodegraphReceipt(effectiveConfig.rulCodegraphMcp, receiptPath)
                if (!codegraphCheck.passed) {
                    failures += "GATE-RUL-CODEGRAPH failed: ${codegraphCheck.message}"
                }

                val blockingPassed = selfhostPassed && improveRes.passed && codegraphCheck.passed &&
                    customResults.none { it.blocking && !it.passed }

                val attempt = GenerationAttempt(
                    generation = attemptGen,
                    forkSha = lastForkSha,
                    sourceHash = lastSourceHash,
                    rebuilt = true,
                    triggeredByPatch = triggeredByPatch,
                    steps = steps,
                    codegraphCheck = codegraphCheck,
                    customGateResults = customResults,
                    selfhostPassed = selfhostPassed && improveRes.passed,
                    blockingGatesPassed = blockingPassed,
                    passed = blockingPassed,
                    failureReasons = failures,
                )
                generations += attempt

                if (!blockingPassed) {
                    failedAttempts += attempt
                    loopFailureReasons = failures.toMutableList()
                    break
                }

                if (forkWasPatched) {
                    lastForkSha = postImproveSha
                    lastSourceHash = postImproveHash
                    if (!policy.rerunAfterPatch) {
                        val msg = "Fork was patched during generation $attemptGen but rerun_after_patch is false"
                        loopFailureReasons += msg
                        val failedPatch = attempt.copy(passed = false, failureReasons = listOf(msg))
                        generations[generations.lastIndex] = failedPatch
                        failedAttempts += failedPatch
                        break
                    }
                    patchTriggeredRebuild = true
                    triggeredByPatch = true
                    needBuild = true
                    continue
                }

                // Stable passing generation! Promote manifest & exit loop.
                currentManifest = RuntimeManifest(
                    schemaVersion = RuntimeManifest.SCHEMA_VERSION,
                    project = effectiveConfig.project,
                    runtimeName = effectiveConfig.dogfood.runtimeName,
                    generation = attemptGen,
                    installedForkSha = lastForkSha,
                    installedSourceHash = lastSourceHash,
                    upstreamHeadSha = lastUpstreamSha,
                    lastBuiltAt = clock.instant().toString(),
                    status = RuntimeManifest.STATUS_READY,
                    lastKnownGoodSha = lastForkSha,
                    lastKnownGoodGeneration = attemptGen,
                )
                RuntimeDriftDetector.saveManifest(manifestPath, currentManifest)
                break
            } else {
                // No drift on entry -> still run selfcheck, improve, custom gates, and codegraph check!
                generationsExecuted++
                val attemptGen = manifest.generation
                val genEnv = buildEnv(effectiveConfig, repoRoot, effectiveForkDir, generation = attemptGen)
                val steps = mutableListOf<LifecycleStepResult>()
                val failures = mutableListOf<String>()

                val selfcheckRes = runLifecycleStep(
                    step = "run_maintainer_selfcheck",
                    command = effectiveConfig.dogfood.lifecycleCommands.runMaintainerSelfcheck,
                    workingDir = repoRoot,
                    env = genEnv,
                )
                steps += selfcheckRes
                if (!selfcheckRes.passed) {
                    failures += "GATE-DOGFOOD-SELFHOST failed (exit=${selfcheckRes.exitCode}): ${selfcheckRes.detail}"
                }

                val preImproveSha = lastForkSha
                val preImproveHash = lastSourceHash
                val improveRes = runLifecycleStep(
                    step = "run_maintainer_improve",
                    command = effectiveConfig.dogfood.lifecycleCommands.runMaintainerImprove,
                    workingDir = repoRoot,
                    env = genEnv,
                )
                steps += improveRes
                if (!improveRes.passed) {
                    failures += "run_maintainer_improve failed (exit=${improveRes.exitCode}): ${improveRes.detail}"
                }

                val postImproveSha = RuntimeDriftDetector.readGitHeadSha(effectiveForkDir, commandRunner) ?: preImproveSha
                val postImproveHash = effectiveForkDir?.let {
                    RuntimeDriftDetector.computeTreeHash(it, effectiveConfig.dogfood.driftDetection.watchedPaths)
                } ?: preImproveHash
                val forkWasPatched = (preImproveHash != null && postImproveHash != null && postImproveHash != preImproveHash) ||
                    (preImproveSha != null && postImproveSha != null && postImproveSha != preImproveSha)

                val customResults = runCustomGates(effectiveConfig, repoRoot, genEnv, warnings)
                customResults.filter { it.blocking && !it.passed }.forEach { gate ->
                    failures += "${gate.id} failed (exit=${gate.exitCode}): ${gate.message}"
                }
                val codegraphCheck = evaluateCodegraphReceipt(effectiveConfig.rulCodegraphMcp, receiptPath)
                if (!codegraphCheck.passed) {
                    failures += "GATE-RUL-CODEGRAPH failed: ${codegraphCheck.message}"
                }

                val blockingPassed = selfcheckRes.passed && improveRes.passed && codegraphCheck.passed &&
                    customResults.none { it.blocking && !it.passed }
                val attempt = GenerationAttempt(
                    generation = attemptGen,
                    forkSha = lastForkSha,
                    sourceHash = lastSourceHash,
                    rebuilt = false,
                    triggeredByPatch = false,
                    steps = steps,
                    codegraphCheck = codegraphCheck,
                    customGateResults = customResults,
                    selfhostPassed = selfcheckRes.passed && improveRes.passed,
                    blockingGatesPassed = blockingPassed,
                    passed = blockingPassed,
                    failureReasons = failures,
                )
                generations += attempt

                if (!blockingPassed) {
                    failedAttempts += attempt
                    loopFailureReasons = failures.toMutableList()
                    break
                }

                if (forkWasPatched) {
                    lastForkSha = postImproveSha
                    lastSourceHash = postImproveHash
                    if (!policy.rerunAfterPatch) {
                        val msg = "Fork was patched but rerun_after_patch is false"
                        loopFailureReasons += msg
                        val failedPatch = attempt.copy(passed = false, failureReasons = listOf(msg))
                        generations[generations.lastIndex] = failedPatch
                        failedAttempts += failedPatch
                        break
                    }
                    patchTriggeredRebuild = true
                    triggeredByPatch = true
                    needBuild = true
                    continue
                }
                break
            }
        }

        val lastAttempt = generations.last()
        val hasFailures = failedAttempts.isNotEmpty() || loopFailureReasons.isNotEmpty()
        var rolledBack = false
        var rollbackReason: String? = null

        if (hasFailures) {
            if (policy.rollbackOnGateFailure && manifest.lastKnownGoodSha != null) {
                rolledBack = true
                rollbackReason = "Rolled back to last_known_good_sha=${manifest.lastKnownGoodSha} " +
                    "(generation ${manifest.lastKnownGoodGeneration}) after failure: ${loopFailureReasons.joinToString("; ")}"
                currentManifest = RuntimeManifest(
                    schemaVersion = RuntimeManifest.SCHEMA_VERSION,
                    project = effectiveConfig.project,
                    runtimeName = effectiveConfig.dogfood.runtimeName,
                    generation = manifest.lastKnownGoodGeneration,
                    installedForkSha = manifest.lastKnownGoodSha,
                    installedSourceHash = manifest.installedSourceHash,
                    upstreamHeadSha = manifest.upstreamHeadSha,
                    lastBuiltAt = manifest.lastBuiltAt,
                    status = RuntimeManifest.STATUS_ROLLED_BACK,
                    lastKnownGoodSha = manifest.lastKnownGoodSha,
                    lastKnownGoodGeneration = manifest.lastKnownGoodGeneration,
                )
            } else {
                rolledBack = policy.rollbackOnGateFailure
                rollbackReason = if (policy.rollbackOnGateFailure) {
                    "No last_known_good_sha available; preserved generation ${manifest.lastKnownGoodGeneration} in failed state"
                } else {
                    null
                }
                currentManifest = currentManifest.copy(
                    status = if (policy.rollbackOnGateFailure) RuntimeManifest.STATUS_ROLLED_BACK else RuntimeManifest.STATUS_FAILED,
                    lastKnownGoodSha = manifest.lastKnownGoodSha,
                    lastKnownGoodGeneration = manifest.lastKnownGoodGeneration,
                )
            }
            RuntimeDriftDetector.saveManifest(manifestPath, currentManifest)
        }

        val gateCodegraphPassed = !hasFailures && lastAttempt.codegraphCheck.passed
        val gateSelfhostPassed = !hasFailures && lastAttempt.selfhostPassed
        val gateSelfRebuildPassed = !hasFailures && lastAttempt.blockingGatesPassed &&
            (!patchTriggeredRebuild || (lastAttempt.rebuilt && lastAttempt.triggeredByPatch))
        val allBlockingPassed = gateCodegraphPassed && gateSelfhostPassed && gateSelfRebuildPassed &&
            lastAttempt.customGateResults.none { it.blocking && !it.passed }

        return DogfoodCycleReport(
            project = effectiveConfig.project,
            runtimeName = effectiveConfig.dogfood.runtimeName,
            mode = mode,
            dryRun = false,
            drift = drift,
            generationBefore = manifest.generation,
            generationAfter = currentManifest.generation,
            rebuilt = anyRebuilt,
            patchTriggeredRebuild = patchTriggeredRebuild,
            rolledBack = rolledBack,
            rollbackReason = rollbackReason,
            manifestStatus = currentManifest.status,
            lastKnownGoodSha = currentManifest.lastKnownGoodSha,
            lastKnownGoodGeneration = currentManifest.lastKnownGoodGeneration,
            gateRulCodegraphPassed = gateCodegraphPassed,
            gateDogfoodSelfhostPassed = gateSelfhostPassed,
            gateSelfRebuildRerunPassed = gateSelfRebuildPassed,
            customGateResults = lastAttempt.customGateResults,
            allBlockingGatesPassed = allBlockingPassed,
            forkAutoMergeEligible = allBlockingPassed,
            upstreamAutomationAllowed = false,
            upstreamApprover = "tuannx",
            generations = generations,
            failedAttempts = failedAttempts,
            failureReasons = loopFailureReasons,
            warnings = warnings,
            timestamp = nowIso,
        )
    }

    fun renderReportJson(report: DogfoodCycleReport): String {
        val map = linkedMapOf<String, Any?>(
            "schema_version" to report.schemaVersion,
            "project" to report.project,
            "runtime_name" to report.runtimeName,
            "mode" to report.mode,
            "dry_run" to report.dryRun,
            "drift" to linkedMapOf(
                "has_drift" to report.drift.hasDrift,
                "primary_reason" to report.drift.primaryReason.name,
                "reasons" to report.drift.reasons.map { it.name },
                "current_generation" to report.drift.currentGeneration,
                "installed_fork_sha" to report.drift.installedForkSha,
                "live_fork_sha" to report.drift.liveForkSha,
                "installed_source_hash" to report.drift.installedSourceHash,
                "live_source_hash" to report.drift.liveSourceHash,
                "installed_upstream_sha" to report.drift.installedUpstreamSha,
                "live_upstream_sha" to report.drift.liveUpstreamSha,
            ),
            "generation_before" to report.generationBefore,
            "generation_after" to report.generationAfter,
            "rebuilt" to report.rebuilt,
            "patch_triggered_rebuild" to report.patchTriggeredRebuild,
            "rolled_back" to report.rolledBack,
            "rollback_reason" to report.rollbackReason,
            "manifest_status" to report.manifestStatus,
            "last_known_good_sha" to report.lastKnownGoodSha,
            "last_known_good_generation" to report.lastKnownGoodGeneration,
            "gates" to linkedMapOf(
                "GATE-RUL-CODEGRAPH" to report.gateRulCodegraphPassed,
                "GATE-DOGFOOD-SELFHOST" to report.gateDogfoodSelfhostPassed,
                "GATE-SELF-REBUILD-RERUN" to report.gateSelfRebuildRerunPassed,
            ),
            "custom_gate_results" to report.customGateResults.map { g ->
                linkedMapOf(
                    "id" to g.id,
                    "name" to g.name,
                    "blocking" to g.blocking,
                    "enabled" to g.enabled,
                    "passed" to g.passed,
                    "exit_code" to g.exitCode,
                    "duration_ms" to g.durationMs,
                    "message" to g.message,
                )
            },
            "all_blocking_gates_passed" to report.allBlockingGatesPassed,
            "fork_auto_merge_eligible" to report.forkAutoMergeEligible,
            "upstream_automation_allowed" to report.upstreamAutomationAllowed,
            "upstream_approver" to report.upstreamApprover,
            "generations" to report.generations.map { g ->
                linkedMapOf(
                    "generation" to g.generation,
                    "fork_sha" to g.forkSha,
                    "source_hash" to g.sourceHash,
                    "rebuilt" to g.rebuilt,
                    "triggered_by_patch" to g.triggeredByPatch,
                    "selfhost_passed" to g.selfhostPassed,
                    "blocking_gates_passed" to g.blockingGatesPassed,
                    "passed" to g.passed,
                    "failure_reasons" to g.failureReasons,
                    "codegraph_check" to linkedMapOf(
                        "enabled" to g.codegraphCheck.enabled,
                        "receipt_path" to g.codegraphCheck.receiptPath,
                        "receipt_found" to g.codegraphCheck.receiptFound,
                        "passed" to g.codegraphCheck.passed,
                        "codegraph_calls" to g.codegraphCheck.codegraphCalls,
                        "max_affected_nodes" to g.codegraphCheck.maxAffectedNodes,
                        "min_required_calls" to g.codegraphCheck.minRequiredCalls,
                        "max_allowed_nodes" to g.codegraphCheck.maxAllowedNodes,
                        "message" to g.codegraphCheck.message,
                    ),
                    "steps" to g.steps.map { s ->
                        linkedMapOf(
                            "step" to s.step,
                            "command" to s.command,
                            "exit_code" to s.exitCode,
                            "duration_ms" to s.durationMs,
                            "passed" to s.passed,
                            "timed_out" to s.timedOut,
                            "detail" to s.detail,
                        )
                    },
                )
            },
            "failed_attempts_count" to report.failedAttempts.size,
            "failure_reasons" to report.failureReasons,
            "warnings" to report.warnings,
            "timestamp" to report.timestamp,
        )
        return jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(map) + "\n"
    }

    private fun runChecksOnly(
        config: MaintainerConfig,
        repoRoot: Path,
        receiptPath: Path,
        generation: Int,
        forkSha: String?,
        sourceHash: String?,
        env: Map<String, String>,
        warnings: MutableList<String>,
    ): GenerationAttempt {
        val steps = mutableListOf<LifecycleStepResult>()
        val failures = mutableListOf<String>()
        val selfcheckRes = runLifecycleStep(
            step = "run_maintainer_selfcheck",
            command = config.dogfood.lifecycleCommands.runMaintainerSelfcheck,
            workingDir = repoRoot,
            env = env,
        )
        steps += selfcheckRes
        if (!selfcheckRes.passed) {
            failures += "GATE-DOGFOOD-SELFHOST failed (exit=${selfcheckRes.exitCode}): ${selfcheckRes.detail}"
        }

        val customResults = runCustomGates(config, repoRoot, env, warnings)
        customResults.filter { it.blocking && !it.passed }.forEach { gate ->
            failures += "${gate.id} failed (exit=${gate.exitCode}): ${gate.message}"
        }

        val codegraphCheck = evaluateCodegraphReceipt(config.rulCodegraphMcp, receiptPath)
        if (!codegraphCheck.passed) {
            failures += "GATE-RUL-CODEGRAPH failed: ${codegraphCheck.message}"
        }

        val blockingPassed = selfcheckRes.passed && codegraphCheck.passed &&
            customResults.none { it.blocking && !it.passed }

        return GenerationAttempt(
            generation = generation,
            forkSha = forkSha,
            sourceHash = sourceHash,
            rebuilt = false,
            triggeredByPatch = false,
            steps = steps,
            codegraphCheck = codegraphCheck,
            customGateResults = customResults,
            selfhostPassed = selfcheckRes.passed,
            blockingGatesPassed = blockingPassed,
            passed = blockingPassed,
            failureReasons = failures,
        )
    }

    private fun runLifecycleStep(
        step: String,
        command: String,
        workingDir: Path,
        env: Map<String, String>,
    ): LifecycleStepResult {
        val result = commandRunner.run(command = command, workingDir = workingDir, env = env, timeout = stepTimeout)
        val detail = if (result.passedSummaryNeeded()) {
            Redactor.excerpt(result.stderr.ifBlank { result.stdout }, 240)
        } else {
            ""
        }
        return LifecycleStepResult(
            step = step,
            command = command,
            exitCode = result.exitCode,
            durationMs = result.durationMs,
            passed = result.succeeded,
            timedOut = result.timedOut,
            detail = detail,
        )
    }

    private fun runCustomGates(
        config: MaintainerConfig,
        repoRoot: Path,
        env: Map<String, String>,
        warnings: MutableList<String>,
    ): List<GateStepResult> =
        config.gates.customGates.map { gate ->
            if (!gate.enabled) {
                GateStepResult(
                    id = gate.id,
                    name = gate.name,
                    blocking = gate.blocking,
                    enabled = false,
                    passed = true,
                    exitCode = 0,
                    message = "disabled by override",
                )
            } else {
                val res = commandRunner.run(
                    command = gate.verifyCmd,
                    workingDir = repoRoot,
                    env = env,
                    timeout = stepTimeout,
                )
                val msg = if (res.succeeded) {
                    "passed"
                } else {
                    val excerpt = Redactor.excerpt(res.stderr.ifBlank { res.stdout }, 200)
                    if (!gate.blocking) {
                        warnings += "Non-blocking custom gate ${gate.id} failed (exit=${res.exitCode}): $excerpt"
                    }
                    excerpt.ifBlank { if (res.timedOut) "timed out" else "exit=${res.exitCode}" }
                }
                GateStepResult(
                    id = gate.id,
                    name = gate.name,
                    blocking = gate.blocking,
                    enabled = true,
                    passed = res.succeeded,
                    exitCode = res.exitCode,
                    durationMs = res.durationMs,
                    message = msg,
                )
            }
        }

    fun evaluateCodegraphReceipt(
        config: RulCodegraphMcpConfig,
        receiptPath: Path,
    ): CodegraphCheckResult {
        if (!config.enabled) {
            return CodegraphCheckResult(
                enabled = false,
                receiptPath = config.receiptPath,
                receiptFound = Files.isRegularFile(receiptPath),
                passed = true,
                minRequiredCalls = config.minCodegraphCalls,
                maxAllowedNodes = config.maxBlastRadiusNodes,
                message = "rul_codegraph_mcp disabled in config",
            )
        }
        if (!Files.isRegularFile(receiptPath)) {
            return CodegraphCheckResult(
                enabled = true,
                receiptPath = config.receiptPath,
                receiptFound = false,
                passed = false,
                minRequiredCalls = config.minCodegraphCalls,
                maxAllowedNodes = config.maxBlastRadiusNodes,
                message = "codegraph receipt not found at ${config.receiptPath}",
            )
        }
        return try {
            val root = jsonMapper.readTree(Files.readString(receiptPath, StandardCharsets.UTF_8))
            val receiptPassed = root.path("passed").asBoolean(false)
            val codegraphCalls = root.path("codegraph_calls").asInt(0)
            val maxAffected = root.path("max_affected_nodes").asInt(0)
            val reasons = mutableListOf<String>()
            if (!receiptPassed) reasons += "receipt.passed=false"
            if (codegraphCalls < config.minCodegraphCalls) {
                reasons += "codegraph_calls=$codegraphCalls < min_codegraph_calls=${config.minCodegraphCalls}"
            }
            if (maxAffected > config.maxBlastRadiusNodes) {
                reasons += "max_affected_nodes=$maxAffected > max_blast_radius_nodes=${config.maxBlastRadiusNodes}"
            }
            CodegraphCheckResult(
                enabled = true,
                receiptPath = config.receiptPath,
                receiptFound = true,
                passed = reasons.isEmpty(),
                codegraphCalls = codegraphCalls,
                maxAffectedNodes = maxAffected,
                minRequiredCalls = config.minCodegraphCalls,
                maxAllowedNodes = config.maxBlastRadiusNodes,
                message = if (reasons.isEmpty()) "passed" else reasons.joinToString("; "),
            )
        } catch (ex: Exception) {
            CodegraphCheckResult(
                enabled = true,
                receiptPath = config.receiptPath,
                receiptFound = true,
                passed = false,
                minRequiredCalls = config.minCodegraphCalls,
                maxAllowedNodes = config.maxBlastRadiusNodes,
                message = "invalid codegraph receipt JSON: ${Redactor.excerpt(ex.message ?: "parse error", 160)}",
            )
        }
    }

    private fun buildEnv(
        config: MaintainerConfig,
        repoRoot: Path,
        forkDir: Path?,
        generation: Int,
    ): Map<String, String> = linkedMapOf<String, String>().apply {
        put("OSM_REPO_ROOT", repoRoot.toAbsolutePath().normalize().toString())
        put("OSM_PROJECT", config.project)
        put("OSM_GENERATION", generation.toString())
        put("OSM_MANIFEST_PATH", repoRoot.resolve(config.dogfood.manifestPath).toAbsolutePath().normalize().toString())
        put("OSM_CODEGRAPH_RECEIPT", repoRoot.resolve(config.rulCodegraphMcp.receiptPath).toAbsolutePath().normalize().toString())
        put("RULITE_MCP_BIN", config.rulCodegraphMcp.binaryPath)
        if (forkDir != null) {
            put(config.dogfood.forkEnvVar, forkDir.toAbsolutePath().normalize().toString())
        }
    }

    private fun plannedStep(step: String, command: String) =
        LifecycleStepResult(step = step, command = command, exitCode = 0, durationMs = 0L, passed = true, detail = "dry-run")

    private fun CommandResult.passedSummaryNeeded(): Boolean = !succeeded

    companion object {
        const val MODE_DETECT_DRIFT = "detect-drift"
        const val MODE_SELFCHECK = "selfcheck"
        const val MODE_REBUILD_AND_RERUN = "rebuild-and-rerun"

        val VALID_RUN_MODES: Set<String> = sortedSetOf(
            MODE_DETECT_DRIFT,
            MODE_SELFCHECK,
            MODE_REBUILD_AND_RERUN,
        )
    }
}
