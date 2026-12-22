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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path

class ToolAndContextParityTest {
    private val mapper: JsonMapper = JsonMapper.builder().build()

    @Test
    fun `v2 instructions tool schemas have 1-to-1 name and argument-key parity with ArcadeCodeOptimizerAgent dispatcher`() {
        val v2Text = Files.readString(Path.of("instructions/arcade-optimizer/v2.md"))
        val agentText = Files.readString(Path.of("src/main/kotlin/net/aikit/ossmaintainer/harness/ArcadeCodeOptimizerAgent.kt"))

        val schemaSection = v2Text.substringAfter("### Tool Argument Schemas").substringBefore("\n## ")
        val schemaLineRegex = Regex("""(?m)^-\s+`([a-z_]+)`:\s+`(\{.*?\})`""")
        val promptSchemas = linkedMapOf<String, Set<String>>()
        for (match in schemaLineRegex.findAll(schemaSection)) {
            val toolName = match.groupValues[1]
            val json = mapper.readTree(match.groupValues[2])
            val keys = buildSet {
                for (name in json.propertyNames()) add(name)
            }
            promptSchemas[toolName] = keys
        }
        assertTrue(promptSchemas.size >= 17, "Expected >=17 tools in v2.md, found ${promptSchemas.size}: ${promptSchemas.keys}")

        val executeBody = agentText.substringAfter("private fun executeTool(").substringBefore("private data class HardGateOutcome")
        val dispatcherBranchRegex = Regex("""(?m)^\s+"([a-z_]+)"\s*->""")
        val dispatcherTools = dispatcherBranchRegex.findAll(executeBody)
            .map { it.groupValues[1] }
            .toMutableSet()
        // `finish` is handled inline in the main turn loop
        assertTrue(agentText.contains("""if (toolName == "finish")"""), "Expected inline finish handler")
        dispatcherTools += "finish"

        assertEquals(
            dispatcherTools,
            promptSchemas.keys,
            "1:1 tool parity mismatch! prompt=${promptSchemas.keys.sorted()} vs dispatcher=${dispatcherTools.sorted()}",
        )

        // Verify every documented argument key is actually read via args.path("<key>") in the handler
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
                    "Tool '$toolName' declares argument '$key' in v2.md, but handler does not read args.path(\"$key\")",
                )
            }
        }
    }

    @Test
    fun `v3-java v3-python and v3-typescript instructions match Wave 8 and 9 tool schemas and rules`() {
        val v3Java = Files.readString(Path.of("instructions/arcade-optimizer/v3-java.md"))
        for (req in listOf(
            "graph_blast_radius", "graph_lookup", "semantic_search",
            "inspect_package_entities", "write_file", "run_build_and_test",
            "fetch_open_issues", "create_branch_and_commit", "open_fork_pr",
            "Stagnation Early-Stop", "3 consecutive non-improving",
        )) {
            assertTrue(v3Java.contains(req), "v3-java.md missing '$req'")
        }

        val v3Py = Files.readString(Path.of("instructions/arcade-optimizer/v3-python.md"))
        for (req in listOf(
            "graph_blast_radius", "graph_lookup", "semantic_search",
            "write_file", "run_build_and_test", "fetch_open_issues",
            "create_branch_commit_pr", "Stagnation Early-Stop", "3 consecutive non-improving",
        )) {
            assertTrue(v3Py.contains(req), "v3-python.md missing '$req'")
        }

        val v3Ts = Files.readString(Path.of("instructions/arcade-optimizer/v3-typescript.md"))
        for (req in listOf(
            "graph_blast_radius", "graph_lookup", "semantic_search",
            "write_file", "run_build_and_test", "check_hygiene",
            "fetch_open_issues", "create_branch_commit_pr",
            "AP-01", "AP-02", "AP-03", "AP-04", "AP-05",
            "Stagnation Early-Stop", "3 consecutive non-improving",
        )) {
            assertTrue(v3Ts.contains(req), "v3-typescript.md missing '$req'")
        }
    }

    @Test
    fun `static prompt prefix stays immutable across turns with zero timestamps or turn counters`() {
        val header = "## Assigned Optimization Task\n- **Target:** `mod-a`"
        val p1 = ArcadeCodeOptimizerAgent.renderTurnPrompt(header, emptyList(), 1, 65, 0, 50, true)
        val p2 = ArcadeCodeOptimizerAgent.renderTurnPrompt(header, listOf("### Turn 1\nobs"), 2, 65, 1, 50, true)
        val staticPrefix = p1.substringBefore("Turn 1/65")
        assertTrue(p2.startsWith(staticPrefix), "Static prefix must be byte-identical across turns")
        assertFalse(Regex("""\b\d{4}-\d{2}-\d{2}T\d{2}:\d{2}""").containsMatchIn(staticPrefix))
        assertFalse(Regex("""\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b""").containsMatchIn(staticPrefix))
        assertFalse(staticPrefix.contains("Turn 1/"))
    }

    @Test
    fun `repo contains zero stale legacy fork or muse-ember references`() {
        val staleTerms = listOf(
            "tuannx" + "/agents",
            "tuannx" + "/adk-java",
            "tuannx" + "/wayflow",
            "tuannx" + "/agent-spec",
            "arcade-agent" + "/openbot",
            "muse" + "-ember",
        )
        val textExts = setOf("kt", "java", "md", "yaml", "yml", "json", "jsonl", "sh", "ts", "py", "xml", "toml")
        val hits = mutableListOf<String>()
        Files.walk(Path.of(".")).use { stream ->
            for (p in stream) {
                if (!Files.isRegularFile(p)) continue
                val rel = p.toString().removePrefix("./").replace('\\', '/')
                if (rel.startsWith(".git/") || rel.startsWith("target/") || rel.contains("/target/") ||
                    rel.endsWith("ToolAndContextParityTest.kt") || rel.startsWith(".arcade")
                ) {
                    continue
                }
                val ext = rel.substringAfterLast('.', "").lowercase()
                if (ext !in textExts) continue
                val content = runCatching { Files.readString(p) }.getOrNull() ?: continue
                for (term in staleTerms) {
                    if (content.contains(term)) {
                        hits += "$rel contains '$term'"
                    }
                }
            }
        }
        assertTrue(hits.isEmpty(), "Found stale references:\n${hits.joinToString("\n")}")
    }
}
