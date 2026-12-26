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

import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.config.PromptCachingSettings
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.harness.ArcadeCodeOptimizerAgent
import net.aikit.ossmaintainer.harness.ArcadeModuleMetrics
import net.aikit.ossmaintainer.harness.ArcadeOptimizerMain
import net.aikit.ossmaintainer.harness.ArcadeRepoSnapshot
import net.aikit.ossmaintainer.harness.ArcadeSmellEntry
import net.aikit.ossmaintainer.harness.ContextCompactionPolicy
import net.aikit.ossmaintainer.harness.HarnessRunMetric
import net.aikit.ossmaintainer.harness.InstructionProfile
import net.aikit.ossmaintainer.harness.InstructionRegistry
import net.aikit.ossmaintainer.harness.OptimizationRunRequest
import net.aikit.ossmaintainer.harness.OptimizationTask
import net.aikit.ossmaintainer.harness.OptimizerCliOptions
import net.aikit.ossmaintainer.harness.OptimizerGoal
import net.aikit.ossmaintainer.llm.FreeLlmPort
import net.aikit.ossmaintainer.llm.LlmCompletionRequest
import net.aikit.ossmaintainer.llm.LlmCompletionResponse
import net.aikit.ossmaintainer.llm.LlmTokenUsage
import net.aikit.ossmaintainer.vitals.VitalsSimulationRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class ArcadeEpochCompactionTest {

    @Test
    fun `history stays 100 percent append-only within an epoch and respects policy guards`() {
        val policy = ContextCompactionPolicy(enabled = true, maxHistoryChars = 1_200, keepRecentTurns = 4)
        val history = mutableListOf(
            "### Turn 1 (read_file)\nFILE: mod/A.kt (lines 1..10 of 10)\n" + "a".repeat(200),
            "### Turn 2 (read_file)\nFILE: mod/B.kt (lines 1..10 of 10)\n" + "b".repeat(200),
            "### Turn 3 (edit_file)\nOK: Updated 'mod/A.kt' (12 lines)\n" + "c".repeat(200),
            "### Turn 4 (run_arcade)\n[run_arcade -> FAIL]\n" + "d".repeat(200),
        )
        val snapshotBefore = history.toList()

        // Below maxHistoryChars AND history.size == keepRecentTurns -> no compaction
        val underBudget = ArcadeCodeOptimizerAgent.compactHistoryEpochIfNeeded(history, policy, currentEpoch = 0)
        assertFalse(underBudget.compacted)
        assertEquals(0, underBudget.epochNumber)
        assertEquals(snapshotBefore, history)

        // Exceeds maxHistoryChars but history.size == keepRecentTurns -> must NOT compact
        val largeFourEntries = MutableList(4) { i ->
            "### Turn ${i + 1} (read_file)\nFILE: mod/F$i.kt (lines 1..5 of 5)\n" + "x".repeat(400)
        }
        val fourBefore = largeFourEntries.toList()
        val tooFewTurns = ArcadeCodeOptimizerAgent.compactHistoryEpochIfNeeded(largeFourEntries, policy, currentEpoch = 0)
        assertFalse(tooFewTurns.compacted)
        assertEquals(fourBefore, largeFourEntries)

        // Disabled policy never compacts
        val fiveLargeEntries = (largeFourEntries + "### Turn 5 (read_file)\n" + "y".repeat(400)).toMutableList()
        val fiveBefore = fiveLargeEntries.toList()
        val disabled = ArcadeCodeOptimizerAgent.compactHistoryEpochIfNeeded(
            fiveLargeEntries,
            policy.copy(enabled = false),
            currentEpoch = 0,
        )
        assertFalse(disabled.compacted)
        assertEquals(fiveBefore, fiveLargeEntries)
    }

    @Test
    fun `triggers epoch compaction above maxHistoryChars and carries forward across multiple epochs`() {
        val policy = ContextCompactionPolicy(enabled = true, maxHistoryChars = 1_500, keepRecentTurns = 3)
        val history = mutableListOf(
            "### Turn 1 (read_file)\nThought: read A\n[read_file -> OK]\nFILE: mod/A.kt (lines 1..20 of 20)\n" + "x".repeat(320),
            "### Turn 2 (read_file, edit_file)\nThought: edit A\n[read_file -> OK]\n[cache-ref: mod/B.kt unchanged since Turn 1]\n[edit_file -> OK]\nOK: Updated 'mod/A.kt' (25 lines)\n" + "y".repeat(320),
            "### Turn 3 (move_file, run_maven, run_arcade)\nThought: move and check\n[move_file -> OK]\nOK: Moved 'mod/C.kt' -> 'mod/sub/C.kt' (pkg a -> a.sub)\n[run_maven -> OK]\nPASS\n[run_arcade -> FAIL]\nno improvement\n" + "z".repeat(320),
            "### Turn 4 (read_file)\nThought: read D\n[read_file -> OK]\nFILE: mod/D.kt (lines 1..10 of 10)\n" + "w".repeat(260),
            "### Turn 5 (edit_file)\nThought: edit D\n[edit_file -> OK]\nOK: Updated 'mod/D.kt' (15 lines)\n" + "v".repeat(260),
            "### Turn 6 (run_arcade)\nThought: check\n[run_arcade -> OK]\nimproved\n" + "u".repeat(260),
        )
        val recentExpectedEpoch1 = history.takeLast(3)
        val epoch1 = ArcadeCodeOptimizerAgent.compactHistoryEpochIfNeeded(history, policy, currentEpoch = 0)
        assertTrue(epoch1.compacted)
        assertEquals(1, epoch1.epochNumber)
        assertEquals(3, epoch1.compactedEntriesCount)
        assertEquals(1, epoch1.startTurn)
        assertEquals(3, epoch1.endTurn)
        assertTrue(epoch1.charsSaved > 0)
        assertEquals(4, history.size)
        assertEquals(recentExpectedEpoch1, history.drop(1))

        val cp1 = history.first()
        assertTrue(cp1.startsWith("### [Compacted Epoch #1: Turns 1..3]"), cp1)
        assertTrue(cp1.contains("mod/A.kt"), cp1)
        assertTrue(cp1.contains("mod/B.kt"), cp1)
        assertTrue(cp1.contains("edit:mod/A.kt"), cp1)
        assertTrue(cp1.contains("move:mod/C.kt->mod/sub/C.kt"), cp1)
        assertTrue(cp1.contains("T3:run_maven=OK"), cp1)
        assertTrue(cp1.contains("T3:run_arcade=FAIL"), cp1)

        // Checkpoint-only prefix (size == keepRecentTurns + 1) must NOT trigger a redundant compaction
        val cpOnlyPolicy = policy.copy(maxHistoryChars = 200)
        val cpOnlyBefore = history.toList()
        val noOp = ArcadeCodeOptimizerAgent.compactHistoryEpochIfNeeded(history, cpOnlyPolicy, currentEpoch = 1)
        assertFalse(noOp.compacted)
        assertEquals(1, noOp.epochNumber)
        assertEquals(cpOnlyBefore, history)

        // Append more turns in Epoch 1 until Epoch 2 triggers
        history += "### Turn 7 (create_file)\nThought: create E\n[create_file -> OK]\nOK: Created 'mod/E.kt' (10 lines)\n" + "m".repeat(450)
        history += "### Turn 8 (run_maven)\nThought: test\n[run_maven -> FAIL]\ncompile err\n" + "n".repeat(450)
        val recentExpectedEpoch2 = history.takeLast(3)
        val epoch2 = ArcadeCodeOptimizerAgent.compactHistoryEpochIfNeeded(history, policy, currentEpoch = epoch1.epochNumber)
        assertTrue(epoch2.compacted)
        assertEquals(2, epoch2.epochNumber)
        // Turns 4 and 5 were newly compacted (cp1 was already compacted) -> count is 2
        assertEquals(2, epoch2.compactedEntriesCount)
        assertEquals(1, epoch2.startTurn)
        assertEquals(5, epoch2.endTurn)
        assertTrue(epoch2.charsSaved > 0)
        assertEquals(4, history.size)
        assertEquals(recentExpectedEpoch2, history.drop(1))

        val cp2 = history.first()
        assertTrue(cp2.startsWith("### [Compacted Epoch #2: Turns 1..5]"), cp2)
        // Preserves Epoch 1 facts + adds Turn 4..5 facts
        assertTrue(cp2.contains("mod/A.kt"), cp2)
        assertTrue(cp2.contains("mod/D.kt"), cp2)
        assertTrue(cp2.contains("edit:mod/D.kt"), cp2)
        assertTrue(cp2.contains("T3:run_maven=OK"), cp2)
    }

    @Test
    fun `agent optimize loop preserves intra-epoch KV prefix, triggers compaction, invalidates stale readCache, and records metrics`(@TempDir tempDir: Path) {
        initTempGitRepo(tempDir)
        val mod = "mod-a"
        val srcFile = tempDir.resolve("$mod/src/main/kotlin/com/example/Target.kt")
        Files.createDirectories(srcFile.parent)
        val fillerBody = (1..25).joinToString("\n") { "    fun helper$it(): Int = $it" }
        Files.writeString(
            srcFile,
            "/* Apache License, Version 2.0 */\npackage com.example\n\nclass Target {\n$fillerBody\n}\n",
        )
        val otherFile = tempDir.resolve("$mod/src/main/kotlin/com/example/Other.kt")
        val otherBody = (1..25).joinToString("\n") { "    fun other$it(): Int = $it" }
        Files.writeString(
            otherFile,
            "/* Apache License, Version 2.0 */\npackage com.example\n\nclass Other {\n$otherBody\n}\n",
        )
        git(tempDir, "add", "-A")
        git(tempDir, "commit", "-m", "initial")

        val baseline = ArcadeRepoSnapshot(
            0,
            0,
            0,
            listOf(
                ArcadeModuleMetrics(
                    mod,
                    20,
                    listOf(ArcadeSmellEntry("Concern Overload", "high", listOf("com.example"), "overload")),
                ),
            ),
        )

        val seenUserPrompts = mutableListOf<String>()
        val targetRel = "$mod/src/main/kotlin/com/example/Target.kt"
        val otherRel = "$mod/src/main/kotlin/com/example/Other.kt"

        var call = 0
        val fakeLlm = object : FreeLlmPort {
            override val providerName: String = "fake"
            override val modelName: String = "fake-model"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
                call++
                seenUserPrompts += request.userPrompt
                val json = when (call) {
                    1 -> """{"thought":"read target","actions":[{"tool":"read_file","args":{"path":"$targetRel"}}]}"""
                    2 -> """{"thought":"read other","actions":[{"tool":"read_file","args":{"path":"$otherRel"}}]}"""
                    3 -> """{"thought":"read target again in epoch 0","actions":[{"tool":"read_file","args":{"path":"$targetRel"}}]}"""
                    4 -> """{"thought":"check baseline arcade","actions":[{"tool":"run_arcade","args":{}}]}"""
                    5 -> """{"thought":"read other while turn 2 is still in recent tail","actions":[{"tool":"read_file","args":{"path":"$otherRel"}}]}"""
                    6 -> """{"thought":"read target after turn 1 was compacted","actions":[{"tool":"read_file","args":{"path":"$targetRel"}}]}"""
                    else -> """{"thought":"edit target","actions":[{"tool":"edit_file","args":{"path":"$targetRel","search":"fun helper1(): Int = 1","replace":"fun helper1(): Int = 10"}}]}"""
                }
                return LlmCompletionResponse(
                    text = json,
                    provider = "fake",
                    model = "fake-model",
                    usage = LlmTokenUsage(promptTokens = 1000, completionTokens = 50, promptCacheHitTokens = 950, promptCacheMissTokens = 50),
                )
            }
        }

        val agent = ArcadeCodeOptimizerAgent(
            llm = fakeLlm,
            reflectorLlm = object : FreeLlmPort {
                override val providerName: String = "fake"
                override val modelName: String = "fake-model"
                override fun complete(request: LlmCompletionRequest): LlmCompletionResponse =
                    LlmCompletionResponse("""{"rule":"","category":"none"}""", "fake", "fake-model")
            },
            killSwitch = KillSwitch(OssMaintainerSettings(dryRun = true)),
            clock = Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"), ZoneOffset.UTC),
            arcadeSnapshotRunner = { baseline },
        )

        val task = OptimizationTask(
            taskId = "smell-mod-a",
            taskType = "high_smell",
            module = mod,
            targetPackages = listOf("com.example"),
            description = "Refactor Target",
            branchName = "auto/arcade-smell-mod-a",
            prTitle = "refactor: Target",
            edgeSummary = "com.example",
        )
        // maxHistoryChars=1_200, keepRecentTurns=3:
        // Turns 1..3 stay <= keepRecentTurns (no compact yet, 100% append-only in Epoch 0).
        // Turn 4 (run_arcade) pushes size=4 > 3 and chars > 1_200 -> compacts Turn 1 into Epoch #1!
        val res = agent.optimize(
            OptimizationRunRequest(
                targetRepoSlug = "AIKitLLC/embabel-agent",
                worktreeDir = tempDir,
                baseSha = "0123456789abcdef",
                task = task,
                baselineSnapshot = baseline,
                instructionProfile = InstructionProfile("v3.0", "sys"),
                maxTurns = 7,
                maxStagnantAttempts = 5,
                compactionPolicy = ContextCompactionPolicy(
                    enabled = true,
                    maxHistoryChars = 1_200,
                    keepRecentTurns = 3,
                ),
            ),
        )

        assertTrue(res.compactionsTriggered >= 1, "Expected at least 1 compaction, got ${res.compactionsTriggered}")
        assertTrue(res.compactedHistoryEntries >= 1)
        assertTrue(res.charsSavedByCompaction > 0)
        assertEquals(res.compactionsTriggered, res.metric.compactionsTriggered)
        assertEquals(res.compactedHistoryEntries, res.metric.compactedHistoryEntries)
        assertEquals(res.charsSavedByCompaction, res.metric.charsSavedByCompaction)

        // Intra-epoch append-only KV-prefix check: Turns 1..4 in Epoch 0 share exact append-only history prefix
        val p1Static = seenUserPrompts[0].substringBefore("\nTurn 1/")
        assertTrue(seenUserPrompts[1].startsWith(p1Static), "Turn 2 must preserve Turn 1 static prefix")
        val p2HistoryEnd = seenUserPrompts[1].substringBeforeLast("\nTurn 2/")
        assertTrue(seenUserPrompts[2].startsWith(p2HistoryEnd), "Turn 3 must preserve Turn 2 append-only history prefix")
        val p3HistoryEnd = seenUserPrompts[2].substringBeforeLast("\nTurn 3/")
        assertTrue(seenUserPrompts[3].startsWith(p3HistoryEnd), "Turn 4 must preserve Turn 3 append-only history prefix")
        assertTrue(seenUserPrompts[3].contains("[cache-ref: $targetRel unchanged since Turn 1]"), seenUserPrompts[3])

        // After Turn 4, Turn 1 was compacted into Epoch #1 -> Turn 5 sees Epoch #1 + Turns 2..4 intact
        assertTrue(seenUserPrompts[4].contains("### [Compacted Epoch #1: Turns 1..1]"), seenUserPrompts[4])
        assertTrue(seenUserPrompts[4].contains("FILE: $otherRel"), seenUserPrompts[4])

        // Turn 5 reads Other.kt (from non-compacted Turn 2) -> still deduplicates with cache-ref!
        // Note: Turn 5 itself triggers Epoch #2 (compacting Turn 2), so Turn 6 prompt shows Turn 5's cache-ref inside recent tail
        assertTrue(seenUserPrompts[5].contains("[cache-ref: $otherRel unchanged since Turn 2]"), seenUserPrompts[5])

        // Turn 6 reads Target.kt after Turn 1 was compacted -> receives full FILE: content (not stale cache-ref!)
        assertTrue(seenUserPrompts[6].contains("FILE: $targetRel"), "Expected full re-read after Turn 1 was compacted:\n${seenUserPrompts[6]}")

        // HarnessRunMetric round-trip through JSONL (both new and legacy rows)
        val jsonLine = InstructionRegistry.serializeMetricLine(res.metric)
        val parsed = InstructionRegistry.parseMetricsJsonl(jsonLine).single()
        assertEquals(res.compactionsTriggered, parsed.compactionsTriggered)
        assertEquals(res.compactedHistoryEntries, parsed.compactedHistoryEntries)
        assertEquals(res.charsSavedByCompaction, parsed.charsSavedByCompaction)

        val legacyLine = """{"runId":"legacy-1","timestamp":"2026-12-20T00:00:00Z","instructionVersion":"v1","model":"m","targetRepo":"r","module":"mod","taskId":"t","taskType":"cycle","baseSha":"abc","turnsUsed":1,"llmCalls":1,"compileFailures":0,"spotlessFailures":0,"cyclesBefore":1,"cyclesAfter":1,"smellsBefore":1,"smellsAfter":1,"highSmellsBefore":1,"highSmellsAfter":1,"outcome":"FAILED_BUDGET"}"""
        val legacyParsed = InstructionRegistry.parseMetricsJsonl(legacyLine).single()
        assertEquals(0, legacyParsed.compactionsTriggered)
        assertEquals(0, legacyParsed.compactedHistoryEntries)
        assertEquals(0, legacyParsed.charsSavedByCompaction)
    }

    @Test
    fun `OptimizerCliOptions parses compaction flags and env overrides cleanly`() {
        val defaults = OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo"), env = { null })
        assertTrue(defaults.compactionEnabled)
        assertEquals(ContextCompactionPolicy.DEFAULT_MAX_HISTORY_CHARS, defaults.compactMaxChars)
        assertEquals(ContextCompactionPolicy.DEFAULT_KEEP_RECENT_TURNS, defaults.compactKeepRecent)

        val viaEnv = OptimizerCliOptions.parse(
            arrayOf("--target-dir=/tmp/repo"),
            env = { key ->
                when (key) {
                    "OSM_CONTEXT_COMPACT_MAX_CHARS" -> "32000"
                    "OSM_CONTEXT_COMPACT_KEEP_RECENT" -> "6"
                    "OSM_CONTEXT_COMPACT_ENABLED" -> "false"
                    else -> null
                }
            },
        )
        assertFalse(viaEnv.compactionEnabled)
        assertEquals(32_000, viaEnv.compactMaxChars)
        assertEquals(6, viaEnv.compactKeepRecent)
        assertEquals(ContextCompactionPolicy(enabled = false, maxHistoryChars = 32_000, keepRecentTurns = 6), viaEnv.toCompactionPolicy())

        val viaCliEquals = OptimizerCliOptions.parse(
            arrayOf(
                "--target-dir=/tmp/repo",
                "--compact-max-chars=24000",
                "--compact-keep-recent=5",
                "--no-auto-compact",
            ),
            env = { null },
        )
        assertFalse(viaCliEquals.compactionEnabled)
        assertEquals(24_000, viaCliEquals.compactMaxChars)
        assertEquals(5, viaCliEquals.compactKeepRecent)

        val viaCliSpaced = OptimizerCliOptions.parse(
            arrayOf(
                "--target-dir=/tmp/repo",
                "--compact-max-chars",
                "16000",
                "--compact-keep-recent",
                "3",
            ),
            env = { null },
        )
        assertTrue(viaCliSpaced.compactionEnabled)
        assertEquals(16_000, viaCliSpaced.compactMaxChars)
        assertEquals(3, viaCliSpaced.compactKeepRecent)

        assertThrows(IllegalArgumentException::class.java) {
            OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo", "--compact-max-chars=0"), env = { null })
        }
        assertThrows(IllegalArgumentException::class.java) {
            OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo", "--compact-keep-recent=0"), env = { null })
        }
    }

    @Test
    fun `simulatePrefixCacheHitRate achieves at least 95 percent with default and epoch-compacting policies`() {
        val defaultRate = VitalsSimulationRunner.simulatePrefixCacheHitRate(turns = 40)
        assertTrue(defaultRate >= 95.0, "Expected default V05 simulation >= 95%, got $defaultRate%")

        // Even across a 60-turn session with compaction threshold configured, epoch-only compaction keeps KV hit rate >= 95%
        val compactedRate = VitalsSimulationRunner.simulatePrefixCacheHitRate(
            turns = 60,
            compactionPolicy = ContextCompactionPolicy(enabled = true, maxHistoryChars = 12_000, keepRecentTurns = 4),
        )
        assertTrue(compactedRate >= 95.0, "Expected epoch-compacted simulation >= 95%, got $compactedRate%")
    }

    @Test
    fun `resolveEffectiveCacheAndCompaction merges MaintainerConfig, env overrides, and CLI flags with precedence`() {
        val repoRoot = Path.of(".").toAbsolutePath().normalize()

        // 1. MaintainerConfig defaults from maintainers/embabel-agent/maintainer.yaml
        val cliDefault = OptimizerCliOptions.parse(
            arrayOf("--target-dir=/tmp/repo", "--target-repo=${RepoRef.FORK.fullName}"),
            env = { null },
        )
        val (yamlCache, yamlCompact) = ArcadeOptimizerMain.resolveEffectiveCacheAndCompaction(
            options = cliDefault,
            configRoot = repoRoot,
            env = { null },
        )
        assertTrue(yamlCache.enabled)
        assertEquals("in_memory", yamlCache.promptCacheRetention)
        assertEquals("osm", yamlCache.promptCacheKeyPrefix)
        assertTrue(yamlCompact.enabled)
        assertEquals(240_000, yamlCompact.maxHistoryChars)
        assertEquals(4, yamlCompact.keepRecentTurns)

        // 2. Env overrides YAML, and CLI overrides env
        val envMap = mapOf(
            "OSM_PROMPT_CACHE_RETENTION" to "24h",
            "OSM_PROMPT_CACHE_KEY_PREFIX" to "osm-ci",
            "OSM_CONTEXT_COMPACT_MAX_CHARS" to "60000",
            "OSM_CONTEXT_COMPACT_KEEP_RECENT" to "6",
        )
        val cliOverriding = OptimizerCliOptions.parse(
            arrayOf("--target-dir=/tmp/repo", "--compact-max-chars=22000", "--no-auto-compact"),
            env = { envMap[it] },
        )
        val (envCache, cliCompact) = ArcadeOptimizerMain.resolveEffectiveCacheAndCompaction(
            options = cliOverriding,
            configRoot = repoRoot,
            env = { envMap[it] },
        )
        assertEquals("24h", envCache.promptCacheRetention)
        assertEquals("osm-ci", envCache.promptCacheKeyPrefix)
        assertFalse(cliCompact.enabled)
        assertEquals(22_000, cliCompact.maxHistoryChars)
        assertEquals(6, cliCompact.keepRecentTurns)
    }

    @Test
    fun `OptimizationRunRequest promptCaching wires cacheRoutingKey and promptCacheRetention into LlmCompletionRequest`(@TempDir tempDir: Path) {
        val worktree = tempDir.resolve("repo")
        Files.createDirectories(worktree.resolve("src"))
        Files.writeString(worktree.resolve("src/A.kt"), "package demo\n")
        initTempGitRepo(worktree)
        git(worktree, "add", ".")
        git(worktree, "commit", "-m", "init")
        val baseSha = "abcdef0123456789abcdef0123456789abcdef01"

        val capturedRequests = mutableListOf<LlmCompletionRequest>()
        val fakeLlm = object : FreeLlmPort {
            override val providerName: String = "custom-openai"
            override val modelName: String = "gpt-5"
            override fun complete(request: LlmCompletionRequest): LlmCompletionResponse {
                capturedRequests += request
                return LlmCompletionResponse(
                    text = """{"thought":"done","actions":[{"tool":"finish","args":{"summary":"ok"}}]}""",
                    provider = "custom-openai",
                    model = "gpt-5",
                    usage = LlmTokenUsage(promptTokens = 100, completionTokens = 20),
                )
            }
        }
        val baseline = ArcadeRepoSnapshot(
            specErrors = 0,
            specWarnings = 0,
            unmappedEntities = 0,
            modules = listOf(
                ArcadeModuleMetrics(
                    "mod-a",
                    1,
                    listOf(ArcadeSmellEntry("c", "info", listOf("src"), "smell")),
                ),
            ),
        )
        val agent = ArcadeCodeOptimizerAgent(
            llm = fakeLlm,
            reflectorLlm = fakeLlm,
            killSwitch = KillSwitch(OssMaintainerSettings(dryRun = true)),
            clock = Clock.fixed(Instant.parse("2026-12-24T12:00:00Z"), ZoneOffset.UTC),
            arcadeSnapshotRunner = { baseline },
        )
        val task = OptimizationTask(
            taskId = "cache-glue-task",
            taskType = "high_smell",
            module = "mod-a",
            targetPackages = listOf("src"),
            description = "Verify prompt cache settings wiring",
            branchName = "refactor/cache-glue",
            prTitle = "refactor(mod-a): cache glue",
            edgeSummary = "src",
        )
        val profile = InstructionProfile("v1", "Verify prompt cache settings.")

        agent.optimize(
            OptimizationRunRequest(
                targetRepoSlug = "AIKitLLC/embabel-agent",
                worktreeDir = worktree,
                baseSha = baseSha,
                task = task,
                baselineSnapshot = baseline,
                instructionProfile = profile,
                maxTurns = 2,
                goal = OptimizerGoal.PERFORMANCE,
                promptCaching = PromptCachingSettings(
                    enabled = true,
                    promptCacheRetention = "24h",
                    promptCacheKeyPrefix = "osm-test",
                ),
            ),
        )
        assertEquals("osm-test-performance-embabel-agent", capturedRequests.first().cacheRoutingKey)
        assertEquals("24h", capturedRequests.first().promptCacheRetention)

        capturedRequests.clear()
        agent.optimize(
            OptimizationRunRequest(
                targetRepoSlug = "AIKitLLC/embabel-agent",
                worktreeDir = worktree,
                baseSha = baseSha,
                task = task,
                baselineSnapshot = baseline,
                instructionProfile = profile,
                maxTurns = 2,
                promptCaching = PromptCachingSettings(enabled = false, promptCacheRetention = "24h"),
            ),
        )
        assertNull(capturedRequests.first().cacheRoutingKey)
        assertNull(capturedRequests.first().promptCacheRetention)
    }

    @Test
    fun `metricForSkippedDuplicatePr rewrites PR_OPENED without URL to VERIFIED_DRY_RUN duplicate_pr_skipped`() {
        val original = HarnessRunMetric(
            runId = "r-dup",
            timestamp = "2026-12-25T00:51:16Z",
            instructionVersion = "v1",
            model = "deepseek/deepseek-flash",
            targetRepo = "AIKitLLC/embabel-agent",
            module = "embabel-agent-api",
            taskId = "perf-embabel-agent-api-validation",
            taskType = "perf",
            baseSha = "abc1234",
            turnsUsed = 18,
            llmCalls = 18,
            compileFailures = 0,
            spotlessFailures = 0,
            cyclesBefore = 0,
            cyclesAfter = 0,
            smellsBefore = 0,
            smellsAfter = 0,
            highSmellsBefore = 0,
            highSmellsAfter = 0,
            outcome = HarnessRunMetric.OUTCOME_PR_OPENED,
            prUrl = "",
        )
        val rewritten = net.aikit.ossmaintainer.harness.metricForSkippedDuplicatePr(original)
        assertEquals(HarnessRunMetric.OUTCOME_VERIFIED_DRY_RUN, rewritten.outcome)
        assertEquals("duplicate_pr_skipped", rewritten.failureCategory)
        assertEquals("", rewritten.prUrl)
        assertTrue(rewritten.succeeded)
    }

    @Test
    fun `checkpoint keeps newest files edits and checks when the bounded fact lists overflow`() {
        val policy = ContextCompactionPolicy(enabled = true, maxHistoryChars = 6_000, keepRecentTurns = 2)
        val history = (1..30).map { turn ->
            buildString {
                appendLine("### Turn $turn (read_file, edit_file, run_maven, run_arcade)")
                appendLine("Thought: step $turn")
                appendLine("FILE: mod/F$turn.kt (lines 1..10 of 10)")
                appendLine("[edit_file -> OK]")
                appendLine("OK: Updated 'mod/F$turn.kt' (11 lines)")
                appendLine("[run_maven -> ${if (turn % 2 == 0) "OK" else "FAIL"}]")
                appendLine("[run_arcade -> FAIL]")
                appendLine("x".repeat(120))
            }
        }.toMutableList()

        val outcome = ArcadeCodeOptimizerAgent.compactHistoryEpochIfNeeded(history, policy, currentEpoch = 0)

        assertTrue(outcome.compacted, "Expected the 30-turn history to exceed the compaction budget")
        val checkpoint = history.first()
        assertEquals(3, history.size, "checkpoint + keepRecentTurns=2 must remain")

        // Files read / edits are capped at 24 newest (Turns 5..28); Turn 1 must be evicted first.
        assertTrue(checkpoint.contains("mod/F28.kt"), checkpoint)
        assertTrue(checkpoint.contains("edit:mod/F28.kt"), checkpoint)
        assertFalse(checkpoint.contains("mod/F1.kt"), checkpoint)
        assertFalse(checkpoint.contains("edit:mod/F1.kt"), checkpoint)

        // Checks are capped at 12 newest (Turns 23..28); old Turn 1 checks must not crowd them out.
        assertTrue(checkpoint.contains("T28:run_arcade=FAIL"), checkpoint)
        assertTrue(checkpoint.contains("T28:run_maven=OK"), checkpoint)
        assertFalse(checkpoint.contains("T1:run_maven=FAIL"), checkpoint)
        assertFalse(checkpoint.contains("T1:run_arcade=FAIL"), checkpoint)

        // The bounded lists still advertise how many older facts were elided, and stay legal.
        assertTrue(checkpoint.contains("(+4 more)"), checkpoint)
        assertTrue(checkpoint.contains("(+44 more)"), checkpoint)
        assertTrue(checkpoint.length <= ArcadeCodeOptimizerAgent.MAX_HISTORY_ENTRY_CHARS)
        assertTrue(ArcadeCodeOptimizerAgent.EpochHistoryCompactor.totalHistoryChars(history) <= policy.maxHistoryChars)
    }

    @Test
    fun `default 240k maxHistoryChars compacts 49-turn 8k-char run in 1-2 epochs`() {
        val policy = ContextCompactionPolicy()
        assertEquals(240_000, policy.maxHistoryChars)
        val history = mutableListOf<String>()
        var epoch = 0
        var compactions = 0
        for (turn in 1..49) {
            val header = "### Turn $turn (read_file)\nThought: Inspecting File$turn.kt\nObservation: "
            val body = "x".repeat((8_000 - header.length).coerceAtLeast(1))
            history += header + body
            val outcome = ArcadeCodeOptimizerAgent.EpochHistoryCompactor.compactIfNeeded(history, policy, epoch)
            if (outcome.compacted) {
                compactions++
                epoch = outcome.epochNumber
            }
        }
        assertTrue(compactions in 1..2, "Expected 1..2 compactions for 49x8k under 240k default, got $compactions")
        assertTrue(ArcadeCodeOptimizerAgent.EpochHistoryCompactor.totalHistoryChars(history) <= policy.maxHistoryChars)
    }

    private fun initTempGitRepo(dir: Path) {
        git(dir, "init")
        git(dir, "config", "user.email", "test@example.com")
        git(dir, "config", "user.name", "Test")
    }

    private fun git(dir: Path, vararg args: String) {
        val p = ProcessBuilder(listOf("git") + args)
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(0, p.waitFor(), "git ${args.joinToString(" ")} failed:\n$out")
    }
}
