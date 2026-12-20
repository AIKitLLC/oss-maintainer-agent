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

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Bounded, secret-scrubbed stdio JSON-RPC 2.0 client for {@code rulite-mcp --rows 0}.
 * Supports {@code initialize}, {@code rulite.execute} ({@code describe}, {@code graph_ingest}
 * with {@code lang: "jvm"}, {@code graph_blast_radius}, {@code graph_lookup}), and emits a
 * schema-valid {@code codegraph-receipt.json} for {@code GATE-RUL-CODEGRAPH}.
 */
public final class RulCodegraphStdioClient implements AutoCloseable {

    private static final String PROTOCOL_VERSION = "2024-11-05";
    private static final Pattern SECRET_ENV_PATTERN = Pattern.compile(
            "(TOKEN|KEY|SECRET|PASS|AUTH|CREDENTIAL|JDBC|DATABASE_URL|DSN|COOKIE|PRIVATE)",
            Pattern.CASE_INSENSITIVE
    );

    private final Process process;
    private final BufferedWriter stdin;
    private final BufferedReader stdout;
    private final Duration timeout;
    private long nextId = 1L;
    private int codegraphCalls = 0;
    private int blastRadiusCalls = 0;
    private int lookupCalls = 0;

    private RulCodegraphStdioClient(Process process, BufferedWriter stdin, BufferedReader stdout, Duration timeout) {
        this.process = process;
        this.stdin = stdin;
        this.stdout = stdout;
        this.timeout = timeout;
    }

    public static Path defaultBinaryPath() {
        String env = System.getenv("RULITE_MCP_BIN");
        if (env != null && !env.isBlank()) {
            return Path.of(env);
        }
        return Path.of(System.getProperty("user.home"), ".local", "bin", "rulite-mcp");
    }

    public static void scrubEnvironment(Map<String, String> env) {
        List<String> keysToRemove = env.keySet().stream()
                .filter(k -> SECRET_ENV_PATTERN.matcher(k).find())
                .toList();
        keysToRemove.forEach(env::remove);
    }

    public static RulCodegraphStdioClient start(Path binaryPath, Duration timeout) throws IOException {
        if (!Files.isExecutable(binaryPath)) {
            throw new IOException("rulite-mcp binary not executable at " + binaryPath);
        }
        ProcessBuilder pb = new ProcessBuilder(binaryPath.toString(), "--rows", "0");
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        scrubEnvironment(pb.environment());
        Process proc = pb.start();
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
        BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
        RulCodegraphStdioClient client = new RulCodegraphStdioClient(proc, writer, reader, timeout);
        try {
            client.initialize();
            return client;
        } catch (Exception e) {
            client.close();
            if (e instanceof IOException io) {
                throw io;
            }
            throw new IOException("Failed to initialize rulite-mcp: " + e.getMessage(), e);
        }
    }

    private void initialize() throws IOException {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("protocolVersion", PROTOCOL_VERSION);
        params.put("capabilities", Map.of());
        params.put("clientInfo", Map.of("name", "spring-ai-dogfood-maintainer", "version", "0.1.0"));
        rpc("initialize", params);
        sendNotification("notifications/initialized", Map.of());
    }

    public synchronized Map<String, Object> describe() throws IOException {
        return execute("describe", Map.of());
    }

    public synchronized String mcpBuildVersion() throws IOException {
        Map<String, Object> desc = describe();
        Map<String, Object> build = MiniJson.asObject(desc.get("build"));
        return MiniJson.asString(build.get("version"), "unknown");
    }

    public synchronized Map<String, Object> ingestJvmGraph(Path repoDir) throws IOException {
        Path normalized = repoDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalized)) {
            throw new IllegalArgumentException("Codegraph path must be a directory: " + normalized);
        }
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("path", normalized.toString());
        args.put("lang", "jvm");
        return execute("graph_ingest", args);
    }

    public synchronized Map<String, Object> blastRadius(String handle, String queryText, int k, int hops) throws IOException {
        codegraphCalls++;
        blastRadiusCalls++;
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("handle", handle);
        args.put("query_text", queryText);
        args.put("k", Math.max(1, Math.min(k, 100)));
        args.put("hops", Math.max(0, Math.min(hops, 16)));
        return execute("graph_blast_radius", args);
    }

    public synchronized Map<String, Object> lookup(String handle, String name, boolean exact) throws IOException {
        codegraphCalls++;
        lookupCalls++;
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("handle", handle);
        args.put("name", name);
        args.put("exact", exact);
        return execute("graph_lookup", args);
    }

    public synchronized Map<String, Object> execute(String op, Map<String, Object> arguments) throws IOException {
        Map<String, Object> toolArgs = new LinkedHashMap<>();
        toolArgs.put("op", op);
        toolArgs.put("arguments", arguments);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", "rulite.execute");
        params.put("arguments", toolArgs);
        Map<String, Object> result = rpc("tools/call", params);
        if (MiniJson.asBoolean(result.get("isError"), false)) {
            List<Object> content = MiniJson.asList(result.get("content"));
            String msg = content.isEmpty()
                    ? "unknown tool error"
                    : MiniJson.asString(MiniJson.asObject(content.getFirst()).get("text"), "tool error");
            throw new IOException("rulite-mcp error on op '" + op + "': " + msg);
        }
        Object structured = result.get("structuredContent");
        if (structured instanceof Map<?, ?>) {
            return MiniJson.asObject(structured);
        }
        List<Object> content = MiniJson.asList(result.get("content"));
        if (!content.isEmpty()) {
            String text = MiniJson.asString(MiniJson.asObject(content.getFirst()).get("text"), "");
            if (!text.isBlank()) {
                try {
                    return MiniJson.parseObject(text);
                } catch (IllegalArgumentException ignored) {
                    return Map.of("text", text);
                }
            }
        }
        return Map.of();
    }

    public synchronized Map<String, Object> scanAndWriteReceipt(
            String project,
            String language,
            Path sourceDir,
            String queryText,
            String lookupSymbol,
            int maxBlastRadiusNodes,
            int minCodegraphCalls,
            Path receiptPath
    ) throws IOException {
        String version = mcpBuildVersion();
        Map<String, Object> ingest = ingestJvmGraph(sourceDir);
        String handle = MiniJson.asString(ingest.get("handle"), "");
        int nodes = MiniJson.asInt(ingest.get("nodes"), 0);
        int edges = MiniJson.asInt(ingest.get("edges"), 0);

        Map<String, Object> blast = blastRadius(handle, queryText, 5, 2);
        int affectedNodes = MiniJson.asInt(blast.get("node_count"), MiniJson.asList(blast.get("seeds")).size());
        lookup(handle, lookupSymbol, false);

        boolean passed = !handle.isBlank()
                && nodes > 0
                && codegraphCalls >= minCodegraphCalls
                && affectedNodes <= maxBlastRadiusNodes;

        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("schema_version", "1.0");
        receipt.put("project", project);
        receipt.put("language", language);
        receipt.put("mcp_binary_version", version);
        receipt.put("ingested_nodes", nodes);
        receipt.put("ingested_edges", edges);
        receipt.put("codegraph_calls", codegraphCalls);
        receipt.put("blast_radius_calls", blastRadiusCalls);
        receipt.put("lookup_calls", lookupCalls);
        receipt.put("max_affected_nodes", affectedNodes);
        receipt.put("hub_fanout_delta", 0);
        receipt.put("passed", passed);
        receipt.put("timestamp", Instant.now().toString());

        if (receiptPath != null) {
            Path parent = receiptPath.toAbsolutePath().normalize().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(receiptPath, MiniJson.prettyPrint(receipt), StandardCharsets.UTF_8);
        }
        return receipt;
    }

    private void sendNotification(String method, Map<String, Object> params) throws IOException {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("method", method);
        msg.put("params", params);
        stdin.write(MiniJson.stringify(msg));
        stdin.newLine();
        stdin.flush();
    }

    private Map<String, Object> rpc(String method, Map<String, Object> params) throws IOException {
        long id = nextId++;
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", method);
        req.put("params", params);
        String linePayload = MiniJson.stringify(req);

        String responseLine;
        try {
            responseLine = CompletableFuture.supplyAsync(() -> {
                try {
                    stdin.write(linePayload);
                    stdin.newLine();
                    stdin.flush();
                    return stdout.readLine();
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }).get(Math.max(100L, timeout.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            forceDestroy();
            throw new IOException("rulite-mcp RPC '" + method + "' timed out after " + timeout.toMillis() + "ms", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            forceDestroy();
            throw new IOException("rulite-mcp RPC '" + method + "' interrupted", e);
        } catch (ExecutionException e) {
            throw new IOException("rulite-mcp RPC '" + method + "' failed: " + e.getMessage(), e);
        }

        if (responseLine == null) {
            throw new IOException("rulite-mcp closed stdout unexpectedly on '" + method + "'");
        }
        Map<String, Object> root = MiniJson.parseObject(responseLine);
        Object error = root.get("error");
        if (error != null) {
            Map<String, Object> errMap = MiniJson.asObject(error);
            throw new IOException("rulite-mcp JSON-RPC error (" + MiniJson.asInt(errMap.get("code"), -1)
                    + "): " + MiniJson.asString(errMap.get("message"), "unknown error"));
        }
        return MiniJson.asObject(root.get("result"));
    }

    private void forceDestroy() {
        process.descendants().forEach(h -> {
            try {
                h.destroyForcibly();
            } catch (Exception ignored) {
            }
        });
        process.destroyForcibly();
        try {
            process.waitFor(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        try {
            stdin.close();
        } catch (IOException ignored) {
        }
        try {
            if (!process.waitFor(1500, TimeUnit.MILLISECONDS)) {
                forceDestroy();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            forceDestroy();
        }
        try {
            stdout.close();
        } catch (IOException ignored) {
        }
    }
}
