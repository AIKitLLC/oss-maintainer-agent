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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * CLI runner for the standalone {@code spring-ai} dogfood maintainer.
 * Supports {@code --selfcheck}, {@code --codegraph-scan <dir> [--receipt <path>]}, and
 * {@code --detect-and-rebuild --manifest <path> --watched <dir> [--fork-sha <sha>]}.
 */
public final class SpringAiSelfRebuildRunner {

    public record DriftCheck(boolean drifted, String reason, String liveSha, String liveTreeHash) {}

    public record RebuildResult(
            int generationBefore,
            int generationAfter,
            boolean rebuilt,
            boolean rerunPassed,
            boolean rolledBack,
            String status,
            String driftReason,
            String activeSha,
            String activeTreeHash
    ) {}

    @FunctionalInterface
    public interface RuntimeAction {
        boolean run(int nextGeneration) throws IOException;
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

    public static DriftCheck detectDrift(Map<String, Object> manifest, String liveSha, String liveTreeHash) {
        int gen = MiniJson.asInt(manifest.get("generation"), 0);
        String installedSha = MiniJson.asString(manifest.get("installed_fork_sha"), "");
        String installedHash = MiniJson.asString(manifest.get("installed_source_hash"), "");
        if (gen == 0 || installedSha.isBlank()) {
            return new DriftCheck(true, "UNBUILT_GENERATION_0", liveSha, liveTreeHash);
        }
        if (!liveSha.equals(installedSha)) {
            return new DriftCheck(true, "FORK_HEAD_ADVANCED", liveSha, liveTreeHash);
        }
        if (!liveTreeHash.equals(installedHash)) {
            return new DriftCheck(true, "WORKING_TREE_PATCHED", liveSha, liveTreeHash);
        }
        return new DriftCheck(false, "UP_TO_DATE", liveSha, liveTreeHash);
    }

    public static RebuildResult runDriftRebuildAndRerun(
            Path manifestPath,
            String liveSha,
            Path watchedDir,
            boolean rollbackOnFailure,
            RuntimeAction buildAction,
            RuntimeAction selfcheckAction
    ) throws IOException {
        Map<String, Object> manifest = Files.exists(manifestPath)
                ? new LinkedHashMap<>(MiniJson.parseObject(Files.readString(manifestPath, StandardCharsets.UTF_8)))
                : defaultManifest();

        int genBefore = MiniJson.asInt(manifest.get("generation"), 0);
        int lkgGen = MiniJson.asInt(manifest.get("last_known_good_generation"), 0);
        Object lkgSha = manifest.get("last_known_good_sha");
        String liveHash = computeTreeHash(watchedDir);
        DriftCheck drift = detectDrift(manifest, liveSha, liveHash);

        if (!drift.drifted()) {
            boolean rerunOk = selfcheckAction.run(genBefore);
            return new RebuildResult(
                    genBefore, genBefore, false, rerunOk, false,
                    rerunOk ? "ready" : "failed", drift.reason(), liveSha, liveHash
            );
        }

        int nextGen = genBefore + 1;
        boolean built = buildAction.run(nextGen);
        boolean rerunOk = built && selfcheckAction.run(nextGen);

        if (!rerunOk) {
            boolean rolledBack = rollbackOnFailure && lkgGen > 0 && lkgSha != null;
            manifest.put("status", rolledBack ? "rolled-back" : "failed");
            manifest.put("last_built_at", Instant.now().toString());
            if (rolledBack) {
                manifest.put("generation", lkgGen);
                manifest.put("installed_fork_sha", lkgSha);
            }
            writeManifest(manifestPath, manifest);
            return new RebuildResult(
                    genBefore, rolledBack ? lkgGen : nextGen, built, false, rolledBack,
                    rolledBack ? "rolled-back" : "failed", drift.reason(),
                    rolledBack ? String.valueOf(lkgSha) : liveSha, liveHash
            );
        }

        manifest.put("generation", nextGen);
        manifest.put("installed_fork_sha", liveSha);
        manifest.put("installed_source_hash", liveHash);
        manifest.put("last_built_at", Instant.now().toString());
        manifest.put("status", "ready");
        manifest.put("last_known_good_sha", liveSha);
        manifest.put("last_known_good_generation", nextGen);
        writeManifest(manifestPath, manifest);

        return new RebuildResult(
                genBefore, nextGen, true, true, false, "ready", drift.reason(), liveSha, liveHash
        );
    }

    private static Map<String, Object> defaultManifest() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schema_version", "1.0");
        m.put("project", "spring-ai");
        m.put("runtime_name", "spring-ai-client-chat");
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
        if (args.length == 0 || "--selfcheck".equals(args[0])) {
            SpringAiAdvisorDogfoodHarness harness = new SpringAiAdvisorDogfoodHarness();
            var forkStatus = harness.inspectLinkedForkClass();
            var g1 = harness.verifyMultiSystemMessageGate(new SpringAiAdvisorDogfoodHarness.ToolCallingAdvisorModel(true));
            var g2 = harness.verifyEmptyStreamContextGate(new SpringAiAdvisorDogfoodHarness.SessionMemoryStreamAdvisorModel(true));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("project", "spring-ai");
            out.put("fork_linked", forkStatus.linked());
            out.put("fork_class", forkStatus.advisorClassName());
            out.put("llm_provider", DeepSeekFlashLlmClient.readiness(System.getenv()));
            out.put("gates", List.of(
                    Map.of("id", g1.gateId(), "passed", g1.passed(), "detail", g1.detail()),
                    Map.of("id", g2.gateId(), "passed", g2.passed(), "detail", g2.detail())
            ));
            System.out.print(MiniJson.prettyPrint(out));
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
            try (RulCodegraphStdioClient client = RulCodegraphStdioClient.start(
                    RulCodegraphStdioClient.defaultBinaryPath(), Duration.ofSeconds(20))) {
                Map<String, Object> receipt = client.scanAndWriteReceipt(
                        "spring-ai",
                        "jvm-java",
                        scanDir,
                        "ToolCallingAdvisor SystemMessage StreamAdvisor",
                        "ToolCallingAdvisor",
                        40,
                        2,
                        receiptPath
                );
                System.out.print(MiniJson.prettyPrint(receipt));
                if (!MiniJson.asBoolean(receipt.get("passed"), false)) {
                    System.exit(1);
                }
            }
            return;
        }
        if ("--detect-and-rebuild".equals(args[0])) {
            Path manifest = Path.of("triage-state/spring-ai/runtime-manifest.json");
            Path watched = Path.of("maintainers/spring-ai/src/main/java");
            String forkSha = "local-dev";
            for (int i = 1; i + 1 < args.length; i++) {
                switch (args[i]) {
                    case "--manifest" -> manifest = Path.of(args[i + 1]);
                    case "--watched" -> watched = Path.of(args[i + 1]);
                    case "--fork-sha" -> forkSha = args[i + 1];
                    default -> {
                    }
                }
            }
            SpringAiAdvisorDogfoodHarness harness = new SpringAiAdvisorDogfoodHarness();
            RebuildResult res = runDriftRebuildAndRerun(
                    manifest,
                    forkSha,
                    watched,
                    true,
                    gen -> true,
                    gen -> harness.verifyMultiSystemMessageGate(new SpringAiAdvisorDogfoodHarness.ToolCallingAdvisorModel(true)).passed()
                            && harness.verifyEmptyStreamContextGate(new SpringAiAdvisorDogfoodHarness.SessionMemoryStreamAdvisorModel(true)).passed()
            );
            System.out.println(MiniJson.prettyPrint(Map.of(
                    "generation_before", res.generationBefore(),
                    "generation_after", res.generationAfter(),
                    "rebuilt", res.rebuilt(),
                    "rerun_passed", res.rerunPassed(),
                    "rolled_back", res.rolledBack(),
                    "status", res.status(),
                    "drift_reason", res.driftReason()
            )));
            if (!res.rerunPassed()) {
                System.exit(1);
            }
            return;
        }
        System.err.println("Usage: SpringAiSelfRebuildRunner --selfcheck | --codegraph-scan <dir> [--receipt <path>] | --detect-and-rebuild [--manifest <path>] [--watched <dir>] [--fork-sha <sha>]");
        System.exit(2);
    }
}
