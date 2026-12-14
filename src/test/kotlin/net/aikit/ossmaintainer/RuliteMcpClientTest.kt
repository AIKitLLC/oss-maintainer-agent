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

import net.aikit.ossmaintainer.cli.CliOptions
import net.aikit.ossmaintainer.cli.TriageReportFormatter
import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.domain.RepoRef
import net.aikit.ossmaintainer.domain.RuliteSidecarTelemetry
import net.aikit.ossmaintainer.domain.RunTelemetry
import net.aikit.ossmaintainer.domain.TriageRanking
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.guard.KillSwitchEngaged
import net.aikit.ossmaintainer.harness.CodingWorkspaceTools
import net.aikit.ossmaintainer.harness.OptimizerCliOptions
import net.aikit.ossmaintainer.rulite.RuliteKnowledgeEngine
import net.aikit.ossmaintainer.rulite.RuliteMcpClient
import net.aikit.ossmaintainer.rulite.RuliteMcpException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration
import java.time.Instant

class RuliteMcpClientTest {

    @Test
    fun `scrubEnvironment removes credentials while preserving safe runtime env`() {
        val env = linkedMapOf(
            "PATH" to "/usr/bin:/usr/local/bin",
            "HOME" to "/tmp/home",
            "GITHUB_TOKEN" to "ghp_secret123",
            "GEMINI_API_KEY" to "AIzaSecretKey",
            "OSM_GITHUB_APP_PRIVATE_KEY" to "pem-secret",
            "AWS_SECRET_ACCESS_KEY" to "aws-secret",
            "CUSTOM_AUTH_HEADER" to "Bearer abc",
            "DB_PASSWORD" to "hunter2",
            "OSM_JDBC_URL" to "jdbc:postgresql://localhost/osm",
            "DATABASE_URL" to "postgres://user:pass@host/db",
            "SESSION_COOKIE" to "cookie-val",
        )
        RuliteMcpClient.scrubEnvironment(env)

        assertEquals(setOf("PATH", "HOME"), env.keys)
    }

    @Test
    fun `openIfAvailable falls back cleanly when disabled or missing binary`() {
        val killSwitch = KillSwitch(OssMaintainerSettings(dryRun = true))

        val (offEngine, offTel) = RuliteKnowledgeEngine.openIfAvailable(
            explicitPath = null,
            killSwitch = killSwitch,
            enabled = false,
        )
        assertNull(offEngine)
        assertFalse(offTel.enabled)
        assertTrue(offTel.fallbackReason.orEmpty().contains("disabled"))

        val (missingEngine, missingTel) = RuliteKnowledgeEngine.openIfAvailable(
            explicitPath = Path.of("/nonexistent/path/to/rulite-mcp"),
            killSwitch = killSwitch,
            enabled = true,
            env = { null },
        )
        assertNull(missingEngine)
        assertFalse(missingTel.enabled)
        assertTrue(missingTel.fallbackReason.orEmpty().contains("not found"))
    }

    @Test
    fun `openIfAvailable propagates KillSwitchEngaged deterministically`(@TempDir tempDir: Path) {
        val stubBin = tempDir.resolve("stub-rulite-mcp")
        Files.writeString(stubBin, "#!/bin/sh\nexit 0\n")
        Files.setPosixFilePermissions(
            stubBin,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )
        val settings = OssMaintainerSettings(dryRun = true)
        val engagedKillSwitch = KillSwitch(settings, env = { key -> if (key == "OSM_KILL") "1" else null })

        assertThrows<KillSwitchEngaged> {
            RuliteKnowledgeEngine.openIfAvailable(
                explicitPath = stubBin,
                killSwitch = engagedKillSwitch,
                enabled = true,
            )
        }
    }

    @Test
    fun `client enforces timeout and forcibly terminates hung child without deadlock`(@TempDir tempDir: Path) {
        val hangStub = tempDir.resolve("hang-rulite-mcp")
        Files.writeString(
            hangStub,
            """
            #!/bin/sh
            read -r init_line
            printf '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2024-11-05"}}\n'
            read -r notif_line
            sleep 30
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(
            hangStub,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )

        val killSwitch = KillSwitch(OssMaintainerSettings(dryRun = true))
        val client = RuliteMcpClient.start(hangStub, killSwitch = killSwitch, timeout = Duration.ofMillis(250))
        val startMs = System.currentTimeMillis()
        assertThrows<RuliteMcpException> {
            client.execute("describe")
        }
        val elapsedMs = System.currentTimeMillis() - startMs
        assertTrue(elapsedMs < 5_000, "Timeout cleanup took too long: ${elapsedMs}ms")
        client.close()
    }

    @Test
    fun `CodingWorkspaceTools fails closed cleanly without sidecar`(@TempDir tempDir: Path) {
        val tools = CodingWorkspaceTools(repoRoot = tempDir, allowedModulePrefix = "")
        assertFalse(tools.hasCodeGraph())
        assertFalse(tools.graphLookup("FixPlanner").ok)
        assertFalse(tools.graphBlastRadius("FixPlanner").ok)
        assertFalse(tools.semanticCodeSearch("FixPlanner").ok)
    }

    @Test
    fun `CliOptions and OptimizerCliOptions resolve rulite flags and reject invalid modes`() {
        val opts = CliOptions.resolve(
            args = arrayOf(
                "--rulite=off",
                "--rulite-mcp-bin=/opt/bin/rulite-mcp",
                "--target-repo-dir=/tmp/repo",
            ),
            env = { null },
        )
        assertEquals("off", opts.ruliteMode)
        assertEquals(Path.of("/opt/bin/rulite-mcp"), opts.ruliteMcpBin)
        assertEquals(Path.of("/tmp/repo"), opts.targetRepoDir)

        val envOpts = CliOptions.resolve(
            args = emptyArray(),
            env = { key ->
                when (key) {
                    RuliteKnowledgeEngine.MODE_ENV -> " auto "
                    RuliteKnowledgeEngine.BIN_ENV -> "/usr/local/bin/rulite-mcp"
                    RuliteKnowledgeEngine.TARGET_REPO_DIR_ENV -> "/work/embabel"
                    else -> null
                }
            },
        )
        assertEquals("auto", envOpts.ruliteMode)
        assertEquals(Path.of("/usr/local/bin/rulite-mcp"), envOpts.ruliteMcpBin)
        assertEquals(Path.of("/work/embabel"), envOpts.targetRepoDir)

        assertThrows<IllegalArgumentException> {
            CliOptions.parse(arrayOf("--rulite=bogus"))
        }
        assertThrows<IllegalArgumentException> {
            OptimizerCliOptions.parse(arrayOf("--target-dir=/tmp/repo", "--rulite=bogus"), env = { null })
        }
    }

    @Test
    fun `TriageReportFormatter renders active and fallback rulite sidecar telemetry`() {
        val now = Instant.parse("2026-12-14T00:00:00Z")
        val ranking = TriageRanking(RepoRef.UPSTREAM, emptyList(), dryRun = true)
        val activeTel = RunTelemetry(
            completedAt = now,
            durationMs = 420L,
            cacheHits = 10,
            cacheMisses = 2,
            cacheEntries = 12,
            llmCallsUsed = 0,
            maxLlmCallsPerDay = 100,
            authMode = "github-app",
            rulite = RuliteSidecarTelemetry(
                enabled = true,
                binaryPath = "rulite-mcp",
                indexedDocs = 125,
                codeGraphNodes = 557,
                codeGraphEdges = 1361,
                queryCount = 7,
                totalQueryMs = 14L,
                hybridDedupMatches = 2,
                sqlVerifiedRuns = 42,
            ),
        )

        val md = TriageReportFormatter.toMarkdown(ranking, telemetry = activeTel)
        assertTrue(md.contains("**rul-sqlite sidecar**: `active`"))
        assertTrue(md.contains("docs=`125`"))
        assertTrue(md.contains("codegraph=`557n/1361e`"))
        assertTrue(md.contains("hybridDedup=`2`"))
        assertTrue(md.contains("sqlRuns=`42`"))

        val json = JsonMapper.builder().build().readTree(TriageReportFormatter.toJson(ranking, telemetry = activeTel))
        val ruliteNode = json.path("telemetry").path("rulite")
        assertTrue(ruliteNode.path("enabled").asBoolean())
        assertEquals(125, ruliteNode.path("indexedDocs").asInt())
        assertEquals(2, ruliteNode.path("hybridDedupMatches").asInt())
        assertEquals(42, ruliteNode.path("sqlVerifiedRuns").asInt())

        val fallbackTel = activeTel.copy(
            rulite = RuliteSidecarTelemetry(enabled = false, fallbackReason = "rulite-mcp binary not found"),
        )
        val fallbackMd = TriageReportFormatter.toMarkdown(ranking, telemetry = fallbackTel)
        assertTrue(fallbackMd.contains("**rul-sqlite sidecar**: `fallback` (rulite-mcp binary not found)"))
        val fallbackJson = JsonMapper.builder().build().readTree(TriageReportFormatter.toJson(ranking, telemetry = fallbackTel))
        assertFalse(fallbackJson.path("telemetry").path("rulite").path("enabled").asBoolean())
        assertEquals("rulite-mcp binary not found", fallbackJson.path("telemetry").path("rulite").path("fallbackReason").asString(""))
    }
}
