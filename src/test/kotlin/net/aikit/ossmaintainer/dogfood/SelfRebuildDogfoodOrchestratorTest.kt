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
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class SelfRebuildDogfoodOrchestratorTest {

    private val fixedClock: Clock = Clock.fixed(Instant.parse("2026-12-20T14:30:00Z"), ZoneOffset.UTC)

    @Test
    fun `detects unbuilt, up-to-date, fork head advanced, working tree patched, upstream sync, and forced rebuild`(@TempDir tempDir: Path) {
        val forkDir = tempDir.resolve("fork")
        val srcFile = forkDir.resolve("src/Agent.kt")
        Files.createDirectories(srcFile.parent)
        Files.writeString(srcFile, "class Agent\n", StandardCharsets.UTF_8)

        // Ignored build output must not affect tree hash
        val targetFile = forkDir.resolve("target/ignored.class")
        Files.createDirectories(targetFile.parent)
        Files.writeString(targetFile, "bytecode-v1", StandardCharsets.UTF_8)

        val config = MaintainerConfig.parse(MaintainerConfigTest.sampleYaml()).requireValid()
        val hashV1 = RuntimeDriftDetector.computeTreeHash(forkDir, config.dogfood.driftDetection.watchedPaths)!!
        Files.writeString(targetFile, "bytecode-v2", StandardCharsets.UTF_8)
        assertEquals(hashV1, RuntimeDriftDetector.computeTreeHash(forkDir, config.dogfood.driftDetection.watchedPaths))

        // 1. UNBUILT_GENERATION_0
        val unbuilt = RuntimeManifest.unbuilt(config.project, config.dogfood.runtimeName)
        val rUnbuilt = RuntimeDriftDetector.detect(config, unbuilt, "aaa1111", hashV1, "uuu1111")
        assertTrue(rUnbuilt.hasDrift)
        assertEquals(DriftReason.UNBUILT_GENERATION_0, rUnbuilt.primaryReason)

        // 2. UP_TO_DATE
        val ready = RuntimeManifest(
            project = config.project,
            runtimeName = config.dogfood.runtimeName,
            generation = 1,
            installedForkSha = "aaa1111",
            installedSourceHash = hashV1,
            upstreamHeadSha = "uuu1111",
            lastBuiltAt = "2026-12-20T14:00:00Z",
            status = RuntimeManifest.STATUS_READY,
            lastKnownGoodSha = "aaa1111",
            lastKnownGoodGeneration = 1,
        )
        val rClean = RuntimeDriftDetector.detect(config, ready, "aaa1111", hashV1, "uuu1111")
        assertFalse(rClean.hasDrift)
        assertEquals(DriftReason.UP_TO_DATE, rClean.primaryReason)

        // 3. FORK_HEAD_ADVANCED
        val rHead = RuntimeDriftDetector.detect(config, ready, "bbb2222", hashV1, "uuu1111")
        assertTrue(rHead.hasDrift)
        assertEquals(DriftReason.FORK_HEAD_ADVANCED, rHead.primaryReason)

        // 4. WORKING_TREE_PATCHED
        Files.writeString(srcFile, "class Agent { val patched = true }\n", StandardCharsets.UTF_8)
        val hashV2 = RuntimeDriftDetector.computeTreeHash(forkDir, config.dogfood.driftDetection.watchedPaths)!!
        assertNotEquals(hashV1, hashV2)
        val rPatched = RuntimeDriftDetector.detect(config, ready, "aaa1111", hashV2, "uuu1111")
        assertTrue(rPatched.hasDrift)
        assertEquals(DriftReason.WORKING_TREE_PATCHED, rPatched.primaryReason)

        // 5. UPSTREAM_SYNC_APPLIED
        val rUpstream = RuntimeDriftDetector.detect(config, ready, "aaa1111", hashV1, "uuu2222")
        assertTrue(rUpstream.hasDrift)
        assertEquals(DriftReason.UPSTREAM_SYNC_APPLIED, rUpstream.primaryReason)

        // 6. FORCED_REBUILD
        val rForced = RuntimeDriftDetector.detect(config, ready, "aaa1111", hashV1, "uuu1111", forceRebuild = true)
        assertTrue(rForced.hasDrift)
        assertEquals(DriftReason.FORCED_REBUILD, rForced.primaryReason)
    }

    @Test
    fun `rebuild-and-rerun auto bumps gen 0 to gen 1 then gen 2 after improve patches fork`(@TempDir tempDir: Path) {
        val repoRoot = tempDir.resolve("repo")
        val forkDir = tempDir.resolve("fork")
        val watchedFile = forkDir.resolve("src/Core.kt")
        Files.createDirectories(watchedFile.parent)
        Files.writeString(watchedFile, "class Core(val v: Int = 1)\n", StandardCharsets.UTF_8)
        writeCodegraphReceipt(repoRoot, "embabel-agent", passed = true, calls = 4, maxAffected = 9)

        val config = MaintainerConfig.parse(MaintainerConfigTest.sampleYaml(maxGenerations = 3)).requireValid()
        val commands = mutableListOf<String>()
        var improveCount = 0
        var headSha = "1111111"

        val runner = object : DogfoodCommandRunner {
            override fun run(command: String, workingDir: Path, env: Map<String, String>, timeout: Duration): CommandResult {
                if (command.startsWith("git rev-parse HEAD")) return CommandResult(0, "$headSha\n")
                if (command.startsWith("git rev-parse --verify upstream")) return CommandResult(0, "9999999\n")
                commands += "gen=${env["OSM_GENERATION"]}:$command"
                if (command == "echo improve") {
                    improveCount++
                    if (improveCount == 1) {
                        // First improvement run patches the fork -> must trigger gen 2 rebuild & re-run!
                        Files.writeString(watchedFile, "class Core(val v: Int = 2)\n", StandardCharsets.UTF_8)
                        headSha = "2222222"
                    }
                }
                if (command == "echo advisory-ok") {
                    return CommandResult(1, stderr = "non-blocking advisory warning")
                }
                return CommandResult(0, "ok")
            }
        }

        val orchestrator = SelfRebuildDogfoodOrchestrator(commandRunner = runner, clock = fixedClock)
        val report = orchestrator.execute(
            config = config,
            mode = SelfRebuildDogfoodOrchestrator.MODE_REBUILD_AND_RERUN,
            repoRoot = repoRoot,
            forkDir = forkDir,
        )

        assertEquals(0, report.generationBefore)
        assertEquals(2, report.generationAfter)
        assertTrue(report.rebuilt)
        assertTrue(report.patchTriggeredRebuild)
        assertFalse(report.rolledBack)
        assertEquals(RuntimeManifest.STATUS_READY, report.manifestStatus)
        assertEquals("2222222", report.lastKnownGoodSha)
        assertEquals(2, report.lastKnownGoodGeneration)
        assertTrue(report.gateRulCodegraphPassed)
        assertTrue(report.gateDogfoodSelfhostPassed)
        assertTrue(report.gateSelfRebuildRerunPassed)
        assertTrue(report.allBlockingGatesPassed)
        assertTrue(report.forkAutoMergeEligible)
        assertFalse(report.upstreamAutomationAllowed)
        assertEquals("tuannx", report.upstreamApprover)
        // Non-blocking advisory gate warned without failing blocking gates
        assertTrue(report.warnings.any { it.contains("GATE-CUSTOM-NONBLOCKING") })
        assertTrue(commands.contains("gen=1:echo build_fork"))
        assertTrue(commands.contains("gen=2:echo build_fork"))
        assertTrue(commands.contains("gen=2:echo selfcheck"))
        assertTrue(commands.contains("gen=2:echo smoke-ok"))

        val persisted = RuntimeDriftDetector.loadManifest(
            repoRoot.resolve(config.dogfood.manifestPath),
            config.project,
            config.dogfood.runtimeName,
        )
        assertEquals(2, persisted.generation)
        assertEquals("2222222", persisted.installedForkSha)
        assertEquals(RuntimeManifest.STATUS_READY, persisted.status)
    }

    @Test
    fun `broken patch rolls back to last_known_good_sha and blocks auto merge`(@TempDir tempDir: Path) {
        val repoRoot = tempDir.resolve("repo")
        val forkDir = tempDir.resolve("fork")
        val watchedFile = forkDir.resolve("src/Core.kt")
        Files.createDirectories(watchedFile.parent)
        Files.writeString(watchedFile, "class Core { fun broken() = true }\n", StandardCharsets.UTF_8)
        writeCodegraphReceipt(repoRoot, "embabel-agent", passed = true, calls = 3, maxAffected = 5)

        val config = MaintainerConfig.parse(MaintainerConfigTest.sampleYaml(rollbackOnGateFailure = true)).requireValid()
        val manifestPath = repoRoot.resolve(config.dogfood.manifestPath)
        RuntimeDriftDetector.saveManifest(
            manifestPath,
            RuntimeManifest(
                project = "embabel-agent",
                runtimeName = config.dogfood.runtimeName,
                generation = 1,
                installedForkSha = "aaaaaaa",
                installedSourceHash = "sha256:goodhash",
                upstreamHeadSha = "9999999",
                lastBuiltAt = "2026-12-20T12:00:00Z",
                status = RuntimeManifest.STATUS_READY,
                lastKnownGoodSha = "aaaaaaa",
                lastKnownGoodGeneration = 1,
            ),
        )

        val runner = object : DogfoodCommandRunner {
            override fun run(command: String, workingDir: Path, env: Map<String, String>, timeout: Duration): CommandResult {
                if (command.startsWith("git rev-parse HEAD")) return CommandResult(0, "badbad1\n")
                if (command.startsWith("git rev-parse --verify upstream")) return CommandResult(0, "9999999\n")
                // Broken patch fails blocking custom gate on gen 2!
                if (command == "echo smoke-ok") return CommandResult(1, stderr = "regression detected")
                return CommandResult(0, "ok")
            }
        }

        val orchestrator = SelfRebuildDogfoodOrchestrator(commandRunner = runner, clock = fixedClock)
        val report = orchestrator.execute(
            config = config,
            mode = SelfRebuildDogfoodOrchestrator.MODE_REBUILD_AND_RERUN,
            repoRoot = repoRoot,
            forkDir = forkDir,
        )

        assertTrue(report.rolledBack)
        assertEquals(RuntimeManifest.STATUS_ROLLED_BACK, report.manifestStatus)
        assertEquals("aaaaaaa", report.lastKnownGoodSha)
        assertEquals(1, report.lastKnownGoodGeneration)
        assertEquals(1, report.generationAfter)
        assertFalse(report.gateSelfRebuildRerunPassed)
        assertFalse(report.allBlockingGatesPassed)
        assertFalse(report.forkAutoMergeEligible)
        assertEquals(1, report.failedAttempts.size)
        assertTrue(report.failureReasons.any { it.contains("GATE-CUSTOM-SMOKE") })

        val persisted = RuntimeDriftDetector.loadManifest(manifestPath, config.project, config.dogfood.runtimeName)
        assertEquals(RuntimeManifest.STATUS_ROLLED_BACK, persisted.status)
        assertEquals("aaaaaaa", persisted.installedForkSha)
        assertEquals("aaaaaaa", persisted.lastKnownGoodSha)
        assertEquals(1, persisted.lastKnownGoodGeneration)
    }

    @Test
    fun `codegraph receipt threshold violation fails closed and triggers rollback`(@TempDir tempDir: Path) {
        val repoRoot = tempDir.resolve("repo")
        val forkDir = tempDir.resolve("fork")
        val watchedFile = forkDir.resolve("src/Core.kt")
        Files.createDirectories(watchedFile.parent)
        Files.writeString(watchedFile, "class Core\n", StandardCharsets.UTF_8)
        // Violates min_codegraph_calls (1 < 2) AND max_blast_radius_nodes (50 > 25)
        writeCodegraphReceipt(repoRoot, "embabel-agent", passed = true, calls = 1, maxAffected = 50)

        val config = MaintainerConfig.parse(MaintainerConfigTest.sampleYaml()).requireValid()
        val runner = object : DogfoodCommandRunner {
            override fun run(command: String, workingDir: Path, env: Map<String, String>, timeout: Duration): CommandResult {
                if (command.startsWith("git rev-parse HEAD")) return CommandResult(0, "ccccccc\n")
                return CommandResult(0, "ok")
            }
        }

        val report = SelfRebuildDogfoodOrchestrator(commandRunner = runner, clock = fixedClock).execute(
            config = config,
            mode = SelfRebuildDogfoodOrchestrator.MODE_REBUILD_AND_RERUN,
            repoRoot = repoRoot,
            forkDir = forkDir,
        )

        assertFalse(report.gateRulCodegraphPassed)
        assertFalse(report.gateSelfRebuildRerunPassed)
        assertFalse(report.forkAutoMergeEligible)
        assertTrue(report.failureReasons.any { it.contains("codegraph_calls=1") })
    }

    @Test
    fun `infinite patch loop stops at max_generations and fails closed`(@TempDir tempDir: Path) {
        val repoRoot = tempDir.resolve("repo")
        val forkDir = tempDir.resolve("fork")
        val watchedFile = forkDir.resolve("src/Core.kt")
        Files.createDirectories(watchedFile.parent)
        Files.writeString(watchedFile, "v0\n", StandardCharsets.UTF_8)
        writeCodegraphReceipt(repoRoot, "embabel-agent", passed = true, calls = 3, maxAffected = 3)

        val config = MaintainerConfig.parse(MaintainerConfigTest.sampleYaml(maxGenerations = 2)).requireValid()
        var counter = 0
        val runner = object : DogfoodCommandRunner {
            override fun run(command: String, workingDir: Path, env: Map<String, String>, timeout: Duration): CommandResult {
                if (command.startsWith("git rev-parse HEAD")) return CommandResult(0, "000000$counter\n")
                if (command == "echo improve") {
                    counter++
                    Files.writeString(watchedFile, "v$counter\n", StandardCharsets.UTF_8)
                }
                return CommandResult(0, "ok")
            }
        }

        val report = SelfRebuildDogfoodOrchestrator(commandRunner = runner, clock = fixedClock).execute(
            config = config,
            mode = SelfRebuildDogfoodOrchestrator.MODE_REBUILD_AND_RERUN,
            repoRoot = repoRoot,
            forkDir = forkDir,
        )

        assertFalse(report.gateSelfRebuildRerunPassed)
        assertFalse(report.allBlockingGatesPassed)
        assertTrue(report.failureReasons.any { it.contains("max_generations=2") })
    }

    @Test
    fun `process runner scrubs secrets and redacts tokens in output`(@TempDir tempDir: Path) {
        val env = mutableMapOf(
            "GITHUB_TOKEN" to "secret-tok",
            "OPENAI_API_KEY" to "sk-secret",
            "DB_PASSWORD" to "pw",
            "EMBABEL_FORK_DIR" to "/safe/path",
            "PATH" to "/usr/bin:/bin",
        )
        ProcessDogfoodCommandRunner.scrubEnvironment(env)
        assertFalse(env.containsKey("GITHUB_TOKEN"))
        assertFalse(env.containsKey("OPENAI_API_KEY"))
        assertFalse(env.containsKey("DB_PASSWORD"))
        assertEquals("/safe/path", env["EMBABEL_FORK_DIR"])

        val syntheticPrefix = "ghp_"
        val syntheticToken = syntheticPrefix + "1234567890".repeat(3)
        val res = ProcessDogfoodCommandRunner().run(
            command = "echo $syntheticToken",
            workingDir = tempDir,
            env = mapOf("EMBABEL_FORK_DIR" to "/safe/path"),
            timeout = Duration.ofSeconds(5),
        )
        assertTrue(res.succeeded)
        assertTrue(res.stdout.contains("[REDACTED]"))
        assertFalse(res.stdout.contains("${syntheticPrefix}1234567890"))
    }

    @Test
    fun `DogfoodCli validates configs, runs dry-run rebuild-and-rerun, emits JSON, and rejects invalid flags`(@TempDir tempDir: Path) {
        val repoRoot = tempDir.resolve("repo")
        val yamlPath = MaintainerConfig.configPath(repoRoot, "embabel-agent")
        Files.createDirectories(yamlPath.parent)
        Files.writeString(yamlPath, MaintainerConfigTest.sampleYaml(), StandardCharsets.UTF_8)

        val outJson = tempDir.resolve("report.json")
        assertEquals(0, DogfoodCli.run(arrayOf("--help")))
        assertEquals(2, DogfoodCli.run(arrayOf("--unknown-flag")))
        assertEquals(
            0,
            DogfoodCli.run(
                arrayOf(
                    "--repo-root", repoRoot.toString(),
                    "--project", "embabel-agent",
                    "--mode", "validate-configs",
                    "--set", "threshold.max_changed_files_per_task=10",
                ),
            ),
        )
        assertEquals(
            0,
            DogfoodCli.run(
                arrayOf(
                    "--repo-root", repoRoot.toString(),
                    "--project", "embabel-agent",
                    "--mode", "rebuild-and-rerun",
                    "--dry-run",
                    "--output-json", outJson.toString(),
                ),
            ),
        )
        val json = Files.readString(outJson, StandardCharsets.UTF_8)
        assertTrue(json.contains("\"dry_run\" : true"))
        assertTrue(json.contains("\"GATE-RUL-CODEGRAPH\" : true"))
        assertTrue(json.contains("\"GATE-SELF-REBUILD-RERUN\" : true"))
    }

    private fun writeCodegraphReceipt(
        repoRoot: Path,
        project: String,
        passed: Boolean,
        calls: Int,
        maxAffected: Int,
    ) {
        val receipt = repoRoot.resolve("triage-state/$project/benchmarks/codegraph-receipt.json")
        Files.createDirectories(receipt.parent)
        Files.writeString(
            receipt,
            """
            {
              "schema_version": "1.0",
              "project": "$project",
              "language": "jvm-kotlin",
              "mcp_binary_version": "0.2.0+335377d1",
              "ingested_nodes": 120,
              "ingested_edges": 340,
              "codegraph_calls": $calls,
              "blast_radius_calls": 2,
              "lookup_calls": 1,
              "max_affected_nodes": $maxAffected,
              "hub_fanout_delta": 0,
              "passed": $passed,
              "timestamp": "2026-12-20T14:30:00Z"
            }
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )
    }
}
