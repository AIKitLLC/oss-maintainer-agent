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

import net.aikit.ossmaintainer.harness.ArcadeTaskDiscovery
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class LatestCheckpointTest {
    private val mapper: JsonMapper = JsonMapper.builder().build()

    @Test
    fun `check-latest-stack filters pre-releases and computes delta against previous checkpoint`(@TempDir tmp: Path) {
        val fixture = tmp.resolve("fixture.json")
        Files.writeString(
            fixture,
            """
            {
              "checkpoint_id": "2026-W52",
              "checked_at_utc": "2026-12-28T02:23:00Z",
              "adoptium": { "latest_ga": 27, "lts": 25, "ea_watch": 28, "release_tag": "jdk-27.0.1.1+4" },
              "maven": {
                "kotlin": ["2.2.21", "2.5.0", "2.5.20-Beta1"],
                "spring_boot": ["4.1.0", "4.1.4", "4.2.1", "4.3.0-M1"],
                "jackson3": ["3.3.1", "3.4.0-RC1"],
                "maven_surefire": ["3.5.6", "3.7.0"],
                "maven_compiler": ["3.15.0", "3.16.0", "4.0.0-beta-5"],
                "postgresql_jdbc": ["42.7.15"],
                "spotbugs_maven_plugin": ["4.10.5.0"],
                "sb_contrib": ["7.7.4"]
              },
              "rulite": {
                "latest_sha": "2346f8d295f1247e73644a7a69da7beb7afcb860",
                "latest_date": "2026-12-24T13:25:45Z",
                "label": "rul v1.3.3"
              },
              "embabel": {
                "fork_version": "1.5.6-SNAPSHOT",
                "fork_build_parent": "2.0.6-SNAPSHOT",
                "upstream_version": "1.5.7-SNAPSHOT",
                "upstream_build_parent": "2.0.6"
              },
              "openrouter_free_tools": { "count": 14, "sample_ids": ["a:free"] }
            }
            """.trimIndent(),
        )
        val prev = tmp.resolve("prev.json")
        Files.writeString(
            prev,
            """
            {
              "checkpoint_id": "2026-W51",
              "components": {
                "jdk_latest_ga": { "latest_ga": 27 },
                "kotlin": { "latest_ga": "2.4.21" },
                "spring_boot": { "latest_ga": "4.2.1" },
                "jackson3": { "latest_ga": "3.3.1" },
                "maven_surefire": { "latest_ga": "3.7.0" },
                "maven_compiler_3x": { "latest_ga": "3.16.0" },
                "postgresql_jdbc": { "latest_ga": "42.7.15" },
                "rulite_mcp": { "latest_sha": "7e9bfc6a3356453265ead1b7b2fad75976d48582" },
                "embabel_agent_upstream": { "upstream_version": "1.5.7-SNAPSHOT" }
              }
            }
            """.trimIndent(),
        )
        val outJson = tmp.resolve("out.json")
        val archDir = tmp.resolve("checkpoints")
        val outMd = tmp.resolve("out.md")

        val proc = ProcessBuilder(
            "bash",
            "scripts/check-latest-stack.sh",
            "--offline-fixture",
            fixture.toString(),
            "--prev",
            prev.toString(),
            "--out-json",
            outJson.toString(),
            "--out-archive-dir",
            archDir.toString(),
            "--out-md",
            outMd.toString(),
        ).redirectErrorStream(true).start()
        assertTrue(proc.waitFor(20, TimeUnit.SECONDS))
        val output = proc.inputStream.bufferedReader().readText()
        assertEquals(0, proc.exitValue(), "check-latest-stack.sh failed: $output")

        val root = mapper.readTree(Files.readString(outJson))
        assertEquals("2026-W52", root.path("checkpoint_id").asString(""))
        val comps = root.path("components")
        assertEquals("2.5.0", comps.path("kotlin").path("latest_ga").asString(""))
        assertEquals("2.5.20-Beta1", comps.path("kotlin").path("pre_watch").asString(""))
        assertEquals("4.2.1", comps.path("spring_boot").path("latest_ga").asString(""))
        assertEquals("4.3.0-M1", comps.path("spring_boot").path("pre_watch").asString(""))
        assertEquals("3.3.1", comps.path("jackson3").path("latest_ga").asString(""))
        assertEquals("3.16.0", comps.path("maven_compiler_3x").path("latest_ga").asString(""))
        assertEquals("4.0.0-beta-5", comps.path("maven_compiler_3x").path("pre_watch").asString(""))
        assertEquals(28, comps.path("jdk_latest_ga").path("ea_watch").asInt())

        val changedNames = root.path("changed_since_prev").values().map { it.path("component").asString("") }.toSet()
        assertEquals(setOf("kotlin", "rulite_mcp"), changedNames)
        assertTrue(Files.isRegularFile(archDir.resolve("2026-W52.json")))
        assertTrue(Files.readString(outMd).contains("Weekly Latest Stack Checkpoint — `2026-W52`"))
    }

    @Test
    fun `detectRepoJavaBaseline reads dynamic targetLatest and targetLts from checkpoint JSON`(@TempDir tmp: Path) {
        Files.writeString(tmp.resolve("pom.xml"), "<project><properties><java.version>21</java.version></properties></project>")
        val cpDir = tmp.resolve("triage-state")
        Files.createDirectories(cpDir)
        Files.writeString(
            cpDir.resolve("latest-checkpoint.json"),
            """{"components":{"jdk_latest_ga":{"latest_ga":28,"lts":25}}}""",
        )
        val baseline = ArcadeTaskDiscovery.detectRepoJavaBaseline(tmp, checkpointPath = cpDir.resolve("latest-checkpoint.json"))
        assertEquals(28, baseline.targetLatest)
        assertEquals(25, baseline.targetLts)
        assertTrue(baseline.upgradeReady)
        assertTrue(baseline.formatSummary().contains("JDK 21 -> JDK 28 latest GA; LTS=25"))
    }

    @Test
    fun `rulite-mcp ref is centralized and workflows have zero stale checkout v5 or unpinned weekly actions`() {
        val ref = Files.readString(Path.of("scripts/rulite-mcp.ref")).trim()
        assertTrue(Regex("""^[0-9a-f]{40}$""").matches(ref), "Invalid scripts/rulite-mcp.ref: $ref")

        val wfDir = Path.of(".github/workflows")
        Files.list(wfDir).use { stream ->
            for (wf in stream) {
                if (!wf.toString().endsWith(".yml")) continue
                val txt = Files.readString(wf)
                assertFalse(
                    txt.contains("7e9bfc6a3356453265ead1b7b2fad75976d48582"),
                    "${wf.fileName} still hardcodes old rulite SHA",
                )
                assertFalse(
                    txt.contains("fbc6f3992d24b796d5a048ff273f7fcc4a7b6c09"),
                    "${wf.fileName} still pins old actions/checkout@v5",
                )
                if (txt.contains("rulite-mcp-")) {
                    assertTrue(
                        txt.contains("hashFiles('scripts/rulite-mcp.ref')"),
                        "${wf.fileName} must derive rulite cache key from hashFiles('scripts/rulite-mcp.ref')",
                    )
                }
            }
        }

        val weekly = Files.readString(wfDir.resolve("weekly-latest-checkpoint.yml"))
        assertTrue(weekly.contains("""cron: "23 2 * * 1""""))
        val unpinned = Regex("""(?m)^\s*-?\s*uses:\s*([^\s#]+)""").findAll(weekly)
            .map { it.groupValues[1] }
            .filter { !it.startsWith("./") && !Regex("""@[0-9a-f]{40}$""").containsMatchIn(it) }
            .toList()
        assertTrue(unpinned.isEmpty(), "Unpinned actions in weekly-latest-checkpoint.yml: $unpinned")
        assertTrue(Regex("""(?m)^\s*if:.*\bsecrets\.""").findAll(weekly).toList().isEmpty())
    }
}
