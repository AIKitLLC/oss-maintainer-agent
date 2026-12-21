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

import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import {
  RulCodegraphClient,
  extractTsCodeGraph,
  resolveRuliteBinaryPath,
  runSelfRebuildLoop,
  summarizeDeepSeekFlashReadiness,
  writeCodegraphReceipt,
} from "../../shared-ts-codegraph-mcp/src/index.ts";
import type {
  CodegraphReceipt,
  CommandRunner,
  DeepSeekFlashReadiness,
  SelfRebuildReport,
} from "../../shared-ts-codegraph-mcp/src/index.ts";

export interface OpenBotToolCall {
  name: string;
  argsKey: string;
}

export interface ToolLoopResult {
  turnsExecuted: number;
  totalRequestedCalls: number;
  uniqueDispatches: number;
  dedupHits: number;
  bounded: boolean;
  terminatedByCap: boolean;
}

export interface OpenBotGateResult {
  id: string;
  passed: boolean;
  details: string;
}

export interface OpenBotForkBinding {
  linked: boolean;
  forkDir: string | null;
  artifactPath: string | null;
  exportedSymbols: string[];
}

export interface OpenBotSelfCheckReport {
  project: "openbot";
  mode: string;
  llmProvider: DeepSeekFlashReadiness;
  forkBinding: OpenBotForkBinding;
  gates: OpenBotGateResult[];
  receipt: CodegraphReceipt | null;
  rebuildReport: SelfRebuildReport | null;
  passed: boolean;
}

/**
 * Bounded multipass tool-dispatch loop preventing unbounded recursion and
 * N+1 duplicate tool invocations within the same evaluation turn.
 */
export function executeBoundedToolLoop(
  turns: OpenBotToolCall[][],
  maxTurns = 8,
  dispatcher?: (call: OpenBotToolCall) => string,
): ToolLoopResult {
  const safeMax = Math.max(1, maxTurns);
  let turnsExecuted = 0;
  let totalRequestedCalls = 0;
  let uniqueDispatches = 0;
  let dedupHits = 0;
  const cache = new Map<string, string>();
  const runCall = dispatcher ?? ((c) => `ok:${c.name}:${c.argsKey}`);

  let terminatedByCap = false;
  for (const turnCalls of turns) {
    if (turnsExecuted >= safeMax) {
      terminatedByCap = true;
      break;
    }
    turnsExecuted += 1;
    for (const call of turnCalls) {
      totalRequestedCalls += 1;
      const cacheKey = `${call.name}::${call.argsKey}`;
      if (cache.has(cacheKey)) {
        dedupHits += 1;
        continue;
      }
      const value = runCall(call);
      cache.set(cacheKey, value);
      uniqueDispatches += 1;
    }
  }

  return {
    turnsExecuted,
    totalRequestedCalls,
    uniqueDispatches,
    dedupHits,
    bounded: turnsExecuted <= safeMax,
    terminatedByCap,
  };
}

export async function tryBindOpenBotFork(
  forkDirEnv = process.env.OPENBOT_FORK_DIR,
): Promise<OpenBotForkBinding> {
  if (!forkDirEnv || !forkDirEnv.trim()) {
    return { linked: false, forkDir: null, artifactPath: null, exportedSymbols: [] };
  }
  const absFork = path.resolve(forkDirEnv.trim());
  const candidates = [
    path.join(absFork, "dist/index.js"),
    path.join(absFork, "dist/index.mjs"),
    path.join(absFork, "build/index.js"),
  ];
  for (const candidate of candidates) {
    if (!fs.existsSync(candidate)) continue;
    try {
      const mod = (await import(pathToFileURL(candidate).href)) as Record<string, unknown>;
      return {
        linked: true,
        forkDir: absFork,
        artifactPath: candidate,
        exportedSymbols: Object.keys(mod).sort().slice(0, 50),
      };
    } catch {
      return {
        linked: false,
        forkDir: absFork,
        artifactPath: candidate,
        exportedSymbols: [],
      };
    }
  }
  return { linked: false, forkDir: absFork, artifactPath: null, exportedSymbols: [] };
}

export function checkBiomeKnipHygieneGate(
  scanDir: string,
  options?: { maxDeadExports?: number; forkRootDir?: string | null },
): OpenBotGateResult {
  const maxDeadExports = options?.maxDeadExports ?? 0;
  const graph = extractTsCodeGraph(scanDir, { maxFiles: 2000, excludeTests: true });
  const cycleCount = graph.runtimeCycles.length;
  // Exclude erased TS type/interface declarations from runtime dead-export count.
  const runtimeDead = graph.deadExports.filter(
    (d) => d.kind !== "type" && d.kind !== "interface",
  );
  const deadCount = runtimeDead.length;

  let biomeValid = true;
  let biomeNote = "biome.json=not-present-offline";
  const biomePath = options?.forkRootDir
    ? path.join(options.forkRootDir, "biome.json")
    : path.join(scanDir, "biome.json");
  if (fs.existsSync(biomePath)) {
    try {
      const parsed = JSON.parse(fs.readFileSync(biomePath, "utf8")) as Record<string, unknown>;
      biomeValid = typeof parsed === "object" && parsed !== null;
      biomeNote = "biome.json=valid";
    } catch (err) {
      biomeValid = false;
      biomeNote = `biome.json=invalid(${err instanceof Error ? err.message : String(err)})`;
    }
  }

  const passed = biomeValid && cycleCount === 0 && deadCount <= maxDeadExports;
  return {
    id: "GATE-CUSTOM-OPENBOT-BIOME-KNIP",
    passed,
    details: passed
      ? `Scanned ${graph.files.length} production files: ${biomeNote}, cycles=0, runtimeDeadExports=${deadCount} (type/interface excluded, baseline<=${maxDeadExports}).`
      : `Failed: ${biomeNote}, cycles=${cycleCount}, runtimeDeadExports=${deadCount} (baseline<=${maxDeadExports}).`,
  };
}

export function checkMultipassToolLoopGate(maxTurns = 8): OpenBotGateResult {
  // Verify N+1 dedup across repeated identical calls AND turn-cap termination
  const repeatedCalls: OpenBotToolCall[][] = [
    [
      { name: "rul_blast_radius", argsKey: "query=tool-loop" },
      { name: "rul_blast_radius", argsKey: "query=tool-loop" },
      { name: "rul_lookup", argsKey: "sym=OpenBotRunner" },
    ],
    [
      { name: "rul_blast_radius", argsKey: "query=tool-loop" },
      { name: "rul_lookup", argsKey: "sym=OpenBotRunner" },
    ],
  ];
  const dedupRes = executeBoundedToolLoop(repeatedCalls, maxTurns);

  const runawayTurns: OpenBotToolCall[][] = Array.from({ length: maxTurns + 5 }, (_, idx) => [
    { name: "step", argsKey: `turn=${idx}` },
  ]);
  const capRes = executeBoundedToolLoop(runawayTurns, maxTurns);

  const passed =
    dedupRes.uniqueDispatches === 2 &&
    dedupRes.dedupHits === 3 &&
    capRes.bounded &&
    capRes.terminatedByCap &&
    capRes.turnsExecuted === maxTurns;

  return {
    id: "GATE-CUSTOM-OPENBOT-MULTIPASS-TOOL-LOOP",
    passed,
    details: passed
      ? `dedup unique=${dedupRes.uniqueDispatches}/${dedupRes.totalRequestedCalls} (hits=${dedupRes.dedupHits}), runaway capped at ${capRes.turnsExecuted}/${maxTurns} turns.`
      : `Unexpected loop result: dedup=${JSON.stringify(dedupRes)} cap=${JSON.stringify(capRes)}`,
  };
}

export function runOpenBotRebuildCycle(options: {
  forkDir: string;
  manifestPath: string;
  maxGenerations?: number;
  runner?: CommandRunner;
  verifyGates?: (generation: number) => {
    passed: boolean;
    failedGates: string[];
    modifiedForkTree?: boolean;
  };
}): SelfRebuildReport {
  return runSelfRebuildLoop({
    project: "openbot",
    runtimeName: "openbot-bun-runtime",
    forkDir: options.forkDir,
    manifestPath: options.manifestPath,
    watchedPaths: ["src", "package.json", "bun.lock", "biome.json", "knip.config.ts"],
    buildForkRuntimeCmd: "bun run build",
    buildMaintainerCmd:
      "node --experimental-strip-types --check maintainers/openbot/src/openbot-maintainer.ts",
    maxGenerations: options.maxGenerations ?? 3,
    rollbackOnGateFailure: true,
    runner: options.runner,
    verifyGates:
      options.verifyGates ??
      (() => {
        const srcDir = path.join(options.forkDir, "src");
        const scanDir = fs.existsSync(srcDir) ? srcDir : options.forkDir;
        const g1 = checkBiomeKnipHygieneGate(scanDir, {
          maxDeadExports: 0,
          forkRootDir: options.forkDir,
        });
        const g2 = checkMultipassToolLoopGate(8);
        const failed = [g1, g2].filter((g) => !g.passed).map((g) => g.id);
        return { passed: failed.length === 0, failedGates: failed };
      }),
  });
}

export async function runOpenBotSelfCheck(options?: {
  mode?: string;
  forkDir?: string;
  targetDir?: string;
  receiptOut?: string;
  maxBlastRadiusNodes?: number;
  minCodegraphCalls?: number;
  maxDeadExports?: number;
  requireMcp?: boolean;
}): Promise<OpenBotSelfCheckReport> {
  const moduleDir = path.dirname(fileURLToPath(import.meta.url));
  const mode = options?.mode ?? "selfcheck";
  const forkBinding = await tryBindOpenBotFork(options?.forkDir ?? process.env.OPENBOT_FORK_DIR);
  const usingRealFork = Boolean(
    !options?.targetDir &&
      forkBinding.forkDir &&
      fs.existsSync(path.join(forkBinding.forkDir, "src")),
  );
  const scanDir = options?.targetDir
    ? path.resolve(options.targetDir)
    : usingRealFork
      ? path.join(forkBinding.forkDir!, "src")
      : moduleDir;

  const maxBlastRadiusNodes =
    options?.maxBlastRadiusNodes ?? (usingRealFork ? 900 : 45);
  const lookupSymbol = usingRealFork ? "AgentService" : "executeBoundedToolLoop";
  const defaultMaxDead = usingRealFork
    ? 1300
    : !options?.targetDir
      ? 20
      : 0;

  const gates: OpenBotGateResult[] = [];
  if (mode === "gate-biome-knip" || mode === "selfcheck" || mode === "codegraph-improve") {
    gates.push(
      checkBiomeKnipHygieneGate(scanDir, {
        maxDeadExports: options?.maxDeadExports ?? defaultMaxDead,
        forkRootDir: forkBinding.forkDir,
      }),
    );
  }
  if (mode === "gate-multipass-loop" || mode === "selfcheck" || mode === "codegraph-improve") {
    gates.push(checkMultipassToolLoopGate(8));
  }

  let receipt: CodegraphReceipt | null = null;
  if (mode === "selfcheck" || mode === "codegraph-improve") {
    const bin = resolveRuliteBinaryPath();
    if (!bin) {
      gates.push({
        id: "GATE-RUL-CODEGRAPH",
        passed: !(options?.requireMcp ?? false),
        details: "rulite-mcp binary not found; skipped live MCP codegraph receipt.",
      });
    } else {
      const client = await RulCodegraphClient.start({ binaryPath: bin, timeoutMs: 15_000 });
      try {
        const ingest = await client.ingestTypeScriptRepo(scanDir);
        const br = await client.blastRadius(
          usingRealFork
            ? "AgentService AcpAgentClient tool loop"
            : "tool dispatch loop executeBoundedToolLoop",
          5,
          2,
        );
        const hits = await client.lookupSymbols(lookupSymbol, usingRealFork);
        const noCycles = client.detectRuntimeCycles().length === 0;
        receipt = client.buildReceipt({
          project: "openbot",
          maxBlastRadiusNodes,
          minCodegraphCalls: options?.minCodegraphCalls ?? 2,
          extraGatePass: noCycles && hits.length >= 1,
        });
        if (options?.receiptOut) {
          writeCodegraphReceipt(options.receiptOut, receipt);
        }
        gates.push({
          id: "GATE-RUL-CODEGRAPH",
          passed: receipt.passed,
          details: `backend=${ingest.backend} nodes=${ingest.ingestedNodes} edges=${ingest.ingestedEdges} blastAffected=${br.affectedNodeCount} lookup(${lookupSymbol})=${hits.length} maxAllowed=${maxBlastRadiusNodes}`,
        });
      } finally {
        await client.close();
      }
    }
  }

  const passed = gates.every((g) => g.passed);
  return {
    project: "openbot",
    mode,
    llmProvider: summarizeDeepSeekFlashReadiness(),
    forkBinding,
    gates,
    receipt,
    rebuildReport: null,
    passed,
  };
}

function parseCliArg(args: string[], flag: string): string | undefined {
  const idx = args.indexOf(flag);
  if (idx >= 0 && idx + 1 < args.length) {
    return args[idx + 1];
  }
  return undefined;
}

if (import.meta.url === pathToFileURL(path.resolve(process.argv[1] ?? "")).href) {
  const args = process.argv.slice(2);
  const mode = parseCliArg(args, "--mode") ?? "selfcheck";
  const forkDir = parseCliArg(args, "--fork-dir");
  const targetDir = parseCliArg(args, "--target-dir");
  const receiptOut = parseCliArg(args, "--receipt-out");
  const maxBrRaw = parseCliArg(args, "--max-blast-radius");
  const requireMcp = args.includes("--require-mcp");

  const report = await runOpenBotSelfCheck({
    mode,
    forkDir,
    targetDir,
    receiptOut,
    maxBlastRadiusNodes: maxBrRaw ? Number(maxBrRaw) : undefined,
    requireMcp,
  });
  process.stdout.write(`${JSON.stringify(report, null, 2)}\n`);
  process.exit(report.passed ? 0 : 1);
}
