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

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class XrefTaxonomyValidatorTest {

    @Test
    fun `accepts valid cross framework lessons and bidirectional xrefs`() {
        val embabelLessons = LessonsFile(
            schemaVersion = "1.0",
            project = "embabel-agent",
            languageFamily = "JVM",
            guildChannels = listOf(LearningConstants.GUILD_JVM_CROSS),
            lessons = listOf(
                LessonEntry(
                    lessonId = "LESSON-CONTEXT-DROP",
                    problemId = "PROB-ALL-CONTEXT-DROP",
                    gateIds = listOf(LearningConstants.GATE_BUILD_TEST, LearningConstants.GATE_DEFECT_PERSISTENCE_SYMMETRY),
                    scope = "cross-framework",
                    title = "Preserve system context blocks across memory boundaries",
                    invariant = "All system context blocks survive stateless replay",
                    detectionSignal = "Only first SystemMessage forwarded when history is disabled",
                    fixPattern = "Forward full system message sequence in order",
                    applicableProjects = listOf("embabel-agent", "spring-ai", "cloudflare-agents"),
                    evidence = LessonEvidence(upstreamIssues = listOf("spring-projects/spring-ai#7661")),
                ),
            ),
        )
        val springLessons = LessonsFile(
            schemaVersion = "1.0",
            project = "spring-ai",
            languageFamily = "JVM",
            guildChannels = listOf(LearningConstants.GUILD_JVM_CROSS),
            lessons = listOf(
                LessonEntry(
                    lessonId = "LESSON-EMPTY-STREAM",
                    problemId = "PROB-ALL-EMPTY-STREAM",
                    gateIds = listOf(LearningConstants.GATE_BUILD_TEST),
                    scope = "cross-framework",
                    title = "Guard empty streaming completions",
                    invariant = "Session context is preserved on empty/aborted streams",
                    detectionSignal = "Missing session ID on streaming turn completion",
                    fixPattern = "Propagate session ID before emitting first token",
                    applicableProjects = listOf("spring-ai", "cloudflare-agents", "wayflow"),
                    evidence = LessonEvidence(upstreamIssues = listOf("spring-projects/spring-ai#7510")),
                ),
            ),
        )
        val springXref = XrefIndexFile(
            schemaVersion = "1.0",
            project = "spring-ai",
            upstreamRepo = "spring-projects/spring-ai",
            forkRepo = "AIKitLLC/spring-ai",
            entries = listOf(
                XrefEntry(
                    xrefId = "XREF-SPRING-AI-7661",
                    upstreamIssue = "spring-projects/spring-ai#7661",
                    issueState = "open",
                    problemIds = listOf("PROB-ALL-CONTEXT-DROP"),
                    gateIds = listOf(LearningConstants.GATE_BUILD_TEST, LearningConstants.GATE_DEFECT_PERSISTENCE_SYMMETRY),
                    lessonIds = listOf("LESSON-CONTEXT-DROP"),
                    status = "tracked",
                ),
                XrefEntry(
                    xrefId = "XREF-SPRING-AI-7510",
                    upstreamIssue = "spring-projects/spring-ai#7510",
                    issueState = "closed",
                    problemIds = listOf("PROB-ALL-EMPTY-STREAM"),
                    gateIds = listOf(LearningConstants.GATE_BUILD_TEST),
                    lessonIds = listOf("LESSON-EMPTY-STREAM"),
                    status = "historical",
                ),
            ),
        )

        val report = XrefTaxonomyValidator.validate(
            lessonsByProject = mapOf("embabel-agent" to embabelLessons, "spring-ai" to springLessons),
            xrefByProject = mapOf("spring-ai" to springXref),
        )
        assertTrue(report.isValid, "Expected valid report, got errors: ${report.errors}")
        assertTrue(report.errors.isEmpty())
    }

    @Test
    fun `rejects invalid taxonomy ids scope and xref id`() {
        val lessons = LessonsFile(
            schemaVersion = "1.0",
            project = "embabel-agent",
            languageFamily = "JVM",
            guildChannels = listOf(LearningConstants.GUILD_JVM_CROSS),
            lessons = listOf(
                LessonEntry(
                    lessonId = "lesson_bad",
                    problemId = "PROB-RUST-INVALID",
                    gateIds = listOf("GATE_BAD"),
                    scope = "global",
                    title = "Invalid",
                    invariant = "Inv",
                    detectionSignal = "Sig",
                    fixPattern = "Fix",
                    applicableProjects = listOf("nonexistent-repo"),
                    evidence = LessonEvidence(upstreamIssues = listOf("not-an-issue")),
                ),
            ),
        )
        val xref = XrefIndexFile(
            schemaVersion = "1.0",
            project = "embabel-agent",
            upstreamRepo = "embabel/embabel-agent",
            forkRepo = "AIKitLLC/embabel-agent",
            entries = listOf(
                XrefEntry(
                    xrefId = "bad_xref",
                    upstreamIssue = null,
                    issueState = "open",
                    problemIds = listOf("PROB-GO-BAD"),
                    gateIds = listOf("bad-gate"),
                    lessonIds = listOf("bad-lesson"),
                    status = "unknown-status",
                ),
            ),
        )
        val report = XrefTaxonomyValidator.validate(
            lessonsByProject = mapOf("embabel-agent" to lessons),
            xrefByProject = mapOf("embabel-agent" to xref),
        )
        assertFalse(report.isValid)
        val codes = report.errors.map { it.code }.toSet()
        assertTrue("INVALID_LESSON_ID" in codes)
        assertTrue("INVALID_PROBLEM_ID" in codes)
        assertTrue("INVALID_GATE_ID" in codes)
        assertTrue("INVALID_LESSON_SCOPE" in codes)
        assertTrue("UNKNOWN_APPLICABLE_PROJECT" in codes)
        assertTrue("INVALID_ISSUE_REF" in codes)
        assertTrue("INVALID_XREF_ID" in codes)
        assertTrue("NULL_ISSUE_INVALID_STATE" in codes)
        assertTrue("INVALID_XREF_STATUS" in codes)
    }

    @Test
    fun `rejects missing lesson ref problem mismatch gate mismatch and closed issue marked active`() {
        val lessons = LessonsFile(
            schemaVersion = "1.0",
            project = "spring-ai",
            languageFamily = "JVM",
            guildChannels = listOf(LearningConstants.GUILD_JVM_CROSS),
            lessons = listOf(
                LessonEntry(
                    lessonId = "LESSON-SPRING-CONTEXT",
                    problemId = "PROB-ALL-CONTEXT-DROP",
                    gateIds = listOf(LearningConstants.GATE_BUILD_TEST, LearningConstants.GATE_ARCADE_L1_L2),
                    scope = "cross-framework",
                    title = "Context drop",
                    invariant = "Preserve all system blocks",
                    detectionSignal = "Missing second block",
                    fixPattern = "Forward list",
                    applicableProjects = listOf("spring-ai"),
                ),
            ),
        )
        val xref = XrefIndexFile(
            schemaVersion = "1.0",
            project = "spring-ai",
            upstreamRepo = "spring-projects/spring-ai",
            forkRepo = "AIKitLLC/spring-ai",
            entries = listOf(
                XrefEntry(
                    xrefId = "XREF-CLOSED-7510",
                    upstreamIssue = "spring-projects/spring-ai#7510",
                    issueState = "open",
                    problemIds = listOf("PROB-ALL-EMPTY-STREAM"),
                    gateIds = listOf(LearningConstants.GATE_BUILD_TEST),
                    lessonIds = listOf("LESSON-SPRING-CONTEXT", "LESSON-DOES-NOT-EXIST"),
                    status = "tracked",
                ),
            ),
        )
        val report = XrefTaxonomyValidator.validate(
            lessonsByProject = mapOf("spring-ai" to lessons),
            xrefByProject = mapOf("spring-ai" to xref),
        )
        assertFalse(report.isValid)
        val codes = report.errors.map { it.code }.toSet()
        assertTrue("CLOSED_ISSUE_MARKED_OPEN" in codes)
        assertTrue("CLOSED_ISSUE_ACTIVE_TARGET" in codes)
        assertTrue("MISSING_LESSON_REF" in codes)
        assertTrue("XREF_PROBLEM_MISMATCH" in codes)
        assertTrue("XREF_GATE_MISMATCH" in codes)
    }
}
