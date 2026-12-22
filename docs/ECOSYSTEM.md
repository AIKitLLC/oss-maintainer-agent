# Ecosystem Integrations (Public OSS Stack)

`oss-maintainer-agent` is designed to compose cleanly with companion open-source tooling while preserving its strict read-only upstream and dry-run-by-default boundaries.

## 1. Multi-fork Read-Only Monitoring

By default, the CLI monitors `embabel/embabel-agent` (upstream) against `AIKitLLC/embabel-agent` (fork).
You can monitor any public upstream/fork pair in read-only dry-run mode via flags or environment variables:

```bash
./scripts/run-triage-local.sh \
  --upstream=google/adk-java \
  --fork=AIKitLLC/adk-java \
  --limit=10 \
  --llm=off
```

Environment equivalents: `OSM_UPSTREAM_REPO` and `OSM_FORK_REPO`.
Note: opt-in status publishing (`--publish-status`) remains strictly target-locked to `AIKitLLC/oss-maintainer-agent`, and future CP3 branch writes remain locked behind `WriteGuard`.

### Dedicated Per-Pair Maintainer Repositories (`maintainer_repo`)

Each registered pair in `registry.yaml` maps to its dedicated maintainer repository (with `AIKitLLC/oss-maintainer-agent` serving as both the central hub and the gold-reference maintainer for `embabel-agent`):

| Pair ID | Language | Upstream (read-only) | Fork | Dedicated Maintainer Repo (`maintainer_repo`) |
| --- | --- | --- | --- | --- |
| `embabel-agent` | `jvm-kotlin` | `embabel/embabel-agent` | `AIKitLLC/embabel-agent` | `AIKitLLC/oss-maintainer-agent` |
| `spring-ai` | `jvm-java` | `spring-projects/spring-ai` | `AIKitLLC/spring-ai` | `AIKitLLC/spring-ai-maintainer-agent` |
| `adk-java` | `jvm-java` | `google/adk-java` | `AIKitLLC/adk-java` | `AIKitLLC/adk-java-maintainer-agent` |
| `cloudflare-agents` | `typescript` | `cloudflare/agents` | `AIKitLLC/agents` | `AIKitLLC/cloudflare-agents-maintainer` |
| `wayflow` | `python` | `oracle/wayflow` | `AIKitLLC/wayflow` | `AIKitLLC/wayflow-maintainer-agent` |
| `agent-spec` | `python` | `oracle/agent-spec` | `AIKitLLC/agent-spec` | `AIKitLLC/agent-spec-maintainer` |
| `openbot` | `typescript` | `openbot-hub/openbot` | `AIKitLLC/openbot` | `AIKitLLC/openbot-maintainer` |

## 2. Offline GitHub Search via `github-assets-indexer`

To search historical upstream issues, PRs, and review comments offline without burning GitHub REST rate limits, pair this agent with [AIKitLLC/github-assets-indexer](https://github.com/AIKitLLC/github-assets-indexer) (`github-local-indexer`, SQLite + FTS5):

```bash
./scripts/sync-local-index.sh
GITHUB_LOCAL_INDEXER_GLOBAL=1 github-local-indexer search "NonRetryable" --json
```

The helper stores indexes under `~/.local/share` (`GITHUB_LOCAL_INDEXER_GLOBAL=1`) so no SQLite files enter the git workspace.

## 2b. `$0` Local Hybrid FTS + Vector + CodeGraph Sidecar (`AIKitLLC/rul-sqlite`, #44)

For low-latency in-run retrieval, duplicate PR detection, Kotlin/Java blast-radius grounding, and columnar run-history analytics inside the `512Mi` / `1 vCPU` Cloud Run Job budget without provisioning Postgres/ParadeDB or adding AGPL dependencies, `oss-maintainer-agent` optionally spawns `rulite-mcp` ([AIKitLLC/rul-sqlite](https://github.com/AIKitLLC/rul-sqlite), `MIT OR Apache-2.0`) over stdio JSON-RPC 2.0 (`--rows 0`) with 100% graceful fallback when the binary is absent:

- **Deduplication (`ForkWorkDeduplicator`)**: Fuses exact `#num`/CamelCase rules with 3-way Reciprocal Rank Fusion (`doc_search mode="hybrid"`: Rul-verified BM25 + F9 compressed FTS + exact F2 128-dim Cosine `nearest_k`) guarded by a strict precision gate (`ftsMatched && bm25Score >= 2.0 && vectorDistance <= 0.60`).
- **Grounded Planning (`FixPlanner`)**: Injects top related issues/fork PRs/harness lessons plus real Kotlin/Java `graph_blast_radius` symbols/paths into `<rulite_retrieved_context>` (redacted, passive data).
- **Optimizer Navigation (`CodingWorkspaceTools` / `ArcadeOptimizerMain`)**: Exposes `graph_lookup`, `semantic_search`, and `graph_blast_radius` (`lang="jvm"`) so autonomous refactors inspect symbols and transitive callers in sub-millisecond RPCs; with `rulite-codegraph` 0.2.0 (`AIKitLLC/rul-sqlite@e642942`) node rows also carry a 1-based declaration line and render as `path:line`.
- **SQL Analytics (`verifyRunsWithSql`)**: Verifies `triage-state/history/runs.jsonl` metrics (`COUNT`, `AVG`, `SUM`) through `rulite-sql` (`sql_query`).

Build and benchmark commands:

```bash
./scripts/build-rulite-mcp.sh      # installs ~/.local/bin/rulite-mcp (5.36 MiB native binary)
./scripts/bench-rulite-sidecar.sh  # reproduces doc/codegraph/SQL timings & RSS below
```

Measured baseline (`AIKitLLC/rul-sqlite` PR `#225` commit `2232cfcf`, macOS arm64):

| Workload | Result | Peak RSS |
|---|---|---|
| `doc_ingest` + 50 queries (`N=1,000` docs, `recall@5=100.0%`) | `11.84 ms` ingest; `hybrid` p50 `0.499 ms`, `fts_all` p50 `0.152 ms` | `8.89 MiB` |
| `doc_ingest` + 50 queries (`N=5,000` docs, `recall@5=100.0%`) | `56.00 ms` ingest; `100.90 ms` total vs `185.57 ms` Python scan (`hybrid` p50 `1.753 ms`) | `29.81 MiB` |
| Kotlin codegraph (`oss-maintainer-agent`, `lang=jvm`) | `565` nodes / `1,395` edges in `18.11 ms`; `graph_blast_radius(k=5, hops=2)` in `0.70 ms` | `< 30 MiB` |
| `rulite-sql` (`500` runs `COUNT/AVG/SUM`) | Exact `[500, 1450.5, 501]` in `2.01 ms` | `< 30 MiB` |

Flags / env vars: `--rulite=auto|off` (`OSM_RULITE_MODE`), `--rulite-mcp-bin=<path>` (`OSM_RULITE_MCP_BIN`), `--target-repo-dir=<path>` (`OSM_TARGET_REPO_DIR`).

## 3. Architecture, Doctrine & Repo-Wide Score Optimization (`arcade-agent` + `ArcadeAttest` + `redteam-doctrine`)

As documented in [AGENTS.md](../AGENTS.md):

- PR review follows the public [ArcadeAttest](https://github.com/arcade-red-team/arcade-attest) evidence loop and the public [AIKitLLC/redteam-doctrine](https://github.com/AIKitLLC/redteam-doctrine) deterministic gate (`pass` / `warn` / `block`, no LLM judge, every claim mapped to a test name, artifact field, or commit SHA).
- Target forks such as `AIKitLLC/embabel-agent` run [arcade-agent](https://github.com/arcade-agent/arcade-agent) (`v0.4.2`, commit `2d26423c085b1e9e7cc678bdbc393c31a64b6240`) in **2-level FQN mode**:
  - **Level 1 (Inter-Module)**: all real Maven modules (`ARCADE_RECOVERY_MODE=maven-modules`) + 5-layer spec conformance (`0` inter-module cycles, `0` unmapped entities).
  - **Level 2 (Per-Module FQN)**: intra-module full-FQN package architecture (`ARCADE_FQN_NAMES=1`) inside every Maven module.
- **Score-Optimization Mandate**: `FixPlanner` instructs every planned fix to enforce zero regression across Level 1 & Level 2 and opportunistically reduce touched-module FQN smells/cycles (recording before/after deltas in PR descriptions).

## 4. Machine-Readable Output (`--format=json`)

Passing `--format=json` emits a single redacted JSON document containing `syncLag`, `forkHealth` (`M-FORK-CI`, `M-FIX-BRANCHES`), `items` (`M-TRIAGED`), `coveredByForkPr`, and `nextFixPlan` (`FixPlan`) so downstream sandboxes, dashboards, or human-approval bridges can consume plans without scraping Markdown.

## 5. Proactive Growth: Contributor Issues, Benchmarks, Competitive ARCADE Comparisons & Wiki Synthesis

On owned/org repositories (`AIKitLLC/*`, `tuannx/*`; never unsolicited on third-party upstreams), `oss-maintainer-agent` drives visible, evidence-backed momentum across three channels:

- **Contributor-welcoming issues**: Proactively file actionable issues tagged `good first issue`, `help wanted`, or `agent-welcome` with scoped files, failing reproduction steps, and verification commands so human and AI contributors can ship quickly.
- **Reproducible benchmarks & competitive ARCADE scorecards**: Run standardized performance benchmarks alongside `arcade-agent` 2-level FQN analysis to measure before/after improvement on target forks and compare architectural/runtime health against peer and competing repositories (pinned to exact commit SHAs and reproducible commands).
- **Proactive GitHub Wiki & progress articles**: Continuously synthesize verified architectural, performance, and reliability breakthroughs into GitHub Wiki pages and technical progress articles — even when driven autonomously — with reproducible evidence and explicit AI-assisted disclosure.

## 6. Bidirectional AI Kit Studio MCP v2 Integration (`net.aikit.ossmaintainer.studiomcp`)

`oss-maintainer-agent` acts as both an **outbound MCP v2 client** driving AI Kit Studio (`https://studio-api.ai-kit.net/mcp/v2`) and an **inbound MCP server** (`oss-maintainer-mcp`) exposing deterministic harness operations to `aikit-bridge`, AI Kit Studio (`/mcp-servers`), Claude Code, Codex, Gemini CLI, and Cursor.

### 6.1 Outbound Driver, 1-Click Cloud OAuth (`BP-M10`) & Scope (`ADR-025`)

- **Endpoints**: Streamable HTTP `https://studio-api.ai-kit.net/mcp/v2` (plus `/mcp/v2/read`, `/mcp/v2/read/orgs/{orgId}`), loopback HTTP (`127.0.0.1` / `localhost` only for local dev/tests; plain `http://` to non-loopback hosts is refused), or a `0600` local Unix domain socket proxy (`--unix-socket`). Protocol version: `2025-06-18` (`Accept: application/json, text/event-stream`).
- **Non-Friction 1-Click Cloud OAuth (`BP-M10`)**: `StudioCloudOAuthClient.kt` generates a 64-byte PKCE `code_verifier` + `S256` `code_challenge`, starts a session at `POST /oauth/cloud/start` returning `verification_uri` (`/oauth/verify/<id>`), and polls `POST /oauth/cloud/poll` at `max(interval, 5)`s (honoring HTTP 429 `Retry-After` and failing closed on `access_denied` / `expired_token`). Tokens live strictly in RAM (`CharArray`-backed `InMemoryBearerToken` with `wipe()` and redacted `toString()` — never written to disk or logs).
- **Main Brain Handshake**: `StudioMcpHttpClient.kt` enforces `initialize` → `studio_get_started` once before `studio_search` or `studio_execute` / `studio_execute_read`, supports batch `studio_execute`, and surfaces two-step Fleet confirmation payloads (`user_confirmation_required`, `questionForUser`, `confirmationToken`) without ever auto-confirming.
- **Mandatory `(orgId, projectId)` Scope (`ADR-025`)**: `StudioMcpRegistrar.kt` resolves both `organization_id` and `project_id` before syncing pairs, Guild channels, or repositories (zero orphan resources). The registration receipt (`triage-state/studio-mcp-registration.json`, validated by `schemas/studio-mcp-registration.json.schema.json`) enforces `organization_id != null && project_id != null` whenever `status == "registered"`.

### 6.2 Inbound `oss-maintainer-mcp` Server & 6 Exposed Tools

`OssMaintainerMcpServer.kt` negotiates MCP protocol versions (`2025-06-18`, `2025-03-26`, `2024-11-05`) over **stdio** (`--mode serve-stdio`) or **Streamable HTTP** (`--mode serve-http` at `POST /mcp`, optional constant-time bearer auth via `MessageDigest.isEqual`):

| Tool Name | Read-Only? | Purpose |
| --- | --- | --- |
| `osm.list_pairs` | Yes | Returns registered pairs, adapters, 12 Vital + 2 Extended + Custom Gates, and `runtime-manifest.json` state |
| `osm.detect_drift` | Yes | Runs `RuntimeDriftDetector` across one or all pairs |
| `osm.run_dogfood_selfcheck` | No (fork/local) | Runs `SelfRebuildDogfoodOrchestrator` `selfcheck` |
| `osm.self_rebuild_rerun` | No (fork/local) | Runs `gen N → N+1` runtime rebuild & re-run state machine |
| `osm.cross_compare` | Yes | Runs `CrossFrameworkLearningEngine` returning deterministic comparison & `JVM+Cross` / `TS+Py+Cross` Guild feeds |
| `osm.query_lessons` | Yes | Filters transferable lessons & bidirectional `xref-index.json` entries |

### 6.3 CLI, Wrapper & Config Generation

- CLI entrypoint: `net.aikit.ossmaintainer.studiomcp.StudioMcpMainKt` (`--mode <oauth-login-and-register|register|serve-stdio|serve-http|emit-mcp-config|dry-run-plan>`, `--studio-origin`, `--unix-socket`, `--org`, `--studio-project`, `--public-mcp-url`, `--write-receipt`).
- Wrapper script: `scripts/register-studio-mcp.sh` (invoked manually via `.github/workflows/multi-repo-maintainer.yml` mode `register-studio-mcp`, strictly `workflow_dispatch` only).
- `--mode emit-mcp-config <path>` writes a ready-to-use `.mcp.json` wiring `oss-maintainer-mcp` (stdio), `rul-codegraph-mcp` (`~/.local/bin/rulite-mcp --rows 0`), and `aikit-studio` (`https://studio-api.ai-kit.net/mcp/v2`).
