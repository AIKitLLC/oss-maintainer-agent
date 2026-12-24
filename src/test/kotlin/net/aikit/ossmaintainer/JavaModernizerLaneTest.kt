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

import net.aikit.ossmaintainer.harness.ArcadeCodeOptimizerAgent
import net.aikit.ossmaintainer.harness.ArcadeModuleMetrics
import net.aikit.ossmaintainer.harness.ArcadeRepoSnapshot
import net.aikit.ossmaintainer.harness.ArcadeTaskDiscovery
import net.aikit.ossmaintainer.harness.HarnessRunMetric
import net.aikit.ossmaintainer.harness.InstructionRegistry
import net.aikit.ossmaintainer.harness.JavaModernSignalEntry
import net.aikit.ossmaintainer.harness.JavaModernSignalSummary
import net.aikit.ossmaintainer.harness.OptimizerCliOptions
import net.aikit.ossmaintainer.harness.OptimizerGoal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

class JavaModernizerLaneTest {
    private val mapper: JsonMapper = JsonMapper.builder().build()

    @Test
    fun `OptimizerCliOptions parses java-modern goal aliases and env and auto-resolves v1 instructions`() {
        val cli = OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo", "--goal=java-modern")) { null }
        assertEquals(OptimizerGoal.JAVA_MODERNIZE, cli.goal)
        assertEquals(Path.of("instructions/java-modernizer/v1.md"), cli.instructionsPath)

        for (alias in listOf("java-modernize", "java", "modern-java", "java-latest")) {
            val envOpts = OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo")) { k ->
                if (k == "OSM_OPTIMIZE_GOAL") alias else null
            }
            assertEquals(OptimizerGoal.JAVA_MODERNIZE, envOpts.goal, "Expected alias '$alias' to parse")
            assertEquals(Path.of("instructions/java-modernizer/v1.md"), envOpts.instructionsPath)
        }
    }

    @Test
    fun `java-modernizer v1 instructions have 1-to-1 tool and argument-key parity with ArcadeCodeOptimizerAgent`() {
        val instr = Files.readString(Path.of("instructions/java-modernizer/v1.md"))
        assertTrue(instr.contains("v1.1-java-27-modern-kotlin-batched"))
        assertTrue(instr.contains("JDK 27"))
        assertTrue(instr.contains("jep500_set_accessible"))
        val agentText = Files.readString(
            Path.of("src/main/kotlin/net/aikit/ossmaintainer/harness/ArcadeCodeOptimizerAgent.kt"),
        )

        val schemaSection = instr.substringAfter("### Tool Argument Schemas").substringBefore("\n## ")
        val schemaLineRegex = Regex("""(?m)^-\s+`([a-z_]+)`:\s+`(\{.*?\})`""")
        val promptSchemas = linkedMapOf<String, Set<String>>()
        for (match in schemaLineRegex.findAll(schemaSection)) {
            val toolName = match.groupValues[1]
            val json = mapper.readTree(match.groupValues[2])
            promptSchemas[toolName] = buildSet {
                for (name in json.propertyNames()) add(name)
            }
        }
        assertTrue(promptSchemas.size >= 17, "Expected >=17 tools in java-modernizer/v1.md, found ${promptSchemas.size}")

        val executeBody = agentText.substringAfter("private fun executeTool(").substringBefore("private data class HardGateOutcome")
        val dispatcherTools = Regex("""(?m)^\s+"([a-z_]+)"\s*->""")
            .findAll(executeBody)
            .map { it.groupValues[1] }
            .toMutableSet()
        dispatcherTools += "finish"

        assertEquals(dispatcherTools, promptSchemas.keys)

        for ((toolName, expectedKeys) in promptSchemas) {
            if (expectedKeys.isEmpty()) continue
            val handlerSource = if (toolName == "finish") {
                agentText.substringAfter("""if (toolName == "finish")""").substringBefore("val toolOutcome = executeTool(")
            } else {
                executeBody.substringAfter("\"$toolName\" ->").substringBefore("\n        \"")
            }
            for (key in expectedKeys) {
                assertTrue(
                    handlerSource.contains("""args.path("$key")"""),
                    "Tool '$toolName' declares argument '$key' in java-modernizer/v1.md, but handler does not read args.path(\"$key\")",
                )
            }
        }
    }

    @Test
    fun `scanner prioritizes infra, virtual threads, and Jackson 3 while ignoring Jackson annotations and modern code`(
        @TempDir tmp: Path,
    ) {
        val poolDir = tmp.resolve("mod-pool/src/main/kotlin/com/example/pool")
        Files.createDirectories(poolDir)
        Files.writeString(
            poolDir.resolve("PoolConfig.kt"),
            """
            package com.example.pool
            import java.util.concurrent.Executors
            class PoolConfig {
                fun exec() = Executors.newFixedThreadPool(4)
            }
            """.trimIndent(),
        )

        val jacksonDir = tmp.resolve("mod-json/src/main/kotlin/com/example/json")
        Files.createDirectories(jacksonDir)
        Files.writeString(
            jacksonDir.resolve("Codec.kt"),
            """
            package com.example.json
            import com.fasterxml.jackson.annotation.JsonProperty
            import com.fasterxml.jackson.databind.ObjectMapper
            data class Codec(@JsonProperty("x") val x: String)
            """.trimIndent(),
        )

        val noiseDir = tmp.resolve("mod-noise/src/main/java/com/example/noise")
        Files.createDirectories(noiseDir)
        Files.writeString(
            noiseDir.resolve("Tiny.java"),
            """
            package com.example.noise;
            import java.util.List;
            import java.util.stream.Collectors;
            class Tiny {
                List<String> f(List<String> xs) { return xs.stream().collect(Collectors.toList()); }
            }
            """.trimIndent(),
        )

        val cleanDir = tmp.resolve("mod-clean/src/main/java/com/example/clean")
        Files.createDirectories(cleanDir)
        Files.writeString(
            cleanDir.resolve("Modern.java"),
            """
            package com.example.clean;
            import com.fasterxml.jackson.annotation.JsonIgnore;
            import tools.jackson.databind.json.JsonMapper;
            import java.net.http.HttpClient;
            import java.util.List;
            import java.util.concurrent.Executors;
            class Modern {
                @JsonIgnore String ignored;
                Object exec() { return Executors.newVirtualThreadPerTaskExecutor(); }
                Object mapper() { return JsonMapper.builder().build(); }
                Object http() { return HttpClient.newHttpClient(); }
                List<String> list() { return List.of("a"); }
            }
            """.trimIndent(),
        )

        assertEquals(0, ArcadeTaskDiscovery.scanModuleJavaModernizationSignals(tmp, "mod-clean").totalCount)
        val jsonSummary = ArcadeTaskDiscovery.scanModuleJavaModernizationSignals(tmp, "mod-json")
        assertEquals(mapOf("legacy_jackson_v2" to 1), jsonSummary.countsByCategory)

        val lockOnlyDir = tmp.resolve("mod-locks/src/main/java/com/example/locks")
        Files.createDirectories(lockOnlyDir)
        Files.writeString(
            lockOnlyDir.resolve("LockOnly.java"),
            """
            package com.example.locks;
            class LockOnly {
                private final Object m = new Object();
                void a() { synchronized (m) {} }
                void b() { synchronized (m) {} }
                void c() { synchronized (m) {} }
            }
            """.trimIndent(),
        )

        val snap = ArcadeRepoSnapshot(
            specErrors = 0,
            specWarnings = 0,
            unmappedEntities = 0,
            modules = listOf(
                ArcadeModuleMetrics("mod-noise", 10, emptyList()),
                ArcadeModuleMetrics("mod-locks", 10, emptyList()),
                ArcadeModuleMetrics("mod-json", 10, emptyList()),
                ArcadeModuleMetrics("mod-pool", 10, emptyList()),
            ),
        )
        val tasks = ArcadeTaskDiscovery.discoverJavaModernizationTasks(tmp, snap)
        // Single collect_to_list (w=3 < MIN_JAVA_MODERN_ROI_SCORE=5) is filtered out;
        // infra/concurrency/JSON packages (blocking_executor_pool w=15, legacy_jackson_v2 w=12)
        // outrank pure synchronized/VT-pinning packages even with higher raw sum (3*8=24).
        assertEquals(listOf("java-mod-pool-pool", "java-mod-json-json", "java-mod-locks-locks"), tasks.map { it.taskId })
        assertTrue(tasks.first().branchName.startsWith("auto/java-mod-pool-"))
        assertEquals("java_modern", tasks.first().taskType)
        assertTrue(tasks.first().description.contains("roi=15"))

        // Cross-lane lock / cooldown excludes task
        assertEquals(
            listOf("java-mod-json-json", "java-mod-locks-locks"),
            ArcadeTaskDiscovery.discoverJavaModernizationTasks(
                repoDir = tmp,
                snapshot = snap,
                openBranches = setOf(tasks.first().branchName),
            ).map { it.taskId },
        )
    }

    @Test
    fun `detectRepoJavaBaseline reads pom java version and workflow java versions`(@TempDir tmp: Path) {
        Files.writeString(tmp.resolve("pom.xml"), "<project><properties><java.version>21</java.version></properties></project>")
        val wfDir = tmp.resolve(".github/workflows")
        Files.createDirectories(wfDir)
        Files.writeString(wfDir.resolve("ci.yml"), "java-version: '21'\njava-version: \"25\"\n")
        val baseline = ArcadeTaskDiscovery.detectRepoJavaBaseline(tmp)
        assertEquals(21, baseline.pomJavaVersion)
        assertEquals(listOf(21, 25), baseline.ciJavaVersions)
        assertEquals(27, baseline.targetLatest)
        assertTrue(baseline.upgradeReady)
        assertTrue(baseline.formatSummary().contains("JDK 21 -> JDK 27 latest GA; LTS=25"))

        // Even JDK 25 LTS is still upgrade-ready relative to latest GA JDK 27.
        val lts25 = net.aikit.ossmaintainer.harness.JavaInfraBaseline(pomJavaVersion = 25, ciJavaVersions = listOf(25))
        assertTrue(lts25.upgradeReady)
        assertTrue(lts25.formatSummary().contains("JDK 25 -> JDK 27 latest GA; LTS=25"))

        val jdk27 = net.aikit.ossmaintainer.harness.JavaInfraBaseline(pomJavaVersion = 27, ciJavaVersions = listOf(27))
        assertFalse(jdk27.upgradeReady)
        assertTrue(jdk27.formatSummary().contains("on JDK 27 (latest GA=27)"))
    }

    @Test
    fun `scanner flags JEP 500 setAccessible reflection calls as high-priority infra`(@TempDir tmp: Path) {
        val refDir = tmp.resolve("mod-ref/src/main/kotlin/com/example/ref")
        Files.createDirectories(refDir)
        Files.writeString(
            refDir.resolve("Reflector.kt"),
            """
            package com.example.ref
            import java.lang.reflect.Field
            fun expose(f: Field) { f.setAccessible(true) }
            """.trimIndent(),
        )
        val summary = ArcadeTaskDiscovery.scanModuleJavaModernizationSignals(tmp, "mod-ref")
        assertEquals(mapOf("jep500_set_accessible" to 1), summary.countsByCategory)
        assertEquals(11, summary.roiScore)
    }

    @Test
    fun `evaluateJavaModernProofGate rejects zero reduction, relocated signals, and missing tests`() {
        val hPool = JavaModernSignalEntry("blocking_executor_pool", "a/Pool.kt", "com.ex.target", 10, "Executors.newFixedThreadPool(4)")
        val hList = JavaModernSignalEntry("collect_to_list", "a/Util.java", "com.ex.target", 20, ".collect(Collectors.toList())")
        val hOther = JavaModernSignalEntry("blocking_executor_pool", "b/Other.kt", "com.ex.other", 30, "Executors.newCachedThreadPool()")

        val before = JavaModernSignalSummary("mod-a", listOf(hPool, hList))
        val target = setOf("com.ex.target")

        val (_, zeroErr) = ArcadeCodeOptimizerAgent.evaluateJavaModernProofGate(before, before, target, touchedTests = true)
        assertEquals("java_modern_no_signal_reduction", zeroErr?.first)

        val relocated = JavaModernSignalSummary("mod-a", listOf(hList, hOther))
        val (_, moveErr) = ArcadeCodeOptimizerAgent.evaluateJavaModernProofGate(before, relocated, target, touchedTests = true)
        assertEquals("java_modern_no_signal_reduction", moveErr?.first)

        val after = JavaModernSignalSummary("mod-a", listOf(hList))
        val (_, noTestErr) = ArcadeCodeOptimizerAgent.evaluateJavaModernProofGate(before, after, target, touchedTests = false)
        assertEquals("java_modern_missing_verification_test", noTestErr?.first)

        val (proof, passErr) = ArcadeCodeOptimizerAgent.evaluateJavaModernProofGate(
            before,
            after,
            target,
            touchedTests = true,
            repoJavaBaseline = "pom=21, ci=[21]",
            benchLines = listOf("[JAVA_BENCH] vt_pool: tasks=1000 elapsed_ms=12"),
        )
        assertEquals(null, passErr)
        assertEquals(18, proof.targetRoiBefore)
        assertEquals(3, proof.targetRoiAfter)
        assertEquals(1, proof.benchLines.size)
        assertEquals("pom=21, ci=[21]", proof.repoJavaBaseline)
    }

    @Test
    fun `recentlySucceededTaskIds cools down java_modern separately from performance`() {
        val now = Instant.parse("2026-12-24T13:00:00Z")
        val rows = listOf(
            HarnessRunMetric("1", "2026-12-24T12:00:00Z", "v1.0-java-modern-kotlin-batched", "deepseek/deepseek-flash", "AIKitLLC/embabel-agent", "m", "java-m-pool", "java_modern", "abc", 10, 10, 0, 0, 0, 0, 0, 0, 0, 0, HarnessRunMetric.OUTCOME_PR_OPENED),
            HarnessRunMetric("2", "2026-12-24T12:00:00Z", "v1.0-performance-kotlin-batched", "deepseek/deepseek-flash", "AIKitLLC/embabel-agent", "m", "perf-m-pool", "performance", "abc", 10, 10, 0, 0, 0, 0, 0, 0, 0, 0, HarnessRunMetric.OUTCOME_PR_OPENED),
        )
        val cooled = InstructionRegistry.recentlySucceededTaskIds(rows, taskType = "java_modern", cooldownWindow = Duration.ofHours(24), now = now)
        assertEquals(setOf("java-m-pool"), cooled)
    }

    @Test
    fun `java-modernizer workflow is SHA-pinned, secret-safe, staggered, and wired into arcade-speed-loop`() {
        val wf = Files.readString(Path.of(".github/workflows/java-modernizer.yml"))
        assertTrue(wf.contains("""cron: "52 * * * *""""))
        assertTrue(wf.contains("--goal=java-modern"))
        assertTrue(wf.contains("instructions/java-modernizer/v1.md"))
        assertTrue(wf.contains("group: java-modernizer-"))
        assertTrue(wf.contains("aether.transport.http.retryHandler.count=6"))

        val usesRegex = Regex("""(?m)^\s*-?\s*uses:\s*([^\s#]+)""")
        val unpinned = usesRegex.findAll(wf)
            .map { it.groupValues[1] }
            .filter { !it.startsWith("./") && !Regex("""@[0-9a-f]{40}$""").containsMatchIn(it) }
            .toList()
        assertTrue(unpinned.isEmpty(), "Unpinned actions in java-modernizer.yml: $unpinned")

        val badSecretIf = Regex("""(?m)^\s*if:.*\bsecrets\.""").findAll(wf).toList()
        assertTrue(badSecretIf.isEmpty(), "Found forbidden secrets.* inside if: in java-modernizer.yml")

        val speedLoopWf = Files.readString(Path.of(".github/workflows/arcade-speed-loop.yml"))
        assertTrue(speedLoopWf.contains("""startswith("auto/java-")"""))
        assertTrue(speedLoopWf.contains("--auto-merge-branch-prefixes=auto/arcade-,auto/fix-,auto/perf-,auto/java-"))
        assertTrue(speedLoopWf.contains("--dispatch-java-modernizer"))
        assertFalse(wf.contains("actions/cache@0057852bfaa89a56745cba8c7296529d2fc39830"))

        val ciWf = Files.readString(Path.of(".github/workflows/ci.yml"))
        assertTrue(ciWf.contains("java-version: '27'"), "Expected CI JDK 27 latest GA verification job")
    }
}
