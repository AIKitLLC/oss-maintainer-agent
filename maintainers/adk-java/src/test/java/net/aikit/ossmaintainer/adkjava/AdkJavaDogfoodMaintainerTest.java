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
package net.aikit.ossmaintainer.adkjava;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdkJavaDogfoodMaintainerTest {

    @Test
    void sessionEventPersistenceRoundTripIsSymmetric() {
        AdkJavaDogfoodMaintainer maintainer = new AdkJavaDogfoodMaintainer();
        var session = new AdkJavaDogfoodMaintainer.AdkSession(
                "sess-42",
                "adk-java-maintainer",
                "tuannx",
                Map.of("turn", 2L, "problem_id", "PROB-ALL-PERSISTENCE-ASYMMETRY"),
                List.of(
                        new AdkJavaDogfoodMaintainer.AdkEvent("e1", "inv-1", "user", "Check ADK runner", 1000L),
                        new AdkJavaDogfoodMaintainer.AdkEvent("e2", "inv-1", "LlmAgent", "Blast radius OK", 2000L)
                ),
                2000L
        );
        var outcome = maintainer.verifySessionEventSymmetry(session);
        assertEquals("GATE-CUSTOM-ADK-SESSION-EVENT-SYMMETRY", outcome.gateId());
        assertTrue(outcome.passed(), outcome.detail());
    }

    @Test
    void allJavaSourcesCarryApacheLicenseHeader(@TempDir Path tempDir) throws Exception {
        AdkJavaDogfoodMaintainer maintainer = new AdkJavaDogfoodMaintainer();
        Path realSrc = Path.of("src/main/java").toAbsolutePath().normalize();
        var realResult = maintainer.verifyApacheLicenseHeaders(realSrc);
        assertEquals("GATE-CUSTOM-ADK-LICENSE-HEADER", realResult.gateId());
        assertTrue(realResult.passed(), realResult.detail());

        Path missingHeader = tempDir.resolve("NoHeader.java");
        Files.writeString(missingHeader, "public class NoHeader {}\n");
        var failResult = maintainer.verifyApacheLicenseHeaders(tempDir);
        assertFalse(failResult.passed());
        assertTrue(failResult.detail().contains("NoHeader.java"));
    }

    @Test
    void forkBridgeAndToolsetMetadataAreWellFormed() {
        AdkJavaDogfoodMaintainer maintainer = new AdkJavaDogfoodMaintainer();
        var bridge = maintainer.inspectForkBridge();
        assertEquals(AdkJavaDogfoodMaintainer.FORK_LLM_AGENT_CLASS, bridge.llmAgentClass());
        assertEquals(AdkJavaDogfoodMaintainer.FORK_RUNNER_CLASS, bridge.runnerClass());
        assertEquals(List.of("rul_graph_blast_radius", "rul_graph_lookup"),
                AdkCodegraphMcpToolset.declaredToolNames());

        Map<String, String> env = new HashMap<>();
        env.put("HOME", "/home/antigravity");
        env.put("GOOGLE_API_KEY", "secret");
        env.put("GITHUB_TOKEN", "ghp_secret");
        AdkCodegraphMcpToolset.scrubEnvironment(env);
        assertEquals(Map.of("HOME", "/home/antigravity"), env);
    }

    @Test
    void selfRebuildRerunAndRollbackLoop(@TempDir Path tempDir) throws Exception {
        Path watched = tempDir.resolve("core");
        Files.createDirectories(watched);
        Path runnerFile = watched.resolve("InMemoryRunner.java");
        Files.writeString(runnerFile, "class InMemoryRunner { int gen = 1; }\n");
        Path manifest = tempDir.resolve("runtime-manifest.json");

        var r1 = AdkJavaDogfoodMaintainer.runDriftRebuildAndRerun(
                manifest, "adk-sha-1", watched, true, gen -> true, gen -> true);
        assertEquals(0, r1.generationBefore());
        assertEquals(1, r1.generationAfter());
        assertEquals("UNBUILT_GENERATION_0", r1.driftReason());
        assertTrue(r1.rerunPassed());

        Files.writeString(runnerFile, "class InMemoryRunner { int gen = 2; }\n");
        var r2 = AdkJavaDogfoodMaintainer.runDriftRebuildAndRerun(
                manifest, "adk-sha-1", watched, true, gen -> true, gen -> true);
        assertEquals(2, r2.generationAfter());
        assertEquals("WORKING_TREE_PATCHED", r2.driftReason());

        var r3 = AdkJavaDogfoodMaintainer.runDriftRebuildAndRerun(
                manifest, "adk-sha-bad", watched, true, gen -> true, gen -> false);
        assertFalse(r3.rerunPassed());
        assertTrue(r3.rolledBack());
        assertEquals("rolled-back", r3.status());
        assertEquals(2, r3.generationAfter());
        assertEquals("adk-sha-1", r3.activeSha());
    }

    @Test
    void liveRuliteMcpToolsetBlastRadiusAndReceipt(@TempDir Path tempDir) throws Exception {
        Path binary = AdkCodegraphMcpToolset.defaultBinaryPath();
        Assumptions.assumeTrue(Files.isExecutable(binary), "rulite-mcp not installed at " + binary);

        Path srcDir = Path.of("src/main/java").toAbsolutePath().normalize();
        Path receiptPath = tempDir.resolve("codegraph-receipt.json");
        try (AdkCodegraphMcpToolset toolset = AdkCodegraphMcpToolset.start(binary, Duration.ofSeconds(20))) {
            String handle = toolset.ingestJvmDirectory(srcDir);
            assertFalse(handle.isBlank());
            Map<String, Object> blast = toolset.invokeTool(
                    AdkCodegraphMcpToolset.TOOL_BLAST_RADIUS,
                    Map.of("query_text", "AdkSession AdkEvent InMemoryRunner", "k", 5, "hops", 1));
            int affected = MiniJson.asInt(blast.get("node_count"), MiniJson.asList(blast.get("seeds")).size());
            Map<String, Object> lookup = toolset.invokeTool(
                    AdkCodegraphMcpToolset.TOOL_LOOKUP,
                    Map.of("name", "AdkJavaDogfoodMaintainer", "exact", false));
            assertFalse(MiniJson.asList(lookup.get("nodes")).isEmpty(), "Expected lookup hit for AdkJavaDogfoodMaintainer");

            Map<String, Object> receipt = toolset.emitReceipt("adk-java", "jvm-java", affected, 160, 2, receiptPath);
            assertTrue(MiniJson.asBoolean(receipt.get("passed"), false), "Receipt failed: " + receipt);
            assertEquals("1.0", receipt.get("schema_version"));
            assertEquals("adk-java", receipt.get("project"));
            assertTrue(MiniJson.asInt(receipt.get("codegraph_calls"), 0) >= 2);
            assertTrue(Files.exists(receiptPath));
        }
    }

    @Test
    void metaMuseClientSendsExactWirePayloadAndRespectsPrimaryKey() throws Exception {
        java.util.List<String> requestedModels = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.concurrent.atomic.AtomicReference<String> lastAuth = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicReference<String> lastBody = new java.util.concurrent.atomic.AtomicReference<>("");
        com.sun.net.httpserver.HttpServer server =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastBody.set(body);
            Map<String, Object> parsed = MiniJson.parseObject(body);
            requestedModels.add(MiniJson.asString(parsed.get("model"), ""));
            byte[] ok = "{\"choices\":[{\"message\":{\"content\":\"meta-adk-java-ok\"}}]}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (var os = exchange.getResponseBody()) {
                os.write(ok);
            }
        });
        server.start();
        try {
            String dummyPrimary = "meta-primary" + "-unit-value";
            String dummyAlias = "meta-alias" + "-unit-value";
            Map<String, String> env = Map.of(
                    "META_API_KEY", dummyPrimary,
                    "MODEL_API_KEY", dummyAlias,
                    "OSM_META_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"
            );
            Map<String, Object> info = MetaMuseLlmClient.readiness(env);
            assertEquals("meta-model-api", info.get("provider"));
            assertEquals("muse-ember-1.1", info.get("default_model"));
            assertEquals(262_144, info.get("max_output_tokens"));
            assertEquals(true, info.get("omit_json_object_response_format"));
            assertEquals("META_API_KEY", info.get("api_key_source"));
            assertFalse(MiniJson.stringify(info).contains(dummyPrimary));

            MetaMuseLlmClient client = MetaMuseLlmClient.fromEnv(env, Duration.ofSeconds(5));
            var result = client.complete("sys prompt", "verify ADK session symmetry");
            assertEquals("muse-ember-1.1", result.model());
            assertEquals("meta-adk-java-ok", result.content());
            assertEquals(1, result.attempts());
            assertEquals(java.util.List.of("muse-ember-1.1"), requestedModels);
            assertEquals("Bearer " + dummyPrimary, lastAuth.get());
            assertTrue(lastBody.get().contains("\"model\":\"muse-ember-1.1\""), lastBody.get());
            assertTrue(lastBody.get().contains("\"max_tokens\":262144"), lastBody.get());
            assertFalse(lastBody.get().contains("\"response_format\""), "response_format must be omitted");
        } finally {
            server.stop(0);
        }
    }
}
