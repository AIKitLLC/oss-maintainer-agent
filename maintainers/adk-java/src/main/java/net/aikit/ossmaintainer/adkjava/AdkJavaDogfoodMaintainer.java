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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Self-dogfooding ADK Java maintainer modeling the {@code LlmAgent}/{@code InMemoryRunner}
 * execution loop with dynamic reflection binding to the real {@code AIKitLLC/adk-java} fork JARs
 * when {@code -Pdogfood-fork} is active.
 *
 * <p>Enforces:
 * <ul>
 *   <li>{@code GATE-CUSTOM-ADK-SESSION-EVENT-SYMMETRY} ({@code PROB-ALL-PERSISTENCE-ASYMMETRY}):
 *       session metadata, state map, invocation IDs, and event ordering survive serialize/restore.</li>
 *   <li>{@code GATE-CUSTOM-ADK-LICENSE-HEADER}: all Java sources carry an Apache-2.0 header.</li>
 *   <li>Drift detection -&gt; rebuild -&gt; re-run -&gt; fail-closed rollback state machine.</li>
 * </ul>
 */
public final class AdkJavaDogfoodMaintainer {

    public static final String FORK_LLM_AGENT_CLASS = "com.google.adk.agents.LlmAgent";
    public static final String FORK_RUNNER_CLASS = "com.google.adk.runner.InMemoryRunner";

    public record AdkEvent(
            String eventId,
            String invocationId,
            String author,
            String content,
            long timestampEpochMs
    ) {}

    public record AdkSession(
            String sessionId,
            String appName,
            String userId,
            Map<String, Object> state,
            List<AdkEvent> events,
            long lastUpdateEpochMs
    ) {
        public AdkSession {
            state = new LinkedHashMap<>(state);
            events = List.copyOf(events);
        }

        public String serialize() {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("session_id", sessionId);
            root.put("app_name", appName);
            root.put("user_id", userId);
            root.put("state", state);
            root.put("last_update_epoch_ms", lastUpdateEpochMs);
            List<Map<String, Object>> eventMaps = new ArrayList<>();
            for (AdkEvent e : events) {
                Map<String, Object> em = new LinkedHashMap<>();
                em.put("event_id", e.eventId());
                em.put("invocation_id", e.invocationId());
                em.put("author", e.author());
                em.put("content", e.content());
                em.put("timestamp_epoch_ms", e.timestampEpochMs());
                eventMaps.add(em);
            }
            root.put("events", eventMaps);
            return MiniJson.stringify(root);
        }

        public static AdkSession deserialize(String json) {
            Map<String, Object> root = MiniJson.parseObject(json);
            List<AdkEvent> events = new ArrayList<>();
            for (Object item : MiniJson.asList(root.get("events"))) {
                Map<String, Object> em = MiniJson.asObject(item);
                events.add(new AdkEvent(
                        MiniJson.asString(em.get("event_id"), ""),
                        MiniJson.asString(em.get("invocation_id"), ""),
                        MiniJson.asString(em.get("author"), ""),
                        MiniJson.asString(em.get("content"), ""),
                        ((Number) em.getOrDefault("timestamp_epoch_ms", 0L)).longValue()
                ));
            }
            return new AdkSession(
                    MiniJson.asString(root.get("session_id"), ""),
                    MiniJson.asString(root.get("app_name"), ""),
                    MiniJson.asString(root.get("user_id"), ""),
                    new LinkedHashMap<>(MiniJson.asObject(root.get("state"))),
                    events,
                    ((Number) root.getOrDefault("last_update_epoch_ms", 0L)).longValue()
            );
        }
    }

    public record ForkBridgeStatus(
            boolean llmAgentLinked,
            boolean runnerLinked,
            String llmAgentClass,
            String runnerClass
    ) {}

    public record GateOutcome(String gateId, boolean passed, String detail) {}

    public record RebuildResult(
            int generationBefore,
            int generationAfter,
            boolean rebuilt,
            boolean rerunPassed,
            boolean rolledBack,
            String status,
            String driftReason,
            String activeSha
    ) {}

    @FunctionalInterface
    public interface RuntimeStep {
        boolean run(int generation) throws IOException;
    }

    public ForkBridgeStatus inspectForkBridge() {
        return new ForkBridgeStatus(
                tryLoad(FORK_LLM_AGENT_CLASS).isPresent(),
                tryLoad(FORK_RUNNER_CLASS).isPresent(),
                FORK_LLM_AGENT_CLASS,
                FORK_RUNNER_CLASS
        );
    }

    private static Optional<Class<?>> tryLoad(String name) {
        try {
            return Optional.of(Class.forName(name));
        } catch (ClassNotFoundException ignored) {
            return Optional.empty();
        }
    }

    public GateOutcome verifySessionEventSymmetry(AdkSession original) {
        String encoded = original.serialize();
        AdkSession restored = AdkSession.deserialize(encoded);
        boolean ok = original.sessionId().equals(restored.sessionId())
                && original.appName().equals(restored.appName())
                && original.userId().equals(restored.userId())
                && original.lastUpdateEpochMs() == restored.lastUpdateEpochMs()
                && original.state().equals(restored.state())
                && original.events().equals(restored.events())
                && encoded.equals(restored.serialize());
        return new GateOutcome(
                "GATE-CUSTOM-ADK-SESSION-EVENT-SYMMETRY",
                ok,
                ok ? "Symmetric round-trip for " + original.events().size() + " events and "
                        + original.state().size() + " state keys"
                        : "Session/event asymmetry detected after deserialize"
        );
    }

    public GateOutcome verifyApacheLicenseHeaders(Path sourceRoot) throws IOException {
        if (!Files.isDirectory(sourceRoot)) {
            return new GateOutcome("GATE-CUSTOM-ADK-LICENSE-HEADER", false,
                    "Source root missing: " + sourceRoot);
        }
        List<String> offending = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(sourceRoot)) {
            List<Path> javaFiles = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.toString().contains("/target/"))
                    .sorted()
                    .toList();
            for (Path file : javaFiles) {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                String head = content.substring(0, Math.min(content.length(), 800));
                if (!head.contains("Apache License, Version 2.0")) {
                    offending.add(sourceRoot.relativize(file).toString());
                }
            }
        }
        boolean ok = offending.isEmpty();
        return new GateOutcome(
                "GATE-CUSTOM-ADK-LICENSE-HEADER",
                ok,
                ok ? "All Java sources under " + sourceRoot.getFileName() + " carry Apache-2.0 headers"
                        : "Missing Apache-2.0 header in: " + String.join(", ", offending)
        );
    }

    public static String computeTreeHash(Path rootDir) throws IOException {
        if (!Files.exists(rootDir)) {
            return "missing";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (Stream<Path> walk = Files.walk(rootDir)) {
                List<Path> files = walk
                        .filter(Files::isRegularFile)
                        .filter(p -> !p.toString().contains("/target/") && !p.toString().contains("/.git/"))
                        .sorted(Comparator.comparing(p -> rootDir.relativize(p).toString()))
                        .toList();
                for (Path file : files) {
                    md.update(rootDir.relativize(file).toString().getBytes(StandardCharsets.UTF_8));
                    md.update((byte) 0);
                    md.update(Files.readAllBytes(file));
                    md.update((byte) 0);
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static RebuildResult runDriftRebuildAndRerun(
            Path manifestPath,
            String liveSha,
            Path watchedDir,
            boolean rollbackOnFailure,
            RuntimeStep buildStep,
            RuntimeStep selfcheckStep
    ) throws IOException {
        Map<String, Object> manifest = Files.exists(manifestPath)
                ? new LinkedHashMap<>(MiniJson.parseObject(Files.readString(manifestPath, StandardCharsets.UTF_8)))
                : defaultManifest();

        int genBefore = MiniJson.asInt(manifest.get("generation"), 0);
        int lkgGen = MiniJson.asInt(manifest.get("last_known_good_generation"), 0);
        Object lkgSha = manifest.get("last_known_good_sha");
        String installedSha = MiniJson.asString(manifest.get("installed_fork_sha"), "");
        String installedHash = MiniJson.asString(manifest.get("installed_source_hash"), "");
        String liveHash = computeTreeHash(watchedDir);

        String driftReason;
        if (genBefore == 0 || installedSha.isBlank()) {
            driftReason = "UNBUILT_GENERATION_0";
        } else if (!liveSha.equals(installedSha)) {
            driftReason = "FORK_HEAD_ADVANCED";
        } else if (!liveHash.equals(installedHash)) {
            driftReason = "WORKING_TREE_PATCHED";
        } else {
            driftReason = "UP_TO_DATE";
        }

        if ("UP_TO_DATE".equals(driftReason)) {
            boolean ok = selfcheckStep.run(genBefore);
            return new RebuildResult(genBefore, genBefore, false, ok, false,
                    ok ? "ready" : "failed", driftReason, liveSha);
        }

        int nextGen = genBefore + 1;
        boolean built = buildStep.run(nextGen);
        boolean ok = built && selfcheckStep.run(nextGen);
        if (!ok) {
            boolean rolledBack = rollbackOnFailure && lkgGen > 0 && lkgSha != null;
            manifest.put("status", rolledBack ? "rolled-back" : "failed");
            manifest.put("last_built_at", Instant.now().toString());
            if (rolledBack) {
                manifest.put("generation", lkgGen);
                manifest.put("installed_fork_sha", lkgSha);
            }
            writeManifest(manifestPath, manifest);
            return new RebuildResult(genBefore, rolledBack ? lkgGen : nextGen, built, false, rolledBack,
                    rolledBack ? "rolled-back" : "failed", driftReason,
                    rolledBack ? String.valueOf(lkgSha) : liveSha);
        }

        manifest.put("generation", nextGen);
        manifest.put("installed_fork_sha", liveSha);
        manifest.put("installed_source_hash", liveHash);
        manifest.put("last_built_at", Instant.now().toString());
        manifest.put("status", "ready");
        manifest.put("last_known_good_sha", liveSha);
        manifest.put("last_known_good_generation", nextGen);
        writeManifest(manifestPath, manifest);
        return new RebuildResult(genBefore, nextGen, true, true, false, "ready", driftReason, liveSha);
    }

    private static Map<String, Object> defaultManifest() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schema_version", "1.0");
        m.put("project", "adk-java");
        m.put("runtime_name", "google-adk");
        m.put("generation", 0);
        m.put("installed_fork_sha", null);
        m.put("installed_source_hash", null);
        m.put("upstream_head_sha", null);
        m.put("last_built_at", null);
        m.put("status", "unbuilt");
        m.put("last_known_good_sha", null);
        m.put("last_known_good_generation", 0);
        return m;
    }

    private static void writeManifest(Path path, Map<String, Object> manifest) throws IOException {
        Path parent = path.toAbsolutePath().normalize().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(path, MiniJson.prettyPrint(manifest), StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws Exception {
        AdkJavaDogfoodMaintainer maintainer = new AdkJavaDogfoodMaintainer();
        if (args.length == 0 || "--selfcheck".equals(args[0])) {
            Path srcDir = Path.of("maintainers/adk-java/src/main/java");
            if (!Files.isDirectory(srcDir)) {
                srcDir = Path.of("src/main/java");
            }
            AdkSession sample = new AdkSession(
                    "sess-adk-1", "adk-java-maintainer", "tuannx",
                    Map.of("generation", 1L, "project", "adk-java"),
                    List.of(new AdkEvent("ev-1", "inv-1", "LlmAgent", "Turn-1 blast radius", 1700000000000L)),
                    1700000000000L
            );
            GateOutcome g1 = maintainer.verifySessionEventSymmetry(sample);
            GateOutcome g2 = maintainer.verifyApacheLicenseHeaders(srcDir);
            ForkBridgeStatus bridge = maintainer.inspectForkBridge();
            System.out.print(MiniJson.prettyPrint(Map.of(
                    "project", "adk-java",
                    "tools", AdkCodegraphMcpToolset.declaredToolNames(),
                    "fork_llm_agent_linked", bridge.llmAgentLinked(),
                    "fork_runner_linked", bridge.runnerLinked(),
                    "llm_provider", DeepSeekFlashLlmClient.readiness(System.getenv()),
                    "gates", List.of(
                            Map.of("id", g1.gateId(), "passed", g1.passed(), "detail", g1.detail()),
                            Map.of("id", g2.gateId(), "passed", g2.passed(), "detail", g2.detail())
                    )
            )));
            if (!g1.passed() || !g2.passed()) {
                System.exit(1);
            }
            return;
        }
        if ("--codegraph-scan".equals(args[0]) && args.length >= 2) {
            Path scanDir = Path.of(args[1]);
            Path receiptPath = null;
            for (int i = 2; i + 1 < args.length; i++) {
                if ("--receipt".equals(args[i])) {
                    receiptPath = Path.of(args[i + 1]);
                }
            }
            try (AdkCodegraphMcpToolset toolset = AdkCodegraphMcpToolset.start(
                    AdkCodegraphMcpToolset.defaultBinaryPath(), Duration.ofSeconds(20))) {
                toolset.ingestJvmDirectory(scanDir);
                Map<String, Object> blast = toolset.invokeTool(
                        AdkCodegraphMcpToolset.TOOL_BLAST_RADIUS,
                        Map.of("query_text", "LlmAgent InMemoryRunner Session Event", "k", 5, "hops", 2));
                int affected = MiniJson.asInt(blast.get("node_count"), MiniJson.asList(blast.get("seeds")).size());
                toolset.invokeTool(
                        AdkCodegraphMcpToolset.TOOL_LOOKUP,
                        Map.of("name", "AdkJavaDogfoodMaintainer", "exact", false));
                Map<String, Object> receipt = toolset.emitReceipt("adk-java", "jvm-java", affected, 40, 2, receiptPath);
                System.out.print(MiniJson.prettyPrint(receipt));
                if (!MiniJson.asBoolean(receipt.get("passed"), false)) {
                    System.exit(1);
                }
            }
            return;
        }
        System.err.println("Usage: AdkJavaDogfoodMaintainer --selfcheck | --codegraph-scan <dir> [--receipt <path>]");
        System.exit(2);
    }
}
