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

import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { test } from "node:test";
import {
  META_DEFAULT_BASE_URL,
  DEEPSEEK_DEFAULT_MODEL,
  DEEPSEEK_MAX_OUTPUT_TOKENS,
  DeepSeekFlashClient,
  RulCodegraphClient,
  detectRuntimeDrift,
  extractTsCodeGraph,
  loadRuntimeManifest,
  resolveDeepSeekFlashConfig,
  resolveRuliteBinaryPath,
  runSelfRebuildLoop,
  scrubEnvironment,
  stripCommentsPreservingLines,
  summarizeDeepSeekFlashReadiness,
} from "../src/index.ts";

function makeTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test("stripCommentsPreservingLines preserves line count and ignores commented imports", () => {
  const input = [
    "// import { Ghost } from './ghost.ts';",
    "/* export * from './dead.ts';",
    "   still comment */",
    "export const live = 'https://example.com//not-comment';",
  ].join("\n");
  const stripped = stripCommentsPreservingLines(input);
  assert.equal(stripped.split("\n").length, input.split("\n").length);
  assert.equal(stripped.includes("Ghost"), false);
  assert.equal(stripped.includes("dead.ts"), false);
  assert.equal(stripped.includes("https://example.com//not-comment"), true);
});

test("scrubEnvironment removes secret env vars and preserves safe vars", () => {
  const clean = scrubEnvironment({
    PATH: "/usr/bin",
    HOME: "/home/test",
    GITHUB_TOKEN: "ghp_secret",
    OPENAI_API_KEY: "sk-secret",
    APP_SECRET: "xyz",
    DB_PASSWORD: "pw",
    DATABASE_URL: "postgres://u:p@h/db",
    SAFE_MODE: "1",
  });
  assert.equal(clean.PATH, "/usr/bin");
  assert.equal(clean.HOME, "/home/test");
  assert.equal(clean.SAFE_MODE, "1");
  assert.equal("GITHUB_TOKEN" in clean, false);
  assert.equal("OPENAI_API_KEY" in clean, false);
  assert.equal("APP_SECRET" in clean, false);
  assert.equal("DB_PASSWORD" in clean, false);
  assert.equal("DATABASE_URL" in clean, false);
});

test("extractTsCodeGraph detects barrel cycles and dead exports", () => {
  const dir = makeTempDir("ts-cg-cycle-");
  try {
    fs.mkdirSync(path.join(dir, "src"), { recursive: true });
    fs.writeFileSync(
      path.join(dir, "src/index.ts"),
      "export { helperA } from './a.ts';\nexport { helperB } from './b.ts';\n",
    );
    fs.writeFileSync(
      path.join(dir, "src/a.ts"),
      "import { helperB } from './index.ts';\nexport function helperA() { return helperB; }\nexport function unusedExport() { return 42; }\n",
    );
    fs.writeFileSync(
      path.join(dir, "src/b.ts"),
      "export const helperB = 7;\n",
    );

    const graph = extractTsCodeGraph(dir);
    assert.equal(graph.files.length, 3);
    assert.ok(graph.barrelCycles.length >= 1, "expected barrel cycle via src/index.ts <-> src/a.ts");
    assert.ok(graph.barrelCycles[0].involvesBarrel);
    assert.ok(
      graph.deadExports.some((d) => d.name === "unusedExport"),
      "expected unusedExport to be flagged as dead export",
    );
    assert.equal(
      graph.deadExports.some((d) => d.name === "helperA"),
      false,
    );
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("self-rebuild loop handles UNBUILT -> UP_TO_DATE -> PATCHED -> gen N+1 -> rollback", () => {
  const dir = makeTempDir("ts-rebuild-");
  const forkDir = path.join(dir, "fork");
  const manifestPath = path.join(dir, "runtime-manifest.json");
  try {
    fs.mkdirSync(path.join(forkDir, "src"), { recursive: true });
    fs.writeFileSync(path.join(forkDir, "src/agent.ts"), "export const v = 1;\n");

    const initManifest = loadRuntimeManifest(manifestPath, "demo-ts", "demo-runtime");
    const drift0 = detectRuntimeDrift(forkDir, ["src"], initManifest);
    assert.equal(drift0.drifted, true);
    assert.equal(drift0.reason, "UNBUILT_GENERATION_0");

    // Generation 1 build passes
    const commands: string[] = [];
    const rep1 = runSelfRebuildLoop({
      project: "demo-ts",
      runtimeName: "demo-runtime",
      forkDir,
      manifestPath,
      watchedPaths: ["src"],
      buildForkRuntimeCmd: "build-fork",
      linkRuntimeCmd: "link-rt",
      buildMaintainerCmd: "build-maint",
      runner: (cmd) => {
        commands.push(cmd);
        return { exitCode: 0, stdout: "ok", stderr: "" };
      },
      verifyGates: () => ({ passed: true, failedGates: [] }),
    });
    assert.equal(rep1.rebuilt, true);
    assert.equal(rep1.rerunPassed, true);
    assert.equal(rep1.generationBefore, 0);
    assert.equal(rep1.generationAfter, 1);
    assert.equal(rep1.status, "ready");
    assert.deepEqual(commands, ["build-fork", "link-rt", "build-maint"]);

    // Subsequent run without changes is UP_TO_DATE
    const drift1 = detectRuntimeDrift(forkDir, ["src"], rep1.manifest);
    assert.equal(drift1.drifted, false);
    assert.equal(drift1.reason, "UP_TO_DATE");

    // Modify source during verifyGates -> triggers automatic gen 2 rebuild & rerun!
    let runIdx = 0;
    fs.writeFileSync(path.join(forkDir, "src/agent.ts"), "export const v = 2;\n");
    const rep2 = runSelfRebuildLoop({
      project: "demo-ts",
      runtimeName: "demo-runtime",
      forkDir,
      manifestPath,
      watchedPaths: ["src"],
      buildForkRuntimeCmd: "build-fork",
      runner: () => ({ exitCode: 0, stdout: "ok", stderr: "" }),
      verifyGates: () => {
        runIdx += 1;
        if (runIdx === 1) {
          fs.writeFileSync(path.join(forkDir, "src/agent.ts"), "export const v = 3;\n");
          return { passed: true, failedGates: [], modifiedForkTree: true };
        }
        return { passed: true, failedGates: [] };
      },
      maxGenerations: 3,
    });
    assert.equal(rep2.generationBefore, 1);
    assert.equal(rep2.generationAfter, 3);
    assert.equal(rep2.rerunPassed, true);
    assert.equal(rep2.steps.length, 2);

    // Broken patch -> rolls back cleanly to last_known_good_generation (3)
    fs.writeFileSync(path.join(forkDir, "src/agent.ts"), "export const broken = true;\n");
    const rep3 = runSelfRebuildLoop({
      project: "demo-ts",
      runtimeName: "demo-runtime",
      forkDir,
      manifestPath,
      watchedPaths: ["src"],
      buildForkRuntimeCmd: "build-fork",
      runner: () => ({ exitCode: 0, stdout: "ok", stderr: "" }),
      verifyGates: () => ({ passed: false, failedGates: ["GATE-DOGFOOD-SELFHOST"] }),
      rollbackOnGateFailure: true,
    });
    assert.equal(rep3.rerunPassed, false);
    assert.equal(rep3.rolledBack, true);
    assert.equal(rep3.status, "rolled-back");
    assert.equal(rep3.generationAfter, 3);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("live rulite-mcp client ingests TS via native lang='ts', runs blast radius & lookup, emits receipt", async (t) => {
  const bin = resolveRuliteBinaryPath();
  if (!bin) {
    t.skip("rulite-mcp binary not found");
    return;
  }

  const dir = makeTempDir("ts-cg-live-");
  try {
    fs.mkdirSync(path.join(dir, "src"), { recursive: true });
    fs.writeFileSync(
      path.join(dir, "src/state.ts"),
      "export interface AgentState { count: number; }\nexport function hydrateState(s: AgentState): AgentState { return { ...s }; }\n",
    );
    fs.writeFileSync(
      path.join(dir, "src/runner.ts"),
      "import { hydrateState } from './state.ts';\nimport type { AgentState } from './state.ts';\nexport function runTurn(s: AgentState): AgentState { return hydrateState({ count: s.count + 1 }); }\n",
    );

    const client = await RulCodegraphClient.start({ binaryPath: bin, timeoutMs: 15_000 });
    try {
      const desc = await client.describe();
      assert.ok(desc.build && typeof desc.build === "object", "describe should return build metadata");

      const catalog = await client.searchCatalog("graph", 32);
      assert.ok(catalog);

      const ingest = await client.ingestTypeScriptRepo(dir);
      assert.equal(ingest.backend, "native-graph", "expected native oxc-AST graph_ingest with lang='ts'");
      assert.ok(ingest.ingestedNodes > 0, `expected >0 nodes, got ${ingest.ingestedNodes}`);

      const hits = await client.lookupSymbols("runTurn", false);
      assert.ok(hits.length >= 1, `expected lookup hit for runTurn, got ${JSON.stringify(hits)}`);

      const br = await client.blastRadius("hydrateState runTurn", 5, 2);
      assert.ok(br.affectedNodeCount >= 1, "expected blast radius affectedNodeCount >= 1");

      const receipt = client.buildReceipt({
        project: "shared-ts-smoke",
        maxBlastRadiusNodes: 50,
        minCodegraphCalls: 2,
      });
      assert.equal(receipt.schema_version, "1.0");
      assert.equal(receipt.language, "typescript");
      assert.equal(receipt.passed, true);
      assert.ok(receipt.codegraph_calls >= 3);
      assert.ok(receipt.blast_radius_calls >= 1);
      assert.ok(receipt.lookup_calls >= 1);
      assert.ok(receipt.mcp_binary_version.includes("rulite-mcp") || receipt.mcp_binary_version.length > 0);
    } finally {
      await client.close();
    }
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("resolveDeepSeekFlashConfig defaults to deepseek-flash on api.deepseek.com and honors DEEPSEEK_API_KEY alias", () => {
  const aliasVal = ["meta", "alias", "unit"].join("-");
  const cfg = resolveDeepSeekFlashConfig({ DEEPSEEK_API_KEY: aliasVal });
  assert.equal(cfg.provider, "deepseek");
  assert.equal(cfg.baseUrl, META_DEFAULT_BASE_URL);
  assert.equal(cfg.defaultModel, DEEPSEEK_DEFAULT_MODEL);
  assert.deepEqual(cfg.modelChain, ["deepseek-flash"]);
  assert.equal(cfg.keyEnvSource, "DEEPSEEK_API_KEY");
  assert.equal(cfg.maxOutputTokens, DEEPSEEK_MAX_OUTPUT_TOKENS);
  assert.equal(cfg.omitJsonObjectResponseFormat, true);

  const summary = summarizeDeepSeekFlashReadiness({ DEEPSEEK_API_KEY: aliasVal });
  assert.equal(summary.key_configured, true);
  assert.equal(summary.key_env_source, "DEEPSEEK_API_KEY");
  assert.equal(JSON.stringify(summary).includes(aliasVal), false);
});

test("DeepSeekFlashClient sends max_tokens 262144, omits response_format, and falls back across OSM_DEEPSEEK_MODELS", async () => {
  const received: Array<{ auth: string; body: Record<string, unknown> }> = [];
  const server = http.createServer((req, res) => {
    const chunks: Buffer[] = [];
    req.on("data", (chunk: Buffer) => chunks.push(chunk));
    req.on("end", () => {
      const raw = Buffer.concat(chunks).toString("utf8");
      const parsed = JSON.parse(raw) as Record<string, unknown>;
      received.push({
        auth: String(req.headers.authorization ?? ""),
        body: parsed,
      });
      if (parsed.model === "deepseek-flash") {
        res.writeHead(503, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ error: "transient" }));
        return;
      }
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(
        JSON.stringify({
          choices: [{ message: { content: JSON.stringify({ ok: true }) } }],
        }),
      );
    });
  });

  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  try {
    const addr = server.address();
    assert.ok(addr && typeof addr === "object");
    const mockKey = ["meta", "unit", "placeholder"].join("-");
    const client = DeepSeekFlashClient.fromEnv({
      DEEPSEEK_API_KEY: mockKey,
      OSM_DEEPSEEK_BASE_URL: `http://127.0.0.1:${addr.port}/v1`,
      OSM_DEEPSEEK_MODELS: "deepseek-flash,deepseek-reasoner",
    });
    const out = await client.complete({ system: "sys", user: "usr" });
    assert.equal(out.model, "deepseek-reasoner");
    assert.equal(out.attempts, 2);
    assert.equal(out.text, JSON.stringify({ ok: true }));
    assert.equal(received.length, 2);
    assert.equal(received[0].auth, `Bearer ${mockKey}`);
    assert.equal(received[0].body.model, "deepseek-flash");
    assert.equal(received[0].body.max_tokens, 262_144);
    assert.equal("response_format" in received[0].body, false);
    assert.equal(received[1].body.model, "deepseek-reasoner");
    assert.equal("response_format" in received[1].body, false);
  } finally {
    await new Promise<void>((resolve) => server.close(() => resolve()));
  }
});
