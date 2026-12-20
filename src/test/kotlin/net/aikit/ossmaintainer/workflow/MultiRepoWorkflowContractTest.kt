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
package net.aikit.ossmaintainer.workflow

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class MultiRepoWorkflowContractTest {

    private val repoRoot: Path = Path.of(".").toAbsolutePath().normalize()
    private val workflowsDir: Path = repoRoot.resolve(".github/workflows")
    private val multiRepoWorkflow: Path = workflowsDir.resolve("multi-repo-maintainer.yml")
    private val runnerScript: Path = repoRoot.resolve("scripts/maintainer-pair-runner.sh")

    private val expectedProjects = listOf(
        "all",
        "embabel-agent",
        "spring-ai",
        "adk-java",
        "cloudflare-agents",
        "wayflow",
        "agent-spec",
        "openbot",
    )

    private val expectedModes = listOf(
        "sync-fork",
        "arcade-improve",
        "bug-fix-scaffold",
        "cross-compare",
    )

    private val existingEmbabelWorkflows = listOf(
        "ci.yml",
        "arcade-speed-loop.yml",
        "arcade-agent-analysis.yml",
        "arcade-optimizer.yml",
        "redteam-doctrine.yml",
        "osm-dryrun.yml",
        "visibility-dashboard.yml",
    )

    @Test
    fun `multi-repo-maintainer workflow uses workflow_dispatch only with zero schedule or cron`() {
        assertTrue(Files.isRegularFile(multiRepoWorkflow), "Missing ${multiRepoWorkflow}")
        val content = Files.readString(multiRepoWorkflow)
        val lower = content.lowercase()

        assertTrue(content.contains("workflow_dispatch:"), "workflow_dispatch trigger must be declared")
        assertFalse(lower.contains("schedule"), "schedule must be completely absent from multi-repo-maintainer.yml")
        assertFalse(lower.contains("cron"), "cron must be completely absent from multi-repo-maintainer.yml")
    }

    @Test
    fun `multi-repo-maintainer workflow declares all 7 pair IDs plus all, all 4 modes, and safe inputs`() {
        val content = Files.readString(multiRepoWorkflow)

        for (project in expectedProjects) {
            assertTrue(
                Regex("""(?m)^\s*-\s*${Regex.escape(project)}\s*$""").containsMatchIn(content),
                "Expected project option '$project' in multi-repo-maintainer.yml",
            )
        }
        for (mode in expectedModes) {
            assertTrue(
                Regex("""(?m)^\s*-\s*${Regex.escape(mode)}\s*$""").containsMatchIn(content),
                "Expected mode option '$mode' in multi-repo-maintainer.yml",
            )
        }

        assertTrue(content.contains("issue_number:"), "Missing issue_number input")
        assertTrue(content.contains("dry_run:"), "Missing dry_run input")
        assertTrue(content.contains("enable_fork_auto_merge:"), "Missing enable_fork_auto_merge input")

        // Safe least-privilege permissions: issues must stay read-only.
        assertTrue(content.contains("contents: write"), "Expected contents: write permission")
        assertTrue(content.contains("pull-requests: write"), "Expected pull-requests: write permission")
        assertTrue(content.contains("issues: read"), "Expected issues: read permission")
        assertFalse(content.contains("issues: write"), "issues: write is forbidden in multi-repo-maintainer.yml")

        // Ensure inputs are never interpolated directly inside run: blocks (passed via env:).
        val lines = content.lines()
        val runStart = lines.indexOfFirst { it.trimStart().startsWith("run: |") }
        assertTrue(runStart >= 0, "Expected shell execution step calling maintainer-pair-runner.sh")
        val runIndent = lines[runStart].indexOf("run:")
        val runBlock = lines.drop(runStart + 1)
            .takeWhile { it.isBlank() || it.indexOfFirst { ch -> !ch.isWhitespace() } > runIndent }
            .joinToString("\n")
        assertTrue(runBlock.isNotBlank(), "Expected non-empty run: | block")
        assertFalse(
            runBlock.contains("\${{ inputs."),
            "Workflow inputs must be passed via env:, not interpolated inside run: blocks",
        )
        assertTrue(
            content.contains("bash scripts/maintainer-pair-runner.sh"),
            "Workflow must invoke scripts/maintainer-pair-runner.sh",
        )
    }

    @Test
    fun `maintainer-pair-runner script is executable and enforces upstream write prohibition`() {
        assertTrue(Files.isRegularFile(runnerScript), "Missing ${runnerScript}")
        assertTrue(Files.isExecutable(runnerScript), "scripts/maintainer-pair-runner.sh must be executable (+x)")

        val content = Files.readString(runnerScript)
        assertTrue(content.contains("set -euo pipefail"), "Runner script must use strict bash mode")
        assertTrue(content.contains("assert_never_upstream_write"), "Missing assert_never_upstream_write guard")
        assertTrue(content.contains("assert_no_upstream_write_api"), "Missing assert_no_upstream_write_api guard")
        assertTrue(content.contains("assert_fork_auto_merge_allowed"), "Missing assert_fork_auto_merge_allowed guard")
        assertTrue(
            content.contains("net.aikit.ossmaintainer.learning.CrossLearningMainKt"),
            "Runner script must invoke CrossLearningMainKt",
        )
        assertTrue(content.contains("registry.yaml"), "Runner script must reference registry.yaml")
        assertTrue(content.contains("schemas/"), "Runner script must validate against schemas/")
        assertTrue(content.contains("triage-state/"), "Runner script must reference triage-state/")
        for (mode in expectedModes) {
            assertTrue(content.contains(mode), "Runner script must implement mode '$mode'")
        }
        assertFalse(
            content.contains("exec:java"),
            "pom.xml does not configure exec-maven-plugin; use java -cp with dependency:build-classpath",
        )
    }

    @Test
    fun `runner script help succeeds and refuses excluded closed spring-ai issue 7510`() {
        val helpProcess = ProcessBuilder("bash", runnerScript.toString(), "--help")
            .directory(repoRoot.toFile())
            .redirectErrorStream(true)
            .start()
        val helpOutput = helpProcess.inputStream.bufferedReader().readText()
        val helpExit = helpProcess.waitFor()
        assertEquals(0, helpExit, "Expected --help to exit 0, got output:\n$helpOutput")
        assertTrue(helpOutput.contains("cross-compare"), "Help output must document cross-compare mode")

        val tempOut = Files.createTempDirectory("osm-wf-test-")
        try {
            val closedIssueProcess = ProcessBuilder(
                "bash",
                runnerScript.toString(),
                "--repo-root",
                repoRoot.toString(),
                "--project",
                "spring-ai",
                "--mode",
                "bug-fix-scaffold",
                "--issue-number",
                "7510",
                "--dry-run=true",
                "--output-dir",
                tempOut.toString(),
            )
                .directory(repoRoot.toFile())
                .redirectErrorStream(true)
                .start()
            val closedOutput = closedIssueProcess.inputStream.bufferedReader().readText()
            val closedExit = closedIssueProcess.waitFor()
            assertNotEquals(0, closedExit, "Closed issue spring-ai#7510 must be refused:\n$closedOutput")
            assertTrue(
                closedOutput.contains("REFUSED") && closedOutput.contains("7510"),
                "Expected clear refusal message for closed issue #7510, got:\n$closedOutput",
            )
        } finally {
            tempOut.toFile().deleteRecursively()
        }
    }

    @Test
    fun `all existing embabel-agent workflows remain present and structurally valid`() {
        for (fileName in existingEmbabelWorkflows) {
            val path = workflowsDir.resolve(fileName)
            assertTrue(Files.isRegularFile(path), "Existing workflow $fileName must remain present")
            val content = Files.readString(path)
            assertTrue(content.isNotBlank(), "Existing workflow $fileName must not be empty")
            assertTrue(
                Regex("""(?m)^name:\s*\S+""").containsMatchIn(content),
                "Existing workflow $fileName must have a valid name: field",
            )
            assertTrue(
                Regex("""(?m)^on:""").containsMatchIn(content),
                "Existing workflow $fileName must have a valid on: trigger block",
            )
            assertTrue(
                Regex("""(?m)^jobs:""").containsMatchIn(content),
                "Existing workflow $fileName must have a valid jobs: block",
            )
        }
    }
}
