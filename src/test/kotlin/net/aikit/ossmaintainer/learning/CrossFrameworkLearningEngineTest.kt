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
}
