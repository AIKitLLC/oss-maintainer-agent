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
package net.aikit.ossmaintainer.rulite

import net.aikit.ossmaintainer.config.OssMaintainerSettings
import net.aikit.ossmaintainer.guard.KillSwitch
import net.aikit.ossmaintainer.harness.InstructionRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

class PolyglotCodegraphEngineTest {

    private val mapper: JsonMapper = JsonMapper.builder().build()

    private fun openLiveEngine(): PolyglotCodegraphEngine {
        val bin = RuliteKnowledgeEngine.resolveBinaryPath()
            ?: error("Expected ~/.local/bin/rulite-mcp to be installed (run scripts/build-rulite-mcp.sh)")
        val killSwitch = KillSwitch(OssMaintainerSettings(dryRun = true))
        return PolyglotCodegraphEngine.open(explicitPath = bin, killSwitch = killSwitch)
    }

    @Test
    fun `native graph_ingest works across jvm-kotlin, jvm-java, typescript, and python`(@TempDir tempDir: Path) {
        val ktDir = Files.createDirectories(tempDir.resolve("kotlin"))
        Files.writeString(
            ktDir.resolve("Alpha.kt"),
            """
            package sample.alpha
            import sample.beta.BetaService
            class AlphaService(private val beta: BetaService) {
                fun runAlpha(): Int = beta.compute()
            }
            """.trimIndent(),
        )
        Files.writeString(
            ktDir.resolve("Beta.kt"),
            """
            package sample.beta
            class BetaService {
                fun compute(): Int = 42
            }
            """.trimIndent(),
        )

        val javaDir = Files.createDirectories(tempDir.resolve("java"))
        Files.writeString(
            javaDir.resolve("AdvisorHub.java"),
            """
            package sample.advisor;
            public class AdvisorHub {
                private final ContextBag bag = new ContextBag();
                public String forward() { return bag.merge(); }
            }
            """.trimIndent(),
        )
        Files.writeString(
            javaDir.resolve("ContextBag.java"),
            """
            package sample.advisor;
            public class ContextBag {
                public String merge() { return "ok"; }
            }
            """.trimIndent(),
        )

        val tsDir = Files.createDirectories(tempDir.resolve("ts"))
        Files.writeString(
            tsDir.resolve("a.ts"),
            """
            import { bFn } from "./b";
            export function aFn(): number { return bFn() + 1; }
            """.trimIndent(),
        )
        Files.writeString(
            tsDir.resolve("b.ts"),
            """
            import { aFn } from "./a";
            export function bFn(): number { return aFn() - 1; }
            """.trimIndent(),
        )

        val pyDir = Files.createDirectories(tempDir.resolve("py"))
        Files.writeString(
            pyDir.resolve("flow_a.py"),
            """
            from flow_b import step_b
            def step_a():
                return step_b()
            """.trimIndent(),
        )
        Files.writeString(
            pyDir.resolve("flow_b.py"),
            """
            from flow_a import step_a
            def step_b():
                return step_a()
            """.trimIndent(),
        )

        openLiveEngine().use { engine ->
            val pinnedShort = Files.readString(Path.of("scripts/rulite-mcp.ref")).trim().take(8)
            assertTrue(
                Regex("""^\d+\.\d+\.\d+\+[0-9a-f]{7,}$""").matches(engine.binaryVersion()) &&
                    engine.binaryVersion().endsWith("+$pinnedShort"),
                "Expected rulite-mcp semver+$pinnedShort version, got '${engine.binaryVersion()}'",
            )

            // 1. Kotlin
            val ktHandle = engine.ingest(ktDir, "jvm-kotlin")
            assertEquals(CodegraphIngestMode.NATIVE_GRAPH_INGEST, ktHandle.mode)
            assertEquals("jvm", ktHandle.ingestLang)
            assertTrue(ktHandle.ingestedNodes >= 4)
            assertTrue(engine.lookupSymbols(ktHandle, "AlphaService").any { it.name == "AlphaService" })
            assertTrue(engine.blastRadius(ktHandle, "AlphaService", k = 3, hops = 2).affectedNodeCount >= 2)

            // 2. Java
            val javaHandle = engine.ingest(javaDir, "jvm-java")
            assertEquals(CodegraphIngestMode.NATIVE_GRAPH_INGEST, javaHandle.mode)
            assertEquals("jvm", javaHandle.ingestLang)
            assertTrue(engine.lookupSymbols(javaHandle, "AdvisorHub").any { it.name == "AdvisorHub" })
            assertTrue(engine.blastRadius(javaHandle, "AdvisorHub forward", k = 3, hops = 2).affectedNodeCount >= 2)

            // 3. TypeScript (mapped from "typescript" -> "ts")
            val tsHandle = engine.ingest(tsDir, "typescript")
            assertEquals(CodegraphIngestMode.NATIVE_GRAPH_INGEST, tsHandle.mode)
            assertEquals("ts", tsHandle.ingestLang)
            val tsLookup = engine.lookupSymbols(tsHandle, "aFn")
            assertTrue(tsLookup.any { it.name == "aFn" && it.line >= 1 })
            val tsBefore = engine.summarize(tsHandle)
            assertTrue(tsBefore.sccCount >= 1, "Expected native TS cycle detection SCC >= 1")
            val tsBr = engine.blastRadius(tsHandle, "aFn", k = 3, hops = 2)
            assertTrue(tsBr.affectedNodeCount >= 2)

            // Post-edit cycle elimination on TS tree -> verify delta drops SCC count
            Files.writeString(
                tsDir.resolve("types.ts"),
                """
                export interface Payload { count: number; }
                export function baseCount(p: Payload): number { return p.count; }
                """.trimIndent(),
            )
            Files.writeString(
                tsDir.resolve("a.ts"),
                """
                import { baseCount } from "./types";
                export function aFn(): number { return baseCount({ count: 1 }) + 1; }
                """.trimIndent(),
            )
            Files.writeString(
                tsDir.resolve("b.ts"),
                """
                import { baseCount } from "./types";
                export function bFn(): number { return baseCount({ count: 2 }) - 1; }
                """.trimIndent(),
            )
            val tsAfterHandle = engine.ingest(tsDir, "typescript")
            val tsAfter = engine.summarize(tsAfterHandle)
            assertEquals(0, tsAfter.sccCount, "Expected zero SCCs after extracting leaf types.ts")
            val delta = engine.diffSnapshots(tsBefore, tsAfter)
            assertTrue(delta.sccCountDelta < 0, "Expected sccCountDelta < 0, got ${delta.sccCountDelta}")
            assertTrue(delta.largestSccSizeDelta < 0, "Expected largestSccSizeDelta < 0")

            // 4. Python
            val pyHandle = engine.ingest(pyDir, "python")
            assertEquals(CodegraphIngestMode.NATIVE_GRAPH_INGEST, pyHandle.mode)
            assertEquals("python", pyHandle.ingestLang)
            assertTrue(engine.lookupSymbols(pyHandle, "step_a").any { it.name == "step_a" && it.line >= 1 })
            assertTrue(engine.semanticSearch(pyHandle, "step_a", k = 3).isNotEmpty())
            val pySummary = engine.summarize(pyHandle)
            assertTrue(pySummary.sccCount >= 1, "Expected native Python cycle detection SCC >= 1")
        }
    }

    @Test
    fun `doc_sql_fallback powers lookup, 2-hop blast radius, and TYPE_CHECKING cycle exclusion`(@TempDir tempDir: Path) {
        val tsDir = Files.createDirectories(tempDir.resolve("ts_fb"))
        Files.writeString(
            tsDir.resolve("hub.ts"),
            """
            import { leafFn } from "./leaf";
            export interface HubState { active: boolean; }
            export function runHub(): number { return leafFn(); }
            """.trimIndent(),
        )
        Files.writeString(
            tsDir.resolve("leaf.ts"),
            """
            export function leafFn(): number { return 7; }
            """.trimIndent(),
        )

        val pyDir = Files.createDirectories(tempDir.resolve("py_fb"))
        Files.writeString(
            pyDir.resolve("mod_a.py"),
            """
            from typing import TYPE_CHECKING
            if TYPE_CHECKING:
                from mod_b import Beta
            class Alpha:
                def run(self):
                    return 1
            """.trimIndent(),
        )
        Files.writeString(
            pyDir.resolve("mod_b.py"),
            """
            from mod_a import Alpha
            class Beta:
                def build(self):
                    return Alpha()
            """.trimIndent(),
        )

        openLiveEngine().use { engine ->
            val tsFb = engine.ingest(tsDir, "typescript", forceDocSqlFallback = true)
            assertEquals(CodegraphIngestMode.DOC_SQL_FALLBACK, tsFb.mode)
            assertTrue(tsFb.ingestedNodes >= 4)
            assertTrue(tsFb.ingestedEdges >= 3)
            val hits = engine.lookupSymbols(tsFb, "HubState", exact = true)
            assertEquals(1, hits.size)
            assertEquals("hub.ts", hits.single().path)
            assertEquals(2, hits.single().line)
            val br = engine.blastRadius(tsFb, "runHub", k = 2, hops = 2)
            assertTrue(br.affectedNodeCount >= 2, "Expected 2-hop SQL blast radius >= 2, got ${br.affectedNodeCount}")
            assertTrue(engine.semanticSearch(tsFb, "leafFn", k = 3).isNotEmpty())

            // Python TYPE_CHECKING import must NOT create a runtime cycle in fallback extractor
            val pyFb = engine.ingest(pyDir, "python", forceDocSqlFallback = true)
            val pySummary = engine.summarize(pyFb)
            assertEquals(0, pySummary.sccCount, "Expected 0 runtime SCCs when reverse import is guarded by TYPE_CHECKING")
        }
    }

    @Test
    fun `CodegraphReceipt enforces GATE-RUL-CODEGRAPH thresholds and emits schema-valid JSON`(@TempDir tempDir: Path) {
        val tsDir = Files.createDirectories(tempDir.resolve("ts_rcpt"))
        Files.writeString(
            tsDir.resolve("index.ts"),
            """
            export function startAgent(): string { return "ok"; }
            """.trimIndent(),
        )
        openLiveEngine().use { engine ->
            val handle = engine.ingest(tsDir, "typescript")

            // Fail: 0 codegraph calls and 0 blast radius calls
            val failNoCalls = engine.buildReceipt(
                project = "cloudflare-agents",
                handle = handle,
                hubFanoutDelta = 0,
                policy = CodegraphGatePolicy(minCodegraphCalls = 2, mandatoryTurn1BlastRadius = true),
                timestamp = Instant.parse("2026-12-20T14:30:00Z"),
            )
            assertFalse(failNoCalls.passed)
            assertTrue(failNoCalls.notes.orEmpty().contains("min_codegraph_calls"))
            assertTrue(failNoCalls.notes.orEmpty().contains("blast_radius_calls"))

            // Pass: Turn-1 blast_radius + lookup satisfy minCodegraphCalls=2
            engine.blastRadius(handle, "startAgent", k = 3, hops = 2)
            engine.lookupSymbols(handle, "startAgent")
            val passing = engine.buildReceipt(
                project = "cloudflare-agents",
                handle = handle,
                hubFanoutDelta = 0,
                policy = CodegraphGatePolicy(minCodegraphCalls = 2, maxBlastRadiusNodes = 10, maxHubFanoutDelta = 0),
                timestamp = Instant.parse("2026-12-20T14:30:00Z"),
            )
            assertTrue(passing.passed, "Expected passing receipt, notes=${passing.notes}")

            val receiptFile = engine.writeReceipt(tempDir.resolve("codegraph-receipt.json"), passing)
            val json = mapper.readTree(Files.readString(receiptFile))
            val expectedKeys = setOf(
                "schema_version",
                "project",
                "language",
                "mcp_binary_version",
                "ingested_nodes",
                "ingested_edges",
                "codegraph_calls",
                "blast_radius_calls",
                "lookup_calls",
                "max_affected_nodes",
                "hub_fanout_delta",
                "passed",
                "timestamp",
                "ingest_mode",
            )
            assertEquals(expectedKeys, json.propertyNames().toSet())
            assertEquals("1.0", json.path("schema_version").asString())
            assertEquals("cloudflare-agents", json.path("project").asString())
            assertEquals("typescript", json.path("language").asString())
            assertTrue(json.path("passed").asBoolean())

            // Fail: max_blast_radius_nodes exceeded
            val failBlast = engine.buildReceipt(
                project = "cloudflare-agents",
                handle = handle,
                hubFanoutDelta = 0,
                policy = CodegraphGatePolicy(minCodegraphCalls = 2, maxBlastRadiusNodes = 0),
                timestamp = Instant.parse("2026-12-20T14:30:00Z"),
            )
            assertFalse(failBlast.passed)
            assertTrue(failBlast.notes.orEmpty().contains("max_blast_radius_nodes"))

            // Fail: hub_fanout_delta regression
            val failFanout = engine.buildReceipt(
                project = "cloudflare-agents",
                handle = handle,
                hubFanoutDelta = 2,
                policy = CodegraphGatePolicy(minCodegraphCalls = 2, maxHubFanoutDelta = 0),
                timestamp = Instant.parse("2026-12-20T14:30:00Z"),
            )
            assertFalse(failFanout.passed)
            assertTrue(failFanout.notes.orEmpty().contains("hub_fanout_delta"))
        }
    }

    @Test
    fun `language-specific v3 optimizer instructions load cleanly with mandatory codegraph guidance`() {
        val cases = listOf(
            "instructions/arcade-optimizer/v3-java.md" to "v3.0-arcade-java-codegraph",
            "instructions/arcade-optimizer/v3-typescript.md" to "v3.0-arcade-typescript-codegraph",
            "instructions/arcade-optimizer/v3-python.md" to "v3.0-arcade-python-codegraph",
        )
        for ((relPath, expectedVersion) in cases) {
            val profile = InstructionRegistry.loadInstructionProfile(Path.of(relPath))
            assertEquals(expectedVersion, profile.version)
            assertTrue(profile.content.contains("Turn 1 mandatory"))
            assertTrue(profile.content.contains("graph_blast_radius"))
            assertTrue(profile.content.contains("graph_lookup"))
            assertTrue(profile.content.contains("semantic_search"))
            assertTrue(profile.content.contains("GATE-RUL-CODEGRAPH"))
        }
        val tsContent = Files.readString(Path.of("instructions/arcade-optimizer/v3-typescript.md"))
        assertTrue(tsContent.contains("oxlint"))
        assertTrue(tsContent.contains("biome"))
        val pyContent = Files.readString(Path.of("instructions/arcade-optimizer/v3-python.md"))
        assertTrue(pyContent.contains("TYPE_CHECKING"))
        assertTrue(pyContent.contains("__all__"))
        assertTrue(pyContent.contains("ruff"))
        assertTrue(pyContent.contains("pytest"))
    }
}
