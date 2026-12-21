# Polyglot Self-Dogfooding Maintainers & `rul-codegraph` MCP Loop

This document specifies how `oss-maintainer-agent` runs **native self-dogfooding maintainers** across all 7 registered forks (JVM, TypeScript, and Python), couples every optimization run to the local **`rul-codegraph` MCP** sidecar (`~/.local/bin/rulite-mcp`), supports per-fork **`maintainer.yaml`** customization (thresholds & `GATE-CUSTOM-*` gates), and executes an autonomous **Detect → Build New Runtime (`gen N → N+1`) → Self-Re-Run & Fail-Closed Rollback** loop.

All automation targets **registered forks only** — upstream repositories remain strictly read-only until explicit owner (`tuannx`) approval (see [`SEVEN-AXES-AND-VITAL-GATES.md`](SEVEN-AXES-AND-VITAL-GATES.md)).

## 1. The 7 Native Self-Dogfooding Maintainers

Each pair in [`registry.yaml`](../registry.yaml) points to its declarative `maintainer_config` (`maintainers/<project>/maintainer.yaml`), `runtime_manifest` (`triage-state/<project>/runtime-manifest.json`), and `codegraph_receipt` (`triage-state/<project>/benchmarks/codegraph-receipt.json`).

| Pair ID | Language / Runtime | Package & Shared Client | Fork Env Var | Runner Script | Custom Runtime Gates (`GATE-CUSTOM-*`) |
| --- | --- | --- | --- | --- | --- |
| `embabel-agent` | `jvm-kotlin` (Embabel `1.5.6-SNAPSHOT`) | `maintainers/embabel-agent/` (root `oss-maintainer-agent`) | `EMBABEL_FORK_DIR` | `scripts/dogfood-jvm-runtime.sh` | `GATE-CUSTOM-EMBABEL-JAVA-TYPEALIAS`, `GATE-CUSTOM-EMBABEL-AGENT-BOOT` |
| `spring-ai` | `jvm-java` (Maven Java 21, `-Pdogfood-fork`) | `maintainers/spring-ai/` (`RulCodegraphStdioClient.java`, `SpringAiAdvisorDogfoodHarness.java`, `SpringAiSelfRebuildRunner.java`) | `SPRING_AI_FORK_DIR` | `scripts/dogfood-jvm-runtime.sh` | `GATE-CUSTOM-SPRINGAI-ADVISOR-SYSTEM-MESSAGES` (`#7661`), `GATE-CUSTOM-SPRINGAI-STREAM-CONTEXT` (`#7510`) |
| `adk-java` | `jvm-java` (Maven Java 21, `-Pdogfood-fork`) | `maintainers/adk-java/` (`AdkCodegraphMcpToolset.java`, `AdkJavaDogfoodMaintainer.java`) | `ADK_JAVA_FORK_DIR` | `scripts/dogfood-jvm-runtime.sh` | `GATE-CUSTOM-ADK-SESSION-EVENT-SYMMETRY`, `GATE-CUSTOM-ADK-LICENSE-HEADER` |
| `cloudflare-agents` | `typescript` (Node 22 `--experimental-strip-types`) | `maintainers/cloudflare-agents/` + `maintainers/shared-ts-codegraph-mcp/` | `CF_AGENTS_FORK_DIR` | `scripts/dogfood-ts-runtime.sh` | `GATE-CUSTOM-CF-HIBERNATION-SYMMETRY`, `GATE-CUSTOM-CF-EMPTY-STREAM-RECOVERY`, `GATE-CUSTOM-CF-BARREL-CYCLE-ZERO` |
| `openbot` | `typescript` (Bun + Node 22) | `maintainers/openbot/` + `maintainers/shared-ts-codegraph-mcp/` | `OPENBOT_FORK_DIR` | `scripts/dogfood-ts-runtime.sh` | `GATE-CUSTOM-OPENBOT-BIOME-KNIP`, `GATE-CUSTOM-OPENBOT-MULTIPASS-TOOL-LOOP` |
| `wayflow` | `python` (Python 3.12 + `.dogfood-venv`) | `maintainers/wayflow/` + `maintainers/shared_py_codegraph_mcp/` | `WAYFLOW_FORK_DIR` | `scripts/dogfood-py-runtime.sh` | `GATE-CUSTOM-WAYFLOW-CONVERSATION-SERDE`, `GATE-CUSTOM-WAYFLOW-MCP-STDIO-CLEANUP`, `GATE-CUSTOM-WAYFLOW-RUNTIME-IMPORT-ACYCLIC` |
| `agent-spec` | `python` (Python 3.12 + `.dogfood-venv`) | `maintainers/agent-spec/` + `maintainers/shared_py_codegraph_mcp/` | `AGENTSPEC_FORK_DIR` | `scripts/dogfood-py-runtime.sh` | `GATE-CUSTOM-AGENTSPEC-SERDE-ROUNDTRIP`, `GATE-CUSTOM-AGENTSPEC-PY-TS-SCHEMA-PARITY`, `GATE-CUSTOM-AGENTSPEC-SECURITY-BANDIT` |

How each runtime dogfoods itself:
- **JVM**: `embabel-agent` installs local fork JARs via `scripts/install-fork-embabel.sh` and runs the root Embabel `@Agent` harness; `spring-ai` and `adk-java` activate `-Pdogfood-fork` and bridge into compiled fork classes (`ToolCallingAdvisor`, `LlmAgent`, `InMemoryRunner`) via reflection when built into `~/.m2`, falling back to their embedded contract harnesses when offline.
- **TypeScript**: `cloudflare-agents` binds `packages/agents/dist` from `CF_AGENTS_FORK_DIR` (modeling `Agent` / `AIChatAgent` hibernation & `onChatRecovery`); `openbot` binds `OPENBOT_FORK_DIR` via `bun run build` / `bun test`. Both run with zero external npm downloads required for default selfcheck.
- **Python**: `wayflow` installs `wayflowcore` into an isolated `.dogfood-venv` via `uv` from `WAYFLOW_FORK_DIR`; `agent-spec` models the maintainer agent itself as a declarative Oracle `AgentSpec` (`rul_graph_blast_radius`, `rul_graph_lookup`, `verify_vital_gates`) and round-trips through `pyagentspec` (`AgentSpecSerializer` / `AgentSpecDeserializer`) when `AGENTSPEC_FORK_DIR` is present.

## 2. `rul-codegraph` MCP (`rulite-mcp`) Workflow

Every maintainer connects over stdio JSON-RPC 2.0 to the `$0` local sidecar `~/.local/bin/rulite-mcp --rows 0` (bootstrapped and version-gated by `scripts/build-rulite-mcp.sh`), with secret environment variables (`*TOKEN*`, `*KEY*`, `*SECRET*`, `*PASSWORD*`) scrubbed before spawn.

### Polyglot Indexing & Querying
- **Kotlin orchestrator**: `src/main/kotlin/net/aikit/ossmaintainer/rulite/PolyglotCodegraphEngine.kt` wraps `RuliteMcpClient` + `RuliteKnowledgeEngine` across `jvm-kotlin`, `jvm-java`, `typescript`, and `python`.
- **Verified native `graph_ingest` (`rulite-mcp 0.2.0+335377d1`, `rul 39bc11d8`)**: Supports all 3 language families natively (`jvm` [aliases `kotlin`, `java`], `ts` for `.ts`/`.tsx`/`.js`/`.jsx` via oxc AST — note callers **must pass `lang: "ts"`**, as `"typescript"`/`"js"` fail with `RUL-H010` — and `python` [alias `py`]). Exposes `graph_blast_radius`, `graph_lookup`, `graph_expand`, `graph_hotspots`, `arcade_report`, `graph_save`/`graph_load`, and `vector_search`, alongside `doc_ingest`/`doc_search`/`sql_query`.
- **Mandatory Turn-1 Blast Radius**: Language-specific optimizer instruction profiles under `instructions/arcade-optimizer/` (`v3.md`, `v3-java.md`, `v3-typescript.md`, `v3-python.md`) require Turn-1 `graph_blast_radius`, `graph_lookup`, and `semantic_search` before editing any code, plus post-edit verification before finishing.

### `GATE-RUL-CODEGRAPH` Receipt Contract
Each run writes `triage-state/<project>/benchmarks/codegraph-receipt.json`, validated by `schemas/codegraph-receipt.json.schema.json`:

| Field | Meaning |
| --- | --- |
| `schema_version`, `project`, `language`, `timestamp` | Receipt metadata (`"1.0"`, registered pair ID, adapter, ISO-8601 UTC) |
| `mcp_binary_version` | Exact `rulite-mcp --version` output |
| `ingested_nodes`, `ingested_edges` | Real indexed symbol/edge counts |
| `codegraph_calls`, `blast_radius_calls`, `lookup_calls` | Call counts enforced against `min_codegraph_calls` |
| `max_affected_nodes` | Largest blast radius observed (checked against `max_blast_radius_nodes`) |
| `hub_fanout_delta` | Post-edit fan-out delta on protected hub patterns (`<= 0` preferred) |
| `passed` | `true` only when all configured MCP thresholds pass |

## 3. Per-Fork `maintainer.yaml` Customization

Each `maintainers/<project>/maintainer.yaml` (validated by `schemas/maintainer-config.yaml.schema.json` and loaded by `src/main/kotlin/net/aikit/ossmaintainer/dogfood/MaintainerConfig.kt`) lets operators tune per-fork maintenance without editing code:

- **`dogfood`**: `runtime_name`, `runtime_artifact`, `fork_env_var`, `manifest_path`, `drift_detection` (`check_git_head_sha`, `check_source_tree_hash`, `check_upstream_lag`, `watched_paths`), `lifecycle_commands` (`build_fork_runtime`, `link_or_install_runtime`, `build_maintainer`, `run_maintainer_selfcheck`, `run_maintainer_improve`), and `self_rebuild_policy` (`auto_rebuild_on_drift`, `rerun_after_patch`, `max_generations`, `rollback_on_gate_failure`).
- **`rul_codegraph_mcp`**: `enabled`, `binary_path`, `bootstrap_script`, `ingest_lang`, `receipt_path`, `mandatory_turn1_blast_radius`, `blast_radius_k`, `blast_radius_hops`, `max_blast_radius_nodes`, `min_codegraph_calls`, `protected_hub_patterns`, `seed_queries`.
- **`llm_provider`**: unified default **Meta Model API** (`provider: "meta-model-api"`, `base_url: "https://api.meta.ai/v1"`, `default_model: "muse-ember-1.1"`, `model_chain: ["muse-ember-1.1", "muse-ember-1.0"]`, `api_key_envs: ["META_API_KEY", "MODEL_API_KEY"]`, `models_env: "OSM_META_MODELS"`, `max_output_tokens: 262144`, `omit_json_object_response_format: true`). Shared polyglot clients: Kotlin `FreeLlmProviders` (`LlmProviderEndpoint.MetaModelApi`), JVM `MetaMuseLlmClient.java`, TypeScript `maintainers/shared-ts-codegraph-mcp/src/meta-muse-client.ts`, and Python `maintainers/shared_py_codegraph_mcp/rul_codegraph_mcp/meta_llm.py` (see [`FREE_LLM.md`](FREE_LLM.md)).
- **`gates`**:
  - `vital_required`: all **12 canonical Vital Gate IDs** (see [`SEVEN-AXES-AND-VITAL-GATES.md`](SEVEN-AXES-AND-VITAL-GATES.md)).
  - `extended_blocking`: `GATE-PUBLIC-API-COMPAT` and `GATE-SUPPLYCHAIN-HYGIENE`.
  - `thresholds`: `max_new_cycles`, `max_new_high_smells`, `min_balanced_architecture_score_delta`, `max_changed_files_per_task`, `max_changed_lines_per_task`, `max_sync_lag_hours`, `min_codegraph_calls`.
  - `custom_gates`: repo-specific `{id, name, blocking, description, verify_cmd}` records (`^GATE-CUSTOM-[A-Z0-9-]+$`).

Operators can also pass CLI overrides (e.g., `--set threshold.max_changed_files_per_task=10`, `--set llm.default_model=...`, `--set llm.base_url=...`, `--enable-gate GATE-CUSTOM-*`, `--fork-dir <path>`) or workflow dispatch inputs (`gate_profile`: `standard|strict|all-custom`, `auto_rebuild_rerun`, `codegraph_max_blast_radius`, `meta_models`).

## 4. Autonomous Detect → Build New Runtime → Re-Run & Rollback State Machine

Implemented in `src/main/kotlin/net/aikit/ossmaintainer/dogfood/` (`RuntimeDriftDetector.kt`, `SelfRebuildDogfoodOrchestrator.kt`, `DogfoodMain.kt`) and mirrored by the TS/Python helpers (`maintainers/shared-ts-codegraph-mcp/src/self-rebuild-loop.ts`, `maintainers/shared_py_codegraph_mcp/rul_codegraph_mcp/self_rebuild.py`):

```text
  [1. DETECT DRIFT]  compare live fork HEAD + watched-paths SHA-256 vs runtime-manifest.json
         |             reasons: UNBUILT_GENERATION_0 | FORK_HEAD_ADVANCED |
         |                      WORKING_TREE_PATCHED | UPSTREAM_SYNC_APPLIED |
         |                      FORCED_REBUILD | UP_TO_DATE
         v
  [2. BUILD gen N -> N+1]  build_fork_runtime -> link_or_install_runtime -> build_maintainer
         |
         v
  [3. VERIFY ON gen N+1]   GATE-RUL-CODEGRAPH + GATE-DOGFOOD-SELFHOST + GATE-CUSTOM-*
         |
         +-- patch changed watched source tree hash? (and gen < max_generations)
         |     YES --> bump to gen N+2, rebuild runtime + maintainer, re-run ALL checks
         |     NO  --> proceed to persist
         |
         +-- any build or blocking Vital/Extended/Custom gate failed?
         |     YES & rollback_on_gate_failure=true --> record failure, restore
         |           last_known_good_sha / last_known_good_generation,
         |           mark GATE-SELF-REBUILD-RERUN failed, block fork auto-merge!
         v
  [4. PERSIST]  write triage-state/<project>/runtime-manifest.json
                + emit DogfoodCycleReport JSON (validated by schemas/runtime-manifest.json.schema.json)
```

### Runtime Manifest (`triage-state/<project>/runtime-manifest.json`)
Validated by `schemas/runtime-manifest.json.schema.json`: `schema_version` (`"1.0"`), `project`, `runtime_name`, `generation` (`>= 0`), `installed_fork_sha`, `installed_source_hash`, `upstream_head_sha`, `last_built_at`, `status` (`unbuilt | ready | rebuilding | failed | rolled-back`), `last_known_good_sha`, `last_known_good_generation`. Initial repository state seeds all 7 pairs honestly at `generation: 0`, `status: "unbuilt"`, and `null` SHAs until a real build runs.

### CLI & Manual Workflow Dispatch
- Orchestrator CLI: `net.aikit.ossmaintainer.dogfood.DogfoodMainKt` (`--repo-root <dir> --project <id|all> --mode <detect-drift|selfcheck|rebuild-and-rerun|validate-configs> [--fork-dir <dir>] [--dry-run] [--output-json <path>]`).
- Language runners: `scripts/dogfood-jvm-runtime.sh`, `scripts/dogfood-ts-runtime.sh`, `scripts/dogfood-py-runtime.sh` (`--project <id|all> --mode <selfcheck|rebuild-and-rerun|codegraph-improve> [--fork-dir <dir>]`).
- GitHub Actions: `.github/workflows/multi-repo-maintainer.yml` (**`workflow_dispatch` only** — zero `cron`/`schedule` triggers) exposes `dogfood-selfcheck`, `self-rebuild-rerun`, and `register-studio-mcp` alongside `sync-fork`, `arcade-improve`, `bug-fix-scaffold`, and `cross-compare`.

## 5. AI Kit Studio MCP v2 & Inbound `oss-maintainer-mcp` Bridge

The same polyglot dogfooding, drift detection, self-rebuild, and cross-learning operations are exposed bidirectionally with AI Kit Studio (full specification in [`ECOSYSTEM.md`](ECOSYSTEM.md) §6):

- **Outbound (`StudioMcpHttpClient.kt` + `StudioCloudOAuthClient.kt`)**: Connects to `https://studio-api.ai-kit.net/mcp/v2` using 1-click Cloud OAuth PKCE (`/oauth/cloud/start` → `/oauth/verify/<id>` → `/oauth/cloud/poll`, `BP-M10` RAM-only token), enforces `studio_get_started` before `studio_search` / `studio_execute`, binds mandatory `(orgId, projectId)` scope (`ADR-025`), and never auto-confirms Fleet two-step `user_confirmation_required` actions.
- **Inbound (`OssMaintainerMcpServer.kt`)**: Serves `oss-maintainer-mcp` over stdio (`--mode serve-stdio`) or Streamable HTTP (`--mode serve-http`) with 6 tools (`osm.list_pairs`, `osm.detect_drift`, `osm.run_dogfood_selfcheck`, `osm.self_rebuild_rerun`, `osm.cross_compare`, `osm.query_lessons`).
- **Registration & `.mcp.json` emission**: `scripts/register-studio-mcp.sh` / `StudioMcpMainKt` persists the redacted receipt at `triage-state/studio-mcp-registration.json` (validated by `schemas/studio-mcp-registration.json.schema.json`) and emits `.mcp.json` wiring `oss-maintainer-mcp`, `rul-codegraph-mcp`, and `aikit-studio`.
