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
import os from "node:os";
import path from "node:path";
import { test } from "node:test";
import {
  checkBiomeKnipHygieneGate,
  checkMultipassToolLoopGate,
  executeBoundedToolLoop,
  runOpenBotRebuildCycle,
  runOpenBotSelfCheck,
} from "../src/openbot-maintainer.ts";

function makeTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test("executeBoundedToolLoop deduplicates N+1 calls and caps runaway turns", () => {
  const res = executeBoundedToolLoop(
    [
      [
        { name: "search", argsKey: "q=1" },
        { name: "search", argsKey: "q=1" },
      ],
      [
        { name: "search", argsKey: "q=1" },
        { name: "lookup", argsKey: "s=A" },
      ],
      [{ name: "lookup", argsKey: "s=B" }],
    ],
    2,
  );
  assert.equal(res.turnsExecuted, 2);
  assert.equal(res.terminatedByCap, true);
  assert.equal(res.uniqueDispatches, 2);
  assert.equal(res.dedupHits, 2);
  assert.equal(res.bounded, true);
});

test("GATE-CUSTOM-OPENBOT-MULTIPASS-TOOL-LOOP passes invariant check", () => {
  const res = checkMultipassToolLoopGate(8);
  assert.equal(res.id, "GATE-CUSTOM-OPENBOT-MULTIPASS-TOOL-LOOP");
  assert.equal(res.passed, true);
});

test("GATE-CUSTOM-OPENBOT-BIOME-KNIP flags dead exports and invalid biome.json", () => {
  const dir = makeTempDir("openbot-knip-");
  try {
    fs.writeFileSync(path.join(dir, "biome.json"), "{ invalid json");
    fs.writeFileSync(path.join(dir, "orphan.ts"), "export function deadFn() { return 1; }\n");
    const bad = checkBiomeKnipHygieneGate(dir, { maxDeadExports: 0, forkRootDir: dir });
    assert.equal(bad.id, "GATE-CUSTOM-OPENBOT-BIOME-KNIP");
    assert.equal(bad.passed, false);

    fs.writeFileSync(path.join(dir, "biome.json"), JSON.stringify({ formatter: { enabled: true } }));
    fs.writeFileSync(
      path.join(dir, "index.ts"),
      "import { deadFn } from './orphan.ts';\nexport const used = deadFn();\n",
    );
    const good = checkBiomeKnipHygieneGate(dir, { maxDeadExports: 0, forkRootDir: dir });
    assert.equal(good.passed, true, good.details);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("runOpenBotRebuildCycle rebuilds with bun run build on drift and re-runs gen N+1", () => {
  const dir = makeTempDir("openbot-rebuild-");
  const forkDir = path.join(dir, "fork");
  const manifestPath = path.join(dir, "runtime-manifest.json");
  try {
    fs.mkdirSync(path.join(forkDir, "src"), { recursive: true });
    fs.writeFileSync(path.join(forkDir, "biome.json"), JSON.stringify({ linter: { enabled: true } }));
    fs.writeFileSync(
      path.join(forkDir, "src/index.ts"),
      "import { run } from './worker.ts';\nexport const boot = run;\n",
    );
    fs.writeFileSync(path.join(forkDir, "src/worker.ts"), "export function run() { return 1; }\n");

    const cmds: string[] = [];
    const report = runOpenBotRebuildCycle({
      forkDir,
      manifestPath,
      runner: (cmd) => {
        cmds.push(cmd);
        return { exitCode: 0, stdout: "ok", stderr: "" };
      },
    });
    assert.equal(report.rebuilt, true);
    assert.equal(report.rerunPassed, true);
    assert.equal(report.generationBefore, 0);
    assert.equal(report.generationAfter, 1);
    assert.equal(cmds[0], "bun run build");
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("runOpenBotSelfCheck passes end-to-end and emits schema-valid codegraph receipt", async () => {
  const dir = makeTempDir("openbot-receipt-");
  const receiptPath = path.join(dir, "codegraph-receipt.json");
  try {
    const report = await runOpenBotSelfCheck({
      mode: "selfcheck",
      receiptOut: receiptPath,
    });
    assert.equal(report.passed, true, JSON.stringify(report.gates, null, 2));
    assert.equal(report.project, "openbot");
    assert.equal(report.llmProvider.provider, "meta-model-api");
    assert.equal(report.llmProvider.default_model, "muse-ember-1.1");
    assert.equal(report.llmProvider.base_url, "https://api.meta.ai/v1");
    assert.equal(report.llmProvider.max_output_tokens, 262_144);
    assert.equal(report.llmProvider.omit_json_object_response_format, true);
    if (report.receipt) {
      assert.equal(fs.existsSync(receiptPath), true);
      const parsed = JSON.parse(fs.readFileSync(receiptPath, "utf8")) as Record<string, unknown>;
      const requiredKeys = [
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
      ].sort();
      assert.deepEqual(Object.keys(parsed).sort(), requiredKeys);
      assert.equal(parsed.passed, true);
      assert.equal(parsed.language, "typescript");
    }
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
