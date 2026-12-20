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
  EmbeddedCfChatAgent,
  checkBarrelCycleZeroGate,
  checkEmptyStreamRecoveryGate,
  checkHibernationSymmetryGate,
  findEagerConstructorMessageReads,
  runCfAgentsSelfCheck,
} from "../src/cf-agents-maintainer.ts";

function makeTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test("EmbeddedCfChatAgent enforces wake-before-read and preserves sibling budget fields across hibernate/restore", () => {
  const agent = new EmbeddedCfChatAgent({ timestamp: "2026-12-20T01:00:00.000Z" });
  assert.throws(() => agent.getMessages(), /onStart/);
  assert.equal(agent.getConstructorTouchedMessages(), false);

  agent.onStart();
  agent.appendMessage("user", "hello cloudflare agent");
  agent.recordUsage(0.05, 0.01, "proc-1");
  const snap = agent.hibernate();

  const woken = new EmbeddedCfChatAgent();
  woken.onStart(snap);
  assert.deepEqual(woken.getBudget(), agent.getBudget());
  assert.equal(woken.getMessages().length, 1);
  assert.equal(woken.getMessages()[0].content, "hello cloudflare agent");
});

test("findEagerConstructorMessageReads catches eager constructor reads of this.messages", () => {
  const bad = `
    export class LeakyAgent {
      constructor() {
        console.log(this.messages.length);
      }
    }
  `;
  const good = `
    export class CleanAgent {
      constructor() {
        // this.messages must only be read in onStart()
        this.ready = false;
      }
    }
  `;
  const sessionLinkWrite = `
    class SessionLink {
      messages: unknown[];
      constructor(watch: { state: { messages: unknown[] } }) {
        this.messages = [...watch.state.messages];
      }
    }
  `;
  assert.equal(findEagerConstructorMessageReads(bad).length, 1);
  assert.equal(findEagerConstructorMessageReads(good).length, 0);
  assert.equal(findEagerConstructorMessageReads(sessionLinkWrite).length, 0);
});

test("GATE-CUSTOM-CF-HIBERNATION-SYMMETRY fails on leaky constructor in temp tree", () => {
  const dir = makeTempDir("cf-hib-");
  try {
    fs.writeFileSync(
      path.join(dir, "bad.ts"),
      "export class BadAgent extends Agent { constructor() { super(); this.cached = this.messages; } }\n",
    );
    const res = checkHibernationSymmetryGate(dir);
    assert.equal(res.id, "GATE-CUSTOM-CF-HIBERNATION-SYMMETRY");
    assert.equal(res.passed, false);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("GATE-CUSTOM-CF-EMPTY-STREAM-RECOVERY recovers cleanly on empty/whitespace streams", () => {
  const res = checkEmptyStreamRecoveryGate();
  assert.equal(res.id, "GATE-CUSTOM-CF-EMPTY-STREAM-RECOVERY");
  assert.equal(res.passed, true);
});

test("GATE-CUSTOM-CF-BARREL-CYCLE-ZERO catches barrel cycles", () => {
  const dir = makeTempDir("cf-cycle-");
  try {
    fs.writeFileSync(path.join(dir, "index.ts"), "export { a } from './a.ts';\n");
    fs.writeFileSync(path.join(dir, "a.ts"), "import { nonexistent } from './index.ts';\nexport const a = nonexistent;\n");
    const res = checkBarrelCycleZeroGate(dir);
    assert.equal(res.id, "GATE-CUSTOM-CF-BARREL-CYCLE-ZERO");
    assert.equal(res.passed, false);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("runCfAgentsSelfCheck passes end-to-end and emits schema-valid codegraph receipt", async () => {
  const dir = makeTempDir("cf-receipt-");
  const receiptPath = path.join(dir, "codegraph-receipt.json");
  try {
    const report = await runCfAgentsSelfCheck({
      mode: "selfcheck",
      receiptOut: receiptPath,
    });
    assert.equal(report.passed, true, JSON.stringify(report.gates, null, 2));
    assert.equal(report.project, "cloudflare-agents");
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
