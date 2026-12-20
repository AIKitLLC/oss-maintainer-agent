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

export {
  collectSourceFiles,
  extractTsCodeGraph,
  stripCommentsPreservingLines,
} from "./ts-graph-extractor.ts";
export type {
  BarrelCycle,
  DeadExport,
  SymbolKind,
  TsCodeGraph,
  TsImportEdge,
  TsSymbolNode,
} from "./ts-graph-extractor.ts";

export {
  RulCodegraphClient,
  RuliteMcpError,
  queryRuliteVersion,
  resolveRuliteBinaryPath,
  scrubEnvironment,
  writeCodegraphReceipt,
} from "./rul-codegraph-client.ts";
export type {
  BlastRadiusHit,
  BlastRadiusReport,
  CodegraphReceipt,
  ReceiptPolicy,
  TsIngestResult,
} from "./rul-codegraph-client.ts";

export {
  computeWatchedTreeHash,
  createInitialManifest,
  defaultCommandRunner,
  detectRuntimeDrift,
  loadRuntimeManifest,
  runSelfRebuildLoop,
  saveRuntimeManifest,
} from "./self-rebuild-loop.ts";
export type {
  CommandResult,
  CommandRunner,
  DriftReason,
  DriftReport,
  GenerationStep,
  RuntimeManifest,
  RuntimeManifestStatus,
  SelfRebuildOptions,
  SelfRebuildReport,
} from "./self-rebuild-loop.ts";
