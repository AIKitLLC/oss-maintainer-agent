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

/**
 * Validates taxonomy IDs (`PROB-*`, `GATE-*`, `LESSON-*`), scope/channel rules,
 * closed-issue guards, and bidirectional integrity between `lessons.json` and `xref-index.json`.
 */
object XrefTaxonomyValidator {
    fun validate(
        lessonsByProject: Map<String, LessonsFile>,
        xrefByProject: Map<String, XrefIndexFile>,
        extraIssues: List<ValidationIssue> = emptyList(),
    ): ValidationReport {
        val issues = mutableListOf<ValidationIssue>()
        issues += extraIssues

        val localLessonsByProject = mutableMapOf<String, Map<String, LessonEntry>>()
        val sharedCrossFrameworkLessons = mutableMapOf<String, LessonEntry>()

        for ((projectKey, lessonsFile) in lessonsByProject.toSortedMap()) {
            validateLessonsFile(projectKey, lessonsFile, issues)
            val mapForProject = linkedMapOf<String, LessonEntry>()
            for (lesson in lessonsFile.lessons.sortedBy { it.lessonId }) {
                if (mapForProject.putIfAbsent(lesson.lessonId, lesson) != null) {
                    issues += error(
                        code = "DUPLICATE_LESSON_ID",
                        project = projectKey,
                        sourceId = lesson.lessonId,
                        message = "Duplicate lesson_id '${lesson.lessonId}' in $projectKey/lessons.json",
                    )
                }
                if (lesson.scope == "cross-framework" || lesson.problemId.startsWith("PROB-ALL-")) {
                    sharedCrossFrameworkLessons.putIfAbsent(lesson.lessonId, lesson)
                }
            }
            localLessonsByProject[projectKey] = mapForProject
        }

        for ((projectKey, xrefFile) in xrefByProject.toSortedMap()) {
            validateXrefFile(
                projectKey = projectKey,
                file = xrefFile,
                localLessons = localLessonsByProject[projectKey].orEmpty(),
                sharedLessons = sharedCrossFrameworkLessons,
                issues = issues,
            )
        }

        val sorted = issues.sortedWith(
            compareBy<ValidationIssue>(
                { it.severity },
                { it.code },
                { it.project },
                { it.sourceId },
                { it.message },
            ),
        )
        return ValidationReport(sorted)
    }

    private fun validateLessonsFile(
        projectKey: String,
        file: LessonsFile,
        issues: MutableList<ValidationIssue>,
    ) {
        if (file.schemaVersion != LearningConstants.SCHEMA_VERSION) {
            issues += error(
                code = "INVALID_SCHEMA_VERSION",
                project = projectKey,
                sourceId = "lessons.json",
                message = "Expected schema_version '${LearningConstants.SCHEMA_VERSION}', got '${file.schemaVersion}'",
            )
        }
        val expectedPair = LearningConstants.PAIRS_BY_ID[projectKey]
        if (expectedPair == null) {
            issues += error(
                code = "UNKNOWN_PROJECT",
                project = projectKey,
                sourceId = "lessons.json",
                message = "Unknown project '$projectKey'",
            )
        } else {
            if (file.project != projectKey) {
                issues += error(
                    code = "PROJECT_ID_MISMATCH",
                    project = projectKey,
                    sourceId = "lessons.json",
                    message = "lessons.json project '${file.project}' does not match directory '$projectKey'",
                )
            }
            if (file.languageFamily != expectedPair.languageFamily) {
                issues += error(
                    code = "LANGUAGE_FAMILY_MISMATCH",
                    project = projectKey,
                    sourceId = "lessons.json",
                    message = "Expected language_family '${expectedPair.languageFamily}', got '${file.languageFamily}'",
                )
            }
        }
        if (file.languageFamily !in LearningConstants.VALID_LANGUAGE_FAMILIES) {
            issues += error(
                code = "INVALID_LANGUAGE_FAMILY",
                project = projectKey,
                sourceId = "lessons.json",
                message = "Invalid language_family '${file.languageFamily}'",
            )
        }
        if (file.guildChannels.isEmpty()) {
            issues += error(
                code = "EMPTY_GUILD_CHANNELS",
                project = projectKey,
                sourceId = "lessons.json",
                message = "guild_channels must not be empty",
            )
        }
        for (channel in file.guildChannels) {
            if (channel !in LearningConstants.VALID_GUILD_CHANNELS) {
                issues += error(
                    code = "INVALID_GUILD_CHANNEL",
                    project = projectKey,
                    sourceId = "lessons.json",
                    message = "Invalid guild channel '$channel'",
                )
            }
        }

        for (lesson in file.lessons) {
            val id = lesson.lessonId.ifBlank { "<blank>" }
            if (!LearningConstants.LESSON_ID_REGEX.matches(lesson.lessonId)) {
                issues += error(
                    code = "INVALID_LESSON_ID",
                    project = projectKey,
                    sourceId = id,
                    message = "lesson_id '${lesson.lessonId}' does not match ${LearningConstants.LESSON_ID_REGEX.pattern}",
                )
            }
            if (!LearningConstants.PROBLEM_ID_REGEX.matches(lesson.problemId)) {
                issues += error(
                    code = "INVALID_PROBLEM_ID",
                    project = projectKey,
                    sourceId = id,
                    message = "problem_id '${lesson.problemId}' does not match ${LearningConstants.PROBLEM_ID_REGEX.pattern}",
                )
            }
            if (lesson.scope !in LearningConstants.VALID_SCOPES) {
                issues += error(
                    code = "INVALID_LESSON_SCOPE",
                    project = projectKey,
                    sourceId = id,
                    message = "scope '${lesson.scope}' must be one of ${LearningConstants.VALID_SCOPES}",
                )
            }
            if (lesson.gateIds.isEmpty()) {
                issues += error(
                    code = "EMPTY_GATE_IDS",
                    project = projectKey,
                    sourceId = id,
                    message = "Lesson '$id' must reference at least one gate_id",
                )
            }
            for (gateId in lesson.gateIds) {
                if (!LearningConstants.GATE_ID_REGEX.matches(gateId)) {
                    issues += error(
                        code = "INVALID_GATE_ID",
                        project = projectKey,
                        sourceId = id,
                        message = "gate_id '$gateId' does not match ${LearningConstants.GATE_ID_REGEX.pattern}",
                    )
                }
            }
            if (lesson.title.isBlank()) {
                issues += error("BLANK_LESSON_FIELD", projectKey, id, "Lesson title must not be blank")
            }
            if (lesson.invariant.isBlank()) {
                issues += error("BLANK_LESSON_FIELD", projectKey, id, "Lesson invariant must not be blank")
            }
            if (lesson.detectionSignal.isBlank()) {
                issues += error("BLANK_LESSON_FIELD", projectKey, id, "Lesson detection_signal must not be blank")
            }
            if (lesson.fixPattern.isBlank()) {
                issues += error("BLANK_LESSON_FIELD", projectKey, id, "Lesson fix_pattern must not be blank")
            }
            if (lesson.applicableProjects.isEmpty()) {
                issues += error(
                    code = "EMPTY_APPLICABLE_PROJECTS",
                    project = projectKey,
                    sourceId = id,
                    message = "Lesson '$id' must list at least one applicable project",
                )
            }
            for (targetProject in lesson.applicableProjects) {
                if (targetProject !in LearningConstants.PAIRS_BY_ID) {
                    issues += error(
                        code = "UNKNOWN_APPLICABLE_PROJECT",
                        project = projectKey,
                        sourceId = id,
                        message = "Unknown applicable_project '$targetProject' in lesson '$id'",
                    )
                }
            }
            for (issueRef in lesson.evidence.upstreamIssues) {
                if (!LearningConstants.ISSUE_REF_REGEX.matches(issueRef)) {
                    issues += error(
                        code = "INVALID_ISSUE_REF",
                        project = projectKey,
                        sourceId = id,
                        message = "Invalid upstream issue reference '$issueRef' in lesson '$id'",
                    )
                }
            }

            if (lesson.scope == "cross-framework" && LearningConstants.PROBLEM_ID_REGEX.matches(lesson.problemId) &&
                !lesson.problemId.startsWith("PROB-ALL-")
            ) {
                issues += warning(
                    code = "SCOPE_PROBLEM_PREFIX_MISMATCH",
                    project = projectKey,
                    sourceId = id,
                    message = "Lesson '$id' has scope 'cross-framework' but problem_id '${lesson.problemId}' is not PROB-ALL-*",
                )
            }
            if (lesson.scope == "project" && lesson.problemId.startsWith("PROB-ALL-")) {
                issues += warning(
                    code = "SCOPE_PROBLEM_PREFIX_MISMATCH",
                    project = projectKey,
                    sourceId = id,
                    message = "Lesson '$id' uses PROB-ALL-* with scope 'project' (consider 'cross-framework')",
                )
            }
        }
    }

    private fun validateXrefFile(
        projectKey: String,
        file: XrefIndexFile,
        localLessons: Map<String, LessonEntry>,
        sharedLessons: Map<String, LessonEntry>,
        issues: MutableList<ValidationIssue>,
    ) {
        if (file.schemaVersion != LearningConstants.SCHEMA_VERSION) {
            issues += error(
                code = "INVALID_SCHEMA_VERSION",
                project = projectKey,
                sourceId = "xref-index.json",
                message = "Expected schema_version '${LearningConstants.SCHEMA_VERSION}', got '${file.schemaVersion}'",
            )
        }
        val expectedPair = LearningConstants.PAIRS_BY_ID[projectKey]
        if (expectedPair == null) {
            issues += error(
                code = "UNKNOWN_PROJECT",
                project = projectKey,
                sourceId = "xref-index.json",
                message = "Unknown project '$projectKey'",
            )
        } else {
            if (file.project != projectKey) {
                issues += error(
                    code = "PROJECT_ID_MISMATCH",
                    project = projectKey,
                    sourceId = "xref-index.json",
                    message = "xref-index.json project '${file.project}' does not match directory '$projectKey'",
                )
            }
            if (file.upstreamRepo != expectedPair.upstreamRepo) {
                issues += error(
                    code = "UPSTREAM_REPO_MISMATCH",
                    project = projectKey,
                    sourceId = "xref-index.json",
                    message = "Expected upstream_repo '${expectedPair.upstreamRepo}', got '${file.upstreamRepo}'",
                )
            }
            if (file.forkRepo != expectedPair.forkRepo) {
                issues += error(
                    code = "FORK_REPO_MISMATCH",
                    project = projectKey,
                    sourceId = "xref-index.json",
                    message = "Expected fork_repo '${expectedPair.forkRepo}', got '${file.forkRepo}'",
                )
            }
        }

        val seenIds = mutableSetOf<String>()
        for (entry in file.entries) {
            val id = entry.xrefId.ifBlank { "<blank>" }
            if (!LearningConstants.XREF_ID_REGEX.matches(entry.xrefId)) {
                issues += error(
                    code = "INVALID_XREF_ID",
                    project = projectKey,
                    sourceId = id,
                    message = "xref_id '${entry.xrefId}' does not match ${LearningConstants.XREF_ID_REGEX.pattern}",
                )
            } else if (!seenIds.add(entry.xrefId)) {
                issues += error("DUPLICATE_XREF_ID", projectKey, id, "Duplicate xref_id '${entry.xrefId}'")
            }

            if (entry.upstreamIssue != null && !LearningConstants.ISSUE_REF_REGEX.matches(entry.upstreamIssue)) {
                issues += error(
                    code = "INVALID_ISSUE_REF",
                    project = projectKey,
                    sourceId = id,
                    message = "Invalid upstream_issue '${entry.upstreamIssue}'",
                )
            }
            if (entry.issueState !in LearningConstants.VALID_ISSUE_STATES) {
                issues += error(
                    code = "INVALID_ISSUE_STATE",
                    project = projectKey,
                    sourceId = id,
                    message = "Invalid issue_state '${entry.issueState}'",
                )
            }
            if (entry.upstreamIssue == null && entry.issueState != "n/a") {
                issues += error(
                    code = "NULL_ISSUE_INVALID_STATE",
                    project = projectKey,
                    sourceId = id,
                    message = "Entry '$id' has null upstream_issue so issue_state must be 'n/a' (got '${entry.issueState}')",
                )
            }
            if (entry.status !in LearningConstants.VALID_XREF_STATUSES) {
                issues += error(
                    code = "INVALID_XREF_STATUS",
                    project = projectKey,
                    sourceId = id,
                    message = "Invalid status '${entry.status}'",
                )
            }

            // Closed-issue guard: closed issues (including known closed targets like spring-ai#7510)
            // must never be tracked as active open targets.
            val isKnownClosed = entry.upstreamIssue != null &&
                entry.upstreamIssue in LearningConstants.KNOWN_CLOSED_ISSUES
            if (isKnownClosed && entry.issueState == "open") {
                issues += error(
                    code = "CLOSED_ISSUE_MARKED_OPEN",
                    project = projectKey,
                    sourceId = id,
                    message = "Known closed issue '${entry.upstreamIssue}' cannot be marked issue_state='open'",
                )
            }
            if ((entry.issueState == "closed" || isKnownClosed) &&
                entry.status in LearningConstants.ACTIVE_OPEN_XREF_STATUSES
            ) {
                issues += error(
                    code = "CLOSED_ISSUE_ACTIVE_TARGET",
                    project = projectKey,
                    sourceId = id,
                    message = "Closed issue '${entry.upstreamIssue ?: id}' cannot have active open status '${entry.status}'",
                )
            }

            for (problemId in entry.problemIds) {
                if (!LearningConstants.PROBLEM_ID_REGEX.matches(problemId)) {
                    issues += error(
                        code = "INVALID_PROBLEM_ID",
                        project = projectKey,
                        sourceId = id,
                        message = "problem_id '$problemId' does not match ${LearningConstants.PROBLEM_ID_REGEX.pattern}",
                    )
                }
            }
            for (gateId in entry.gateIds) {
                if (!LearningConstants.GATE_ID_REGEX.matches(gateId)) {
                    issues += error(
                        code = "INVALID_GATE_ID",
                        project = projectKey,
                        sourceId = id,
                        message = "gate_id '$gateId' does not match ${LearningConstants.GATE_ID_REGEX.pattern}",
                    )
                }
            }

            val entryProblems = entry.problemIds.toSet()
            val entryGates = entry.gateIds.toSet()
            for (lessonId in entry.lessonIds) {
                if (!LearningConstants.LESSON_ID_REGEX.matches(lessonId)) {
                    issues += error(
                        code = "INVALID_LESSON_ID",
                        project = projectKey,
                        sourceId = id,
                        message = "lesson_id '$lessonId' does not match ${LearningConstants.LESSON_ID_REGEX.pattern}",
                    )
                    continue
                }
                val resolved = localLessons[lessonId] ?: sharedLessons[lessonId]
                if (resolved == null) {
                    issues += error(
                        code = "MISSING_LESSON_REF",
                        project = projectKey,
                        sourceId = id,
                        message = "xref entry '$id' references unknown lesson_id '$lessonId'",
                    )
                    continue
                }
                if (resolved.problemId !in entryProblems) {
                    issues += error(
                        code = "XREF_PROBLEM_MISMATCH",
                        project = projectKey,
                        sourceId = id,
                        message = "xref entry '$id' references lesson '$lessonId' (${resolved.problemId}) which is missing from entry.problem_ids",
                    )
                }
                val missingGates = resolved.gateIds.filterNot { it in entryGates }.sorted()
                if (missingGates.isNotEmpty()) {
                    issues += error(
                        code = "XREF_GATE_MISMATCH",
                        project = projectKey,
                        sourceId = id,
                        message = "xref entry '$id' references lesson '$lessonId' missing gate_ids: ${missingGates.joinToString(", ")}",
                    )
                }
            }
        }
    }

    private fun error(code: String, project: String, sourceId: String, message: String) =
        ValidationIssue(ValidationSeverity.ERROR, code, project, sourceId, message)

    private fun warning(code: String, project: String, sourceId: String, message: String) =
        ValidationIssue(ValidationSeverity.WARNING, code, project, sourceId, message)
}
