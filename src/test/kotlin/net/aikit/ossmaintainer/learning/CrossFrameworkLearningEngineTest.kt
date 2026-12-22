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
package net.aikit.ossmaintainer.learning

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class CrossFrameworkLearningEngineTest {

    @Test
    fun `shuffled inputs produce byte for byte identical json and markdown reports`() {
        val crossLesson = LessonEntry(
            lessonId = "LESSON-ALL-CONTEXT-DROP",
            problemId = "PROB-ALL-CONTEXT-DROP",
            gateIds = listOf(LearningConstants.GATE_DEFECT_PERSISTENCE_SYMMETRY, LearningConstants.GATE_BUILD_TEST),
            scope = "cross-framework",
            title = "Context preservation",
            invariant = "Keep all system context blocks",
            detectionSignal = "Single block forwarded",
            fixPattern = "Forward full list",
            applicableProjects = listOf("wayflow", "embabel-agent", "spring-ai", "cloudflare-agents"),
            evidence = LessonEvidence(upstreamIssues = listOf("spring-projects/spring-ai#7661")),
        )
        val jvmLesson = LessonEntry(
            lessonId = "LESSON-JVM-EXCEPTION",
            problemId = "PROB-JVM-EXCEPTION-DRIFT",
            gateIds = listOf(LearningConstants.GATE_DEFECT_EXCEPTION_CONTRACT),
            scope = "lang",
            title = "Typed JVM persistence exceptions",
            invariant = "Throw domain persistence exception",
            detectionSignal = "Raw IllegalArgumentException",
            fixPattern = "Wrap in domain exception",
            applicableProjects = listOf("adk-java", "embabel-agent"),
        )
        val tsLesson = LessonEntry(
            lessonId = "LESSON-TS-HIBERNATION",
            problemId = "PROB-TS-STATE-REHYDRATE",
            gateIds = listOf(LearningConstants.GATE_DEFECT_PERSISTENCE_SYMMETRY),
            scope = "lang",
            title = "Durable Object rehydration guard",
            invariant = "Rehydrate state before turn",
            detectionSignal = "Empty message buffer on wake",
            fixPattern = "Load from durable storage",
            applicableProjects = listOf("cloudflare-agents", "openbot"),
        )

        val lessonsA = linkedMapOf(
            "embabel-agent" to LessonsFile("1.0", "embabel-agent", "JVM", listOf(LearningConstants.GUILD_JVM_CROSS), listOf(crossLesson, jvmLesson)),
            "cloudflare-agents" to LessonsFile("1.0", "cloudflare-agents", "TS", listOf(LearningConstants.GUILD_TS_PY_CROSS), listOf(tsLesson)),
        )
        val lessonsB = linkedMapOf(
            "cloudflare-agents" to LessonsFile(
                "1.0",
                "cloudflare-agents",
                "TS",
                listOf(LearningConstants.GUILD_TS_PY_CROSS),
                listOf(tsLesson.copy(applicableProjects = tsLesson.applicableProjects.reversed())),
            ),
            "embabel-agent" to LessonsFile(
                "1.0",
                "embabel-agent",
                "JVM",
                listOf(LearningConstants.GUILD_JVM_CROSS),
                listOf(
                    jvmLesson.copy(applicableProjects = jvmLesson.applicableProjects.reversed()),
                    crossLesson.copy(
                        gateIds = crossLesson.gateIds.reversed(),
                        applicableProjects = crossLesson.applicableProjects.reversed(),
                    ),
                ),
            ),
        )

        val xrefEntry = XrefEntry(
            xrefId = "XREF-SPRING-7661",
            upstreamIssue = "spring-projects/spring-ai#7661",
            issueState = "open",
            problemIds = listOf("PROB-ALL-CONTEXT-DROP"),
            gateIds = listOf(LearningConstants.GATE_BUILD_TEST, LearningConstants.GATE_DEFECT_PERSISTENCE_SYMMETRY),
            lessonIds = listOf("LESSON-ALL-CONTEXT-DROP"),
            status = "tracked",
        )
        val xrefA = linkedMapOf(
            "spring-ai" to XrefIndexFile("1.0", "spring-ai", "spring-projects/spring-ai", "AIKitLLC/spring-ai", listOf(xrefEntry)),
        )
        val xrefB = linkedMapOf(
            "spring-ai" to XrefIndexFile(
                "1.0",
                "spring-ai",
                "spring-projects/spring-ai",
                "AIKitLLC/spring-ai",
                listOf(xrefEntry.copy(gateIds = xrefEntry.gateIds.reversed())),
            ),
        )

        val reportA = CrossFrameworkLearningEngine.buildReport("all", lessonsA, xrefA, emptyMap())
        val reportB = CrossFrameworkLearningEngine.buildReport("all", lessonsB, xrefB, emptyMap())

        assertEquals(
            CrossFrameworkLearningEngine.renderJson(reportA),
            CrossFrameworkLearningEngine.renderJson(reportB),
        )
        assertEquals(
            CrossFrameworkLearningEngine.renderMarkdown(reportA),
            CrossFrameworkLearningEngine.renderMarkdown(reportB),
        )
        assertTrue(reportA.validation.isValid, "Unexpected errors: ${reportA.validation.errors}")
        assertEquals(7, reportA.problemCoverageMatrix.getValue("PROB-ALL-CONTEXT-DROP").size)
        assertEquals("xref", reportA.problemCoverageMatrix.getValue("PROB-ALL-CONTEXT-DROP").getValue("spring-ai"))
        assertEquals("lesson", reportA.problemCoverageMatrix.getValue("PROB-ALL-CONTEXT-DROP").getValue("embabel-agent"))
        assertEquals("applicable", reportA.problemCoverageMatrix.getValue("PROB-ALL-CONTEXT-DROP").getValue("wayflow"))
        assertEquals("-", reportA.problemCoverageMatrix.getValue("PROB-ALL-CONTEXT-DROP").getValue("openbot"))
    }

    @Test
    fun `guild feeds overlap on cross framework lessons and isolate language specific lessons`() {
        val lessons = mapOf(
            "embabel-agent" to LessonsFile(
                "1.0",
                "embabel-agent",
                "JVM",
                listOf(LearningConstants.GUILD_JVM_CROSS),
                listOf(
                    LessonEntry(
                        lessonId = "LESSON-CROSS-EMPTY-STREAM",
                        problemId = "PROB-ALL-EMPTY-STREAM",
                        gateIds = listOf(LearningConstants.GATE_BUILD_TEST),
                        scope = "cross-framework",
                        title = "Empty stream",
                        invariant = "Keep session",
                        detectionSignal = "Null session",
                        fixPattern = "Bind before stream",
                        applicableProjects = LearningConstants.ALL_PROJECT_IDS,
                    ),
                    LessonEntry(
                        lessonId = "LESSON-JVM-ONLY",
                        problemId = "PROB-JVM-SPOTLESS",
                        gateIds = listOf(LearningConstants.GATE_LINT_FORMAT),
                        scope = "lang",
                        title = "JVM spotless",
                        invariant = "Formatted",
                        detectionSignal = "Spotless diff",
                        fixPattern = "spotless:apply",
                        applicableProjects = LearningConstants.JVM_PROJECTS.toList(),
                    ),
                ),
            ),
            "cloudflare-agents" to LessonsFile(
                "1.0",
                "cloudflare-agents",
                "TS",
                listOf(LearningConstants.GUILD_TS_PY_CROSS),
                listOf(
                    LessonEntry(
                        lessonId = "LESSON-TS-ONLY",
                        problemId = "PROB-TS-OXLINT",
                        gateIds = listOf(LearningConstants.GATE_LINT_FORMAT),
                        scope = "lang",
                        title = "TS oxlint",
                        invariant = "Lint clean",
                        detectionSignal = "oxlint error",
                        fixPattern = "Fix rule",
                        applicableProjects = listOf("cloudflare-agents"),
                    ),
                ),
            ),
            "wayflow" to LessonsFile(
                "1.0",
                "wayflow",
                "PY",
                listOf(LearningConstants.GUILD_TS_PY_CROSS),
                listOf(
                    LessonEntry(
                        lessonId = "LESSON-PY-ONLY",
                        problemId = "PROB-PY-RUFF",
                        gateIds = listOf(LearningConstants.GATE_LINT_FORMAT),
                        scope = "lang",
                        title = "PY ruff",
                        invariant = "Ruff clean",
                        detectionSignal = "ruff check fail",
                        fixPattern = "ruff check --fix",
                        applicableProjects = listOf("wayflow", "agent-spec"),
                    ),
                ),
            ),
        )

        val report = CrossFrameworkLearningEngine.buildReport("all", lessons, emptyMap(), emptyMap())
        val jvmFeed = report.guildFeeds.getValue(LearningConstants.GUILD_JVM_CROSS)
        val tsPyFeed = report.guildFeeds.getValue(LearningConstants.GUILD_TS_PY_CROSS)

        assertTrue("LESSON-CROSS-EMPTY-STREAM" in jvmFeed.lessonIds)
        assertTrue("LESSON-CROSS-EMPTY-STREAM" in tsPyFeed.lessonIds)
        assertTrue("LESSON-CROSS-EMPTY-STREAM" in jvmFeed.crossFrameworkLessonIds)
        assertTrue("LESSON-CROSS-EMPTY-STREAM" in tsPyFeed.crossFrameworkLessonIds)

        assertTrue("LESSON-JVM-ONLY" in jvmFeed.lessonIds)
        assertFalse("LESSON-JVM-ONLY" in tsPyFeed.lessonIds)

        assertTrue("LESSON-TS-ONLY" in tsPyFeed.lessonIds)
        assertTrue("LESSON-PY-ONLY" in tsPyFeed.lessonIds)
        assertFalse("LESSON-TS-ONLY" in jvmFeed.lessonIds)
        assertFalse("LESSON-PY-ONLY" in jvmFeed.lessonIds)
    }

    @Test
    fun `cli writes deterministic outputs and fails on invalid arguments`(@TempDir tempDir: Path) {
        val outJson = tempDir.resolve("out/report.json")
        val outMd = tempDir.resolve("out/report.md")

        val badExit = CrossLearningCli.run(arrayOf("--mode", "bogus"))
        assertEquals(2, badExit)

        val repoRoot = Path.of("").toAbsolutePath()
        if (Files.isDirectory(repoRoot.resolve("triage-state"))) {
            val exitCode = CrossLearningCli.run(
                arrayOf(
                    "--repo-root", repoRoot.toString(),
                    "--project", "all",
                    "--mode", "cross-compare",
                    "--output-json", outJson.toString(),
                    "--output-md", outMd.toString(),
                ),
            )
            val json1 = Files.readString(outJson, StandardCharsets.UTF_8)
            val md1 = Files.readString(outMd, StandardCharsets.UTF_8)
            assertEquals(0, exitCode, "Real triage-state validation failed:\n$md1")
            assertTrue(json1.contains("\"problem_coverage_matrix\""))
            assertTrue(json1.contains("\"dogfood_coverage_by_project\""))
            assertTrue(md1.contains("Dogfood Generation & `rul-codegraph` MCP Coverage"))
            assertTrue(md1.contains("OSS/Agent-Harness Guild (JVM+Cross)"))
            assertTrue(md1.contains("OSS/Agent-Harness Guild (TS+Py+Cross)"))

            val exitCode2 = CrossLearningCli.run(
                arrayOf(
                    "--repo-root", repoRoot.toString(),
                    "--project", "all",
                    "--mode", "validate-state",
                    "--output-json", outJson.toString(),
                    "--output-md", outMd.toString(),
                ),
            )
            assertEquals(0, exitCode2)
            assertEquals(json1, Files.readString(outJson, StandardCharsets.UTF_8))
            assertEquals(md1, Files.readString(outMd, StandardCharsets.UTF_8))
        }
    }

    @Test
    fun `includes runtime manifest generation and codegraph receipt in deterministic dogfood coverage`() {
        val manifest = RuntimeManifestSummary(
            schemaVersion = "1.0",
            project = "embabel-agent",
            runtimeName = "embabel-agent-api",
            generation = 2,
            installedForkSha = "abc1234",
            installedSourceHash = "sha256:deadbeef",
            upstreamHeadSha = "def5678",
            lastBuiltAt = "2026-12-20T14:30:00Z",
            status = "ready",
            lastKnownGoodSha = "abc1234",
            lastKnownGoodGeneration = 2,
        )
        val receipt = CodegraphReceiptSummary(
            schemaVersion = "1.0",
            project = "embabel-agent",
            language = "jvm-kotlin",
            mcpBinaryVersion = "0.2.0+335377d1",
            ingestedNodes = 120,
            ingestedEdges = 280,
            codegraphCalls = 4,
            blastRadiusCalls = 2,
            lookupCalls = 2,
            maxAffectedNodes = 9,
            hubFanoutDelta = -1,
            passed = true,
            timestamp = "2026-12-20T14:30:00Z",
            ingestMode = "jvm",
        )
        val report = CrossFrameworkLearningEngine.buildReport(
            selectedProject = "embabel-agent",
            lessonsByProject = emptyMap(),
            xrefByProject = emptyMap(),
            metricsByProject = emptyMap(),
            runtimeManifestsByProject = mapOf("embabel-agent" to manifest),
            codegraphReceiptsByProject = mapOf("embabel-agent" to receipt),
        )
        val cov = report.dogfoodCoverageByProject.getValue("embabel-agent")
        assertEquals(2, cov.generation)
        assertEquals("ready", cov.runtimeStatus)
        assertTrue(cov.codegraphReceiptPresent)
        assertEquals(true, cov.codegraphPassed)
        assertEquals(4, cov.codegraphCalls)
        assertEquals(120, cov.ingestedNodes)
        assertEquals(280, cov.ingestedEdges)
        assertEquals(-1, cov.hubFanoutDelta)

        val md = CrossFrameworkLearningEngine.renderMarkdown(report)
        assertTrue(md.contains("`embabel-agent` | `embabel-agent-api` | `2` | `ready` | `true` | `true` | `4` | `120/280` | `9` | `-1`"))
    }

    @Test
    fun `parses Wave 2 metrics jsonl line with 12 vital gates extended gates and custom gates`() {
        val line = """
            {
              "schema_version": "1.0",
              "run_id": "run-w2-001",
              "timestamp": "2026-12-20T14:35:00Z",
              "project": "cloudflare-agents",
              "language": "typescript",
              "mode": "self-rebuild-rerun",
              "branch": "auto/arcade-cf-agents-w2",
              "upstream_repo": "cloudflare/agents",
              "fork_repo": "AIKitLLC/agents",
              "codegraph_calls": 5,
              "sync_lag": {
                "m_sync_lag_commits": 1,
                "m_sync_lag_hours": 1.5,
                "upstream_head_sha": "1111111",
                "fork_head_sha": "2222222"
              },
              "vital_gates": {
                "build_test": {"gate_id":"GATE-BUILD-TEST","before":true,"after":true,"delta":"0","passed":true},
                "lint_format": {"gate_id":"GATE-LINT-FORMAT","before":true,"after":true,"delta":"0","passed":true},
                "arcade_l1_l2": {"gate_id":"GATE-ARCADE-L1-L2","before":null,"after":{"l1_spec_violations":0,"l2_cycles":0,"high_smells":0,"balanced_architecture_score":0.8},"delta":null,"passed":true},
                "arcade_attest": {"gate_id":"GATE-ARCADE-ATTEST","before":null,"after":{"verdict":"pass","score":95,"decision_record_path":"decision-record.json"},"delta":null,"passed":true},
                "redteam_doctrine": {"gate_id":"GATE-REDTEAM-DOCTRINE","before":null,"after":{"unresolvedSymbols":0,"secretsFound":0,"unmappedClaims":0,"newSmells":0},"delta":null,"passed":true},
                "defect_invariants": {
                  "before": 4, "after": 4, "delta": 0, "passed": true,
                  "persistence_restore_symmetry": {"gate_id":"GATE-DEFECT-PERSISTENCE-SYMMETRY","before":true,"after":true,"delta":"0","passed":true},
                  "multi_pass_n_plus_1_guard": {"gate_id":"GATE-DEFECT-MULTIPASS-GUARD","before":true,"after":true,"delta":"0","passed":true},
                  "exception_contract_consistency": {"gate_id":"GATE-DEFECT-EXCEPTION-CONTRACT","before":true,"after":true,"delta":"0","passed":true},
                  "observability_trajectory_capture": {"gate_id":"GATE-DEFECT-OBSERVABILITY-TRAJECTORY","before":true,"after":true,"delta":"0","passed":true}
                },
                "rul_codegraph": {"gate_id":"GATE-RUL-CODEGRAPH","before":true,"after":true,"delta":"calls=5","passed":true},
                "dogfood_selfhost": {"gate_id":"GATE-DOGFOOD-SELFHOST","before":true,"after":true,"delta":"ok","passed":true},
                "self_rebuild_rerun": {"gate_id":"GATE-SELF-REBUILD-RERUN","generation_before":1,"generation_after":2,"rebuilt":true,"rerun_passed":true,"passed":true}
              },
              "extended_gates": {
                "public_api_compat": {"gate_id":"GATE-PUBLIC-API-COMPAT","before":true,"after":true,"delta":"0","passed":true},
                "supplychain_hygiene": {"gate_id":"GATE-SUPPLYCHAIN-HYGIENE","before":true,"after":true,"delta":"0","passed":true}
              },
              "custom_gates": [
                {"id":"GATE-CUSTOM-CF-HIBERNATION-SYMMETRY","name":"Hibernation","blocking":true,"before":true,"after":true,"delta":"0","passed":true},
                {"id":"GATE-CUSTOM-CF-BARREL-CYCLE-ZERO","name":"Barrel cycles","blocking":true,"before":0,"after":0,"delta":0,"passed":true}
              ],
              "all_vital_gates_passed": true,
              "fork_auto_merge_eligible": true
            }
        """.trimIndent().replace("\n", " ")

        val issues = mutableListOf<ValidationIssue>()
        val records = CrossFrameworkLearningEngine.parseMetricsJsonl(line, "cloudflare-agents", issues)
        assertTrue(issues.isEmpty(), "Unexpected parse issues: $issues")
        assertEquals(1, records.size)
        val summary = VitalGateEvaluator.evaluateMetricsSeries("cloudflare-agents", records)
        assertEquals(12, summary.passedGateCount)
        assertEquals(12, summary.totalGateCount)
        assertEquals(9, summary.vitalGateCategoriesPassed)
        assertTrue(summary.allVitalGatesPassed)
        assertTrue(summary.blockingExtendedAndCustomPassed)
        assertEquals(2, summary.extendedGates.size)
        assertEquals(2, summary.customGates.size)
        assertTrue(summary.forkAutoMergeEligible)
        assertTrue(summary.policyDiscrepancies.isEmpty())
    }
}
