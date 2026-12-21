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
    private val gitignoreFile: Path = repoRoot.resolve(".gitignore")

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
        "dogfood-selfcheck",
        "self-rebuild-rerun",
        "register-studio-mcp",
        "fleet-status",
    )

    private val expectedGateProfiles = listOf(
        "standard",
        "strict",
        "all-custom",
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

    private val requiredGitignorePatterns = listOf(
        "out/",
        ".dogfood-venv/",
        "maintainers/*/target/",
        "maintainers/**/node_modules/",
        "maintainers/**/__pycache__/",
        "maintainers/**/.pytest_cache/",
        ".runtime-cache/",
    )

    @Test
    fun `multi-repo-maintainer workflow uses workflow_dispatch only with zero schedule or cron`() {
        assertTrue(Files.isRegularFile(multiRepoWorkflow), "Missing $multiRepoWorkflow")
        val content = Files.readString(multiRepoWorkflow)
        val lower = content.lowercase()

        assertTrue(content.contains("workflow_dispatch:"), "workflow_dispatch trigger must be declared")
        assertFalse(lower.contains("schedule"), "schedule must be completely absent from multi-repo-maintainer.yml")
        assertFalse(lower.contains("cron"), "cron must be completely absent from multi-repo-maintainer.yml")
    }

    @Test
    fun `multi-repo-maintainer workflow declares all 7 pair IDs, all 6 modes, Wave 2 inputs, and rulite-mcp`() {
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
        for (profile in expectedGateProfiles) {
            assertTrue(
                Regex("""(?m)^\s*-\s*${Regex.escape(profile)}\s*$""").containsMatchIn(content),
                "Expected gate_profile option '$profile' in multi-repo-maintainer.yml",
            )
        }

        assertTrue(content.contains("issue_number:"), "Missing issue_number input")
        assertTrue(content.contains("dry_run:"), "Missing dry_run input")
        assertTrue(content.contains("enable_fork_auto_merge:"), "Missing enable_fork_auto_merge input")
        assertTrue(content.contains("gate_profile:"), "Missing gate_profile input")
        assertTrue(content.contains("auto_rebuild_rerun:"), "Missing auto_rebuild_rerun input")
        assertTrue(content.contains("codegraph_max_blast_radius:"), "Missing codegraph_max_blast_radius input")
        assertTrue(content.contains("studio_org:"), "Missing studio_org input")
        assertTrue(content.contains("studio_project:"), "Missing studio_project input")
        assertTrue(content.contains("deepseek_models:"), "Missing deepseek_models input")
        assertTrue(content.contains("default: \"deepseek-flash\""), "deepseek_models must default to deepseek-flash")
        assertTrue(content.contains("DEEPSEEK_API_KEY: \${{ secrets.DEEPSEEK_API_KEY }}"), "Must pass DEEPSEEK_API_KEY secret via env:")
        assertTrue(content.contains("DEEPSEEK_MODEL: \"deepseek-flash\""), "Must pass DEEPSEEK_MODEL via env:")
        assertTrue(
            content.contains("OSM_DEEPSEEK_MODELS: \${{ inputs.deepseek_models || 'deepseek-flash' }}"),
            "Must pass OSM_DEEPSEEK_MODELS via env:",
        )
        assertTrue(
            content.contains("OSM_LLM_PROVIDERS: \"deepseek,openrouter,gemini\""),
            "Must set OSM_LLM_PROVIDERS with deepseek first",
        )

        // rulite-mcp cache and bootstrap wiring.
        assertTrue(content.contains("~/.local/bin/rulite-mcp"), "Workflow must cache ~/.local/bin/rulite-mcp")
        assertTrue(content.contains("scripts/build-rulite-mcp.sh"), "Workflow must invoke scripts/build-rulite-mcp.sh")

        // Safe least-privilege permissions: top-level contents: read, job-level write perms, issues read-only.
        val topLevelSection = content.substringBefore("\njobs:")
        assertTrue(
            Regex("""(?m)^permissions:\s*\n\s+contents:\s*read\s*$""").containsMatchIn(topLevelSection),
            "Top-level permissions must be least-privilege contents: read",
        )
        assertFalse(topLevelSection.contains("contents: write"), "Top-level permissions must not grant contents: write")
        assertTrue(content.contains("timeout-minutes: 30"), "Job must declare timeout-minutes: 30")
        assertTrue(content.contains("contents: write"), "Expected job-level contents: write permission")
        assertTrue(content.contains("pull-requests: write"), "Expected job-level pull-requests: write permission")
        assertTrue(content.contains("issues: read"), "Expected job-level issues: read permission")
        assertFalse(content.contains("issues: write"), "issues: write is forbidden in multi-repo-maintainer.yml")

        // Ensure inputs are never interpolated directly inside run: blocks (passed via env:).
        val lines = content.lines()
        val runIndices = lines.indices.filter { lines[it].trimStart().startsWith("run: |") }
        assertTrue(runIndices.isNotEmpty(), "Expected shell execution steps using run: |")
        for (runStart in runIndices) {
            val runIndent = lines[runStart].indexOf("run:")
            val runBlock = lines.drop(runStart + 1)
                .takeWhile { it.isBlank() || it.indexOfFirst { ch -> !ch.isWhitespace() } > runIndent }
                .joinToString("\n")
            assertFalse(
                runBlock.contains("\${{ inputs."),
                "Workflow inputs must be passed via env:, not interpolated inside run: blocks:\n$runBlock",
            )
        }
        assertTrue(
            content.contains("bash scripts/maintainer-pair-runner.sh"),
            "Workflow must invoke scripts/maintainer-pair-runner.sh",
        )
    }

    @Test
    fun `maintainer-pair-runner script is executable, dispatches polyglot dogfood runners, and enforces guards`() {
        assertTrue(Files.isRegularFile(runnerScript), "Missing $runnerScript")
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
        assertTrue(
            content.contains("net.aikit.ossmaintainer.dogfood.DogfoodMainKt"),
            "Runner script must invoke DogfoodMainKt",
        )
        assertTrue(content.contains("scripts/dogfood-jvm-runtime.sh"), "Missing JVM dogfood runner dispatch")
        assertTrue(content.contains("scripts/dogfood-ts-runtime.sh"), "Missing TS dogfood runner dispatch")
        assertTrue(content.contains("scripts/dogfood-py-runtime.sh"), "Missing Python dogfood runner dispatch")
        assertTrue(content.contains("scripts/register-studio-mcp.sh"), "Missing Studio MCP registrar dispatch")
        assertTrue(
            content.contains("schemas/studio-mcp-registration.json.schema.json"),
            "Runner script must validate schemas/studio-mcp-registration.json.schema.json",
        )
        assertTrue(content.contains("--gate-profile"), "Missing --gate-profile flag")
        assertTrue(content.contains("--auto-rebuild-rerun"), "Missing --auto-rebuild-rerun flag")
        assertTrue(content.contains("--codegraph-max-blast-radius"), "Missing --codegraph-max-blast-radius flag")
        assertTrue(content.contains("--studio-org"), "Missing --studio-org flag")
        assertTrue(content.contains("--studio-project"), "Missing --studio-project flag")
        assertTrue(content.contains("--deepseek-models"), "Missing --deepseek-models flag")
        assertTrue(content.contains("OSM_DEEPSEEK_MODELS"), "Missing OSM_DEEPSEEK_MODELS export")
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
    fun `runner script help succeeds, rejects bad gate profile, and refuses excluded closed spring-ai issue 7510`() {
        val helpProcess = ProcessBuilder("bash", runnerScript.toString(), "--help")
            .directory(repoRoot.toFile())
            .redirectErrorStream(true)
            .start()
        val helpOutput = helpProcess.inputStream.bufferedReader().readText()
        val helpExit = helpProcess.waitFor()
        assertEquals(0, helpExit, "Expected --help to exit 0, got output:\n$helpOutput")
        assertTrue(helpOutput.contains("cross-compare"), "Help output must document cross-compare mode")
        assertTrue(helpOutput.contains("dogfood-selfcheck"), "Help output must document dogfood-selfcheck mode")
        assertTrue(helpOutput.contains("self-rebuild-rerun"), "Help output must document self-rebuild-rerun mode")

        val badProfileProcess = ProcessBuilder(
            "bash",
            runnerScript.toString(),
            "--repo-root",
            repoRoot.toString(),
            "--gate-profile",
            "bogus-profile",
        )
            .directory(repoRoot.toFile())
            .redirectErrorStream(true)
            .start()
        val badProfileOutput = badProfileProcess.inputStream.bufferedReader().readText()
        val badProfileExit = badProfileProcess.waitFor()
        assertNotEquals(0, badProfileExit, "Invalid --gate-profile must fail:\n$badProfileOutput")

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
    fun `gitignore ignores Wave 2 dogfood and polyglot cache artifacts`() {
        assertTrue(Files.isRegularFile(gitignoreFile), "Missing .gitignore")
        val lines = Files.readAllLines(gitignoreFile).map { it.trim() }.toSet()
        for (pattern in requiredGitignorePatterns) {
            assertTrue(lines.contains(pattern), "Expected .gitignore to contain '$pattern'")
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

    @Test
    fun `fleet-health-report script is executable and produces deterministic offline-smoke scorecard for all 7 pairs`() {
        val fleetScript = repoRoot.resolve("scripts/fleet-health-report.sh")
        assertTrue(Files.isRegularFile(fleetScript), "Missing $fleetScript")
        assertTrue(Files.isExecutable(fleetScript), "scripts/fleet-health-report.sh must be executable (+x)")
        assertTrue(
            Files.readString(runnerScript).contains("scripts/fleet-health-report.sh"),
            "Runner script must dispatch scripts/fleet-health-report.sh",
        )

        val tempDir = Files.createTempDirectory("osm-fleet-test-")
        try {
            val json1 = tempDir.resolve("fleet-1.json")
            val md1 = tempDir.resolve("fleet-1.md")
            val json2 = tempDir.resolve("fleet-2.json")
            val md2 = tempDir.resolve("fleet-2.md")

            for ((j, m) in listOf(json1 to md1, json2 to md2)) {
                val proc = ProcessBuilder(
                    "bash",
                    fleetScript.toString(),
                    "--repo-root",
                    repoRoot.toString(),
                    "--project",
                    "all",
                    "--offline-smoke",
                    "--output-json",
                    j.toString(),
                    "--output-md",
                    m.toString(),
                )
                    .directory(repoRoot.toFile())
                    .redirectErrorStream(true)
                    .start()
                val out = proc.inputStream.bufferedReader().readText()
                val rc = proc.waitFor()
                assertEquals(0, rc, "fleet-health-report.sh --offline-smoke failed:\n$out")
            }

            val jText = Files.readString(json1)
            val mText = Files.readString(md1)
            assertEquals(jText, Files.readString(json2), "Fleet Scorecard JSON must be byte-for-byte deterministic")
            assertEquals(mText, Files.readString(md2), "Fleet Scorecard Markdown must be byte-for-byte deterministic")

            assertTrue(jText.contains("\"mode\": \"offline-smoke\""), "Expected offline-smoke mode")
            assertTrue(jText.contains("\"pair_count\": 7"), "Expected 7 pairs in Fleet Scorecard")
            assertTrue(jText.contains("\"ahead_by\""), "Expected ahead_by lag field")
            assertTrue(jText.contains("\"behind_by\""), "Expected behind_by lag field")

            val expectedMaintainerRepos = listOf(
                "AIKitLLC/oss-maintainer-agent",
                "AIKitLLC/spring-ai-maintainer-agent",
                "AIKitLLC/adk-java-maintainer-agent",
                "AIKitLLC/cloudflare-agents-maintainer",
                "AIKitLLC/wayflow-maintainer-agent",
                "AIKitLLC/agent-spec-maintainer",
                "AIKitLLC/openbot-maintainer",
            )
            for (repo in expectedMaintainerRepos) {
                assertTrue(jText.contains(repo), "Missing maintainer_repo '$repo' in Fleet JSON")
                assertTrue(mText.contains(repo), "Missing maintainer_repo '$repo' in Fleet Markdown")
            }
            for (pair in expectedProjects.filter { it != "all" }) {
                assertTrue(jText.contains("\"$pair\""), "Missing pair '$pair' in Fleet JSON")
                assertTrue(mText.contains("`$pair`"), "Missing pair '$pair' in Fleet Markdown")
            }
            for (wf in listOf("ci.yml", "arcade-agent-analysis.yml", "redteam-doctrine.yml", "maintainer-loop.yml")) {
                assertTrue(jText.contains("\"$wf\""), "Missing workflow '$wf' in Fleet JSON")
                assertTrue(mText.contains("`$wf`"), "Missing workflow '$wf' in Fleet Markdown")
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
