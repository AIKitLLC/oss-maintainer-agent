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
package net.aikit.ossmaintainer.springai;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpringAiDogfoodMaintainerTest {

    @Test
    void multiSystemMessagesSurviveWhenInternalHistoryDisabled() {
        SpringAiAdvisorDogfoodHarness harness = new SpringAiAdvisorDogfoodHarness();
        var pass = harness.verifyMultiSystemMessageGate(
                new SpringAiAdvisorDogfoodHarness.ToolCallingAdvisorModel(true));
        assertEquals("GATE-CUSTOM-SPRINGAI-ADVISOR-SYSTEM-MESSAGES", pass.gateId());
        assertTrue(pass.passed(), pass.detail());

        var regression = harness.verifyMultiSystemMessageGate(
                new SpringAiAdvisorDogfoodHarness.ToolCallingAdvisorModel(false));
        assertFalse(regression.passed(), "Expected buggy head-only forwarding to fail #7661 gate");
    }

    @Test
    void emptyStreamRetainsSessionContext() {
        SpringAiAdvisorDogfoodHarness harness = new SpringAiAdvisorDogfoodHarness();
        var pass = harness.verifyEmptyStreamContextGate(
                new SpringAiAdvisorDogfoodHarness.SessionMemoryStreamAdvisorModel(true));
        assertEquals("GATE-CUSTOM-SPRINGAI-STREAM-CONTEXT", pass.gateId());
        assertTrue(pass.passed(), pass.detail());

        var regression = harness.verifyEmptyStreamContextGate(
                new SpringAiAdvisorDogfoodHarness.SessionMemoryStreamAdvisorModel(false));
        assertFalse(regression.passed(), "Expected unbound stream session to fail #7510 gate");
    }

    @Test
    void forkBridgeReportsClassMetadataCleanly() {
        SpringAiAdvisorDogfoodHarness harness = new SpringAiAdvisorDogfoodHarness();
        var status = harness.inspectLinkedForkClass();
        assertEquals(SpringAiAdvisorDogfoodHarness.FORK_ADVISOR_CLASS, status.advisorClassName());
        assertNotNull(status.advisorMethods());
        if (status.linked()) {
            assertFalse(status.advisorMethods().isEmpty());
        }
    }

    @Test
    void scrubEnvironmentRemovesSecretsAndTokens() {
        Map<String, String> env = new HashMap<>();
        env.put("PATH", "/usr/bin");
        env.put("GITHUB_TOKEN", "ghp_redacted");
        env.put("OPENAI_API_KEY", "sk-redacted");
        env.put("DB_PASSWORD", "pw");
        RulCodegraphStdioClient.scrubEnvironment(env);
        assertEquals(Map.of("PATH", "/usr/bin"), env);
    }

    @Test
    void driftRebuildRerunAndRollbackCycleWorks(@TempDir Path tempDir) throws Exception {
        Path watched = tempDir.resolve("src");
        Files.createDirectories(watched);
        Path advisorFile = watched.resolve("ToolCallingAdvisor.java");
        Files.writeString(advisorFile, "class ToolCallingAdvisor { int v = 1; }\n");
        Path manifest = tempDir.resolve("runtime-manifest.json");

        // Gen 0 -> Gen 1 (unbuilt)
        var r1 = SpringAiSelfRebuildRunner.runDriftRebuildAndRerun(
                manifest, "sha-111", watched, true, gen -> true, gen -> true);
        assertEquals(0, r1.generationBefore());
        assertEquals(1, r1.generationAfter());
        assertTrue(r1.rebuilt());
        assertTrue(r1.rerunPassed());
        assertEquals("UNBUILT_GENERATION_0", r1.driftReason());

        // Same SHA + same tree -> UP_TO_DATE
        var r2 = SpringAiSelfRebuildRunner.runDriftRebuildAndRerun(
                manifest, "sha-111", watched, true, gen -> false, gen -> true);
        assertFalse(r2.rebuilt());
        assertTrue(r2.rerunPassed());
        assertEquals("UP_TO_DATE", r2.driftReason());

        // Working tree patched -> Gen 1 -> Gen 2
        Files.writeString(advisorFile, "class ToolCallingAdvisor { int v = 2; }\n");
        var r3 = SpringAiSelfRebuildRunner.runDriftRebuildAndRerun(
                manifest, "sha-111", watched, true, gen -> true, gen -> true);
        assertEquals(1, r3.generationBefore());
        assertEquals(2, r3.generationAfter());
        assertTrue(r3.rebuilt());
        assertEquals("WORKING_TREE_PATCHED", r3.driftReason());

        // Broken fork head -> fails selfcheck and rolls back to gen 2 / sha-111
        var r4 = SpringAiSelfRebuildRunner.runDriftRebuildAndRerun(
                manifest, "sha-bad", watched, true, gen -> true, gen -> false);
        assertFalse(r4.rerunPassed());
        assertTrue(r4.rolledBack());
        assertEquals("rolled-back", r4.status());
        assertEquals(2, r4.generationAfter());
        assertEquals("sha-111", r4.activeSha());
    }

    @Test
    void liveRuliteMcpCodegraphBlastRadiusAndReceipt(@TempDir Path tempDir) throws Exception {
        Path binary = RulCodegraphStdioClient.defaultBinaryPath();
        Assumptions.assumeTrue(Files.isExecutable(binary), "rulite-mcp not installed at " + binary);

        Path srcDir = Path.of("src/main/java").toAbsolutePath().normalize();
        Path receiptPath = tempDir.resolve("codegraph-receipt.json");
        try (RulCodegraphStdioClient client = RulCodegraphStdioClient.start(binary, Duration.ofSeconds(20))) {
            Map<String, Object> receipt = client.scanAndWriteReceipt(
                    "spring-ai",
                    "jvm-java",
                    srcDir,
                    "ToolCallingAdvisor SystemMessage StreamAdvisor",
                    "ToolCallingAdvisor",
                    50,
                    2,
                    receiptPath
            );
            assertTrue(MiniJson.asBoolean(receipt.get("passed"), false), "Receipt failed: " + receipt);
            assertEquals("1.0", receipt.get("schema_version"));
            assertEquals("spring-ai", receipt.get("project"));
            assertTrue(MiniJson.asInt(receipt.get("ingested_nodes"), 0) > 0);
            assertTrue(MiniJson.asInt(receipt.get("codegraph_calls"), 0) >= 2);
            assertTrue(Files.exists(receiptPath));
        }
    }

    @Test
    void deepSeekFlashClientSendsExactWirePayloadAndFallbackChain() throws Exception {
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
            String model = MiniJson.asString(parsed.get("model"), "");
            requestedModels.add(model);
            if ("deepseek-flash".equals(model)) {
                byte[] err = "{\"error\":\"cold\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, err.length);
                try (var os = exchange.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            byte[] ok = "{\"choices\":[{\"message\":{\"content\":\"meta-spring-ai-ok\"}}]}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            try (var os = exchange.getResponseBody()) {
                os.write(ok);
            }
        });
        server.start();
        try {
            String dummyAliasValue = "meta-alias" + "-unit-value";
            Map<String, String> env = Map.of(
                    "DEEPSEEK_API_KEY", dummyAliasValue,
                    "OSM_DEEPSEEK_MODELS", "deepseek-flash,deepseek-reasoner",
                    "OSM_DEEPSEEK_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"
            );
            Map<String, Object> info = DeepSeekFlashLlmClient.readiness(env);
            assertEquals("deepseek", info.get("provider"));
            assertEquals("deepseek-flash", info.get("default_model"));
            assertEquals(262_144, info.get("max_output_tokens"));
            assertEquals(true, info.get("omit_json_object_response_format"));
            assertEquals("DEEPSEEK_API_KEY", info.get("api_key_source"));
            assertFalse(MiniJson.stringify(info).contains(dummyAliasValue));

            DeepSeekFlashLlmClient client = DeepSeekFlashLlmClient.fromEnv(env, Duration.ofSeconds(5));
            var result = client.complete("sys prompt", "audit #7661");
            assertEquals("deepseek-reasoner", result.model());
            assertEquals("meta-spring-ai-ok", result.content());
            assertEquals(2, result.attempts());
            assertEquals(java.util.List.of("deepseek-flash", "deepseek-reasoner"), requestedModels);
            assertEquals("Bearer " + dummyAliasValue, lastAuth.get());
            assertTrue(lastBody.get().contains("\"max_tokens\":262144"), lastBody.get());
            assertFalse(lastBody.get().contains("\"response_format\""), "response_format must be omitted");
        } finally {
            server.stop(0);
        }
    }
}
