# Cross-Learning Taxonomy, Schemas & Guild Channels

This document standardizes how `oss-maintainer-agent` registers upstream/fork pairs, links issues/PRs/lessons bidirectionally across repositories, and routes verified engineering lessons between language-specific and cross-framework Guild channels.

The single Source of Truth (SSOT) for registered pairs, adapters, and Guild membership is [`registry.yaml`](../registry.yaml).

## 1. Registered Pairs (7 Pairs Across JVM, TypeScript & Python)

| Pair ID | Upstream Repo | Fork Repo | Adapter | Language Family | Guild Channel | Notes |
| --- | --- | --- | --- | --- | --- | --- |
| `embabel-agent` | `embabel/embabel-agent` | `AIKitLLC/embabel-agent` | `jvm-kotlin` | `JVM` | `OSS/Agent-Harness Guild (JVM+Cross)` | Gold reference pair (`reference_pair: true`); fork adds `architecture.spec.json`, `.arcade-attest`, `.redteam`, `scripts/`, `AGENTS.md`. |
| `spring-ai` | `spring-projects/spring-ai` | `AIKitLLC/spring-ai` | `jvm-java` | `JVM` | `OSS/Agent-Harness Guild (JVM+Cross)` | Active open target: `spring-projects/spring-ai#7661` (`ToolCallingAdvisor` drops multi-block `SystemMessage`). `#7510` (`SessionMemoryAdvisor` empty-stream context loss) closed `2026-12-02T12:12:08Z` and excluded. Uses `./mvnw` + `spring-javaformat:validate`; fork Issues disabled. |
| `adk-java` | `google/adk-java` | `AIKitLLC/adk-java` | `jvm-java` | `JVM` | `OSS/Agent-Harness Guild (JVM+Cross)` | Uses `./mvnw`; license headers checked via `license-checks.xml` and `java.header`. |
| `cloudflare-agents` | `cloudflare/agents` | `AIKitLLC/agents` | `typescript` | `TS` | `OSS/Agent-Harness Guild (TS+Py+Cross)` | `pnpm` workspace (`nx`); lint/format override: `oxlint` / `oxfmt`. |
| `openbot` | `openbot-hub/openbot` | `AIKitLLC/openbot` | `typescript` | `TS` | `OSS/Agent-Harness Guild (TS+Py+Cross)` | Uses `bun` (`bun.lock`, no `pnpm-lock.yaml`) and `biome` (`bun test`, `bun x biome check .`). |
| `wayflow` | `oracle/wayflow` | `AIKitLLC/wayflow` | `python` | `PY` | `OSS/Agent-Harness Guild (TS+Py+Cross)` | Python agent workflow pair (`pyproject.toml`, `requirements-dev.txt`; no `.github/` or root `AGENTS.md`). |
| `agent-spec` | `oracle/agent-spec` | `AIKitLLC/agent-spec` | `python` | `PY` | `OSS/Agent-Harness Guild (TS+Py+Cross)` | Multi-language spec repo (`pyagentspec/`, `tsagentspec/`); security rules in `bandit.yaml`. |

Upstream repositories are strictly read-only for automation. All writes, branches, and auto-PRs target registered forks only, and any upstream proposal requires explicit owner (`tuannx`) approval (see [`SEVEN-AXES-AND-VITAL-GATES.md`](SEVEN-AXES-AND-VITAL-GATES.md)).

## 2. Canonical ID Taxonomy

All IDs are validated by JSON Schema regexes in [`schemas/`](../schemas/) and Kotlin validators in `src/main/kotlin/net/aikit/ossmaintainer/learning/`.

| Entity | Format | Regex | Purpose |
| --- | --- | --- | --- |
| **Problem ID** | `PROB-<JVM\|TS\|PY\|ALL>-<PATTERN>` | `^PROB-(JVM\|TS\|PY\|ALL)-[A-Z0-9-]+$` | Identifies a recurring defect or architectural failure pattern. `ALL` denotes cross-framework applicability. |
| **Gate ID** | `GATE-<NAME>` | `^GATE-[A-Z0-9-]+$` | Identifies a deterministic Vital Gate or Defect Invariant that detects/prevents the problem. |
| **Lesson ID** | `LESSON-<NAME>` | `^LESSON-[A-Z0-9-]+$` | Identifies a reusable invariant + detection signal + fix pattern in `lessons.json`. |
| **Xref ID** | `XREF-<NAME>` | `^XREF-[A-Z0-9-]+$` | Unique record ID for a bidirectional entry in `xref-index.json`. |

### 2.1 Canonical Cross-Framework Problem IDs (`PROB-ALL-*`)

| Problem ID | Pattern Summary | Typical Linked Gate ID(s) |
| --- | --- | --- |
| `PROB-ALL-CONTEXT-DROP` | Silent loss of conversation/agent state, tool context, or metadata across turns, checkpoints, or handoffs | `GATE-BUILD-TEST`, `GATE-DEFECT-PERSISTENCE-SYMMETRY` |
| `PROB-ALL-EMPTY-STREAM` | Streaming response completes silently with empty payload/chunks or drops terminal error events | `GATE-BUILD-TEST`, `GATE-DEFECT-OBSERVABILITY-TRAJECTORY` |
| `PROB-ALL-PERSISTENCE-ASYMMETRY` | Suspend/resume or snapshot/restore drops or resets sibling budgets, token usage, timestamps, or listener state | `GATE-DEFECT-PERSISTENCE-SYMMETRY` |
| `PROB-ALL-MULTIPASS-NPLUS1` | Evaluation/cost/termination paths re-query child subtrees or repositories multiple times per pass | `GATE-DEFECT-MULTIPASS-GUARD` |
| `PROB-ALL-EXCEPTION-DRIFT` | Domain persistence/validation failures throw raw generic exceptions instead of typed domain exceptions | `GATE-DEFECT-EXCEPTION-CONTRACT` |
| `PROB-ALL-TRAJECTORY-GAP` | Missing structured, PII-redacted trace/checkpoint/retry fields needed for replay evaluation | `GATE-DEFECT-OBSERVABILITY-TRAJECTORY` |

### 2.2 Lesson Scope Enum

Each lesson in `lessons.json` declares exactly one `scope`:

| Scope | Meaning | Routing |
| --- | --- | --- |
| `project` | Specific to one repository's internals or build layout (e.g., an `embabel-agent` module boundary rule) | Routed to that project's Guild channel only. |
| `lang` | Applies across a single language family (`PROB-JVM-*`, `PROB-TS-*`, or `PROB-PY-*`) | Routed to the matching language Guild (`JVM+Cross` for `JVM`; `TS+Py+Cross` for `TS`/`PY`). |
| `cross-framework` | Applies across multiple agent frameworks regardless of language (paired with `PROB-ALL-*`) | Routed to **both** Guild channels (`JVM+Cross` and `TS+Py+Cross`). |

## 3. State Layout & JSON Schemas

Per-pair state lives under `triage-state/<project>/` and per-pair customization lives under `maintainers/<project>/` for all 7 pair IDs. Every file conforms to its Draft 2020-12 JSON Schema under `schemas/`:

| Artifact Path | Validating Schema | Purpose |
| --- | --- | --- |
| `registry.yaml` | `schemas/registry.yaml.schema.json` | SSOT for all 7 pairs, language adapters, Guild channels, 12 Vital Gates, extended/custom gates, `rul_codegraph_mcp`, `self_dogfood_policy`, branch patterns, and merge policy. |
| `maintainers/<project>/maintainer.yaml` | `schemas/maintainer-config.yaml.schema.json` | Customizable per-fork dogfood lifecycle commands, `rul-codegraph` MCP settings, thresholds, and `GATE-CUSTOM-*` gates (see [`POLYGLOT-DOGFOOD-AND-CODEGRAPH.md`](POLYGLOT-DOGFOOD-AND-CODEGRAPH.md)). |
| `triage-state/<project>/runtime-manifest.json` | `schemas/runtime-manifest.json.schema.json` | Current built runtime generation, installed fork SHA, watched-tree SHA-256 hash, status (`unbuilt\|ready\|rebuilding\|failed\|rolled-back`), and `last_known_good_*` rollback pointers. |
| `triage-state/<project>/benchmarks/codegraph-receipt.json` | `schemas/codegraph-receipt.json.schema.json` | Deterministic `rul-codegraph` MCP (`rulite-mcp`) receipt backing `GATE-RUL-CODEGRAPH`. |
| `triage-state/<project>/metrics.jsonl` | `schemas/metrics.jsonl.schema.json` | Append-only JSONL run records containing `sync_lag` (`M-SYNC-LAG`), all 12 Vital Gates (with `before`/`after`/`delta`/`passed`), optional `extended_gates`/`custom_gates`, `all_vital_gates_passed`, and `fork_auto_merge_eligible`. |
| `triage-state/<project>/lessons.json` | `schemas/lessons.json.schema.json` | Catalog of `project`, `lang`, and `cross-framework` lessons (`lesson_id`, `problem_id`, `gate_ids`, `scope`, `title`, `invariant`, `detection_signal`, `fix_pattern`, `applicable_projects`, `evidence`). |
| `triage-state/<project>/xref-index.json` | `schemas/xref-index.json.schema.json` | Bidirectional cross-reference index linking upstream issues, fork PRs, ARCADE PRs, `PROB-*`, `GATE-*`, and `LESSON-*` IDs. |
| `triage-state/<project>/benchmarks/` | *(artifact directory)* | Reproducible benchmark outputs pinned to commit SHAs and workloads (`.gitkeep` until real runs occur). |

### 3.1 Bidirectional Linking in `xref-index.json`

Every entry in `triage-state/<project>/xref-index.json` connects the full lifecycle bidirectionally:

```text
upstream#<issue>  <-->  fork PR  <-->  Arcade PR  <-->  PROB-*  <-->  GATE-*  <-->  lessons.json (LESSON-*)
```

Key integrity rules:
1. Every `lesson_id` referenced in `xref-index.json` must exist in that project's `lessons.json` or in a shared `cross-framework` lesson across the harness.
2. Every `problem_id` and `gate_id` must match the canonical regexes (`PROB-<JVM|TS|PY|ALL>-*`, `GATE-*`) and align with the linked lesson's `problem_id` and `gate_ids`.
3. `upstream_issue` must follow `owner/repo#<n>` (or `null`, in which case `issue_state` must be `"n/a"`).
4. Closed upstream issues (such as `spring-projects/spring-ai#7510`) must carry `issue_state: "closed"` and `status` in `["historical", "fork-merged"]` — never an active open target status (`tracked`, `repro-ready`, `fork-pr-open`, `awaiting-tuannx-upstream-approval`).
5. Allowed `status` values: `tracked` → `repro-ready` → `fork-pr-open` → `fork-merged` → `awaiting-tuannx-upstream-approval`, plus `historical` (for closed upstream issues retained as provenance/lesson evidence).
6. Zero fabricated links (`unmappedClaims == 0`): do not populate `fork_prs` or `arcade_prs` with placeholder numbers. Use empty arrays (`[]`) until real PRs exist, and cite non-PR SSOT provenance in the optional `sources` array when needed.

## 4. Two Overlapping Guild Channels

Cross-framework learning uses two Guild channels that intentionally **overlap** on `cross-framework` / `PROB-ALL-*` lessons while keeping language-specific lessons isolated:

| Guild Channel | Included Pairs | Included Lesson Scopes & Problem Prefixes |
| --- | --- | --- |
| **`OSS/Agent-Harness Guild (JVM+Cross)`** | `embabel-agent`, `spring-ai`, `adk-java` | `project` (JVM pairs), `lang` (`PROB-JVM-*`), **plus** all `cross-framework` / `PROB-ALL-*` |
| **`OSS/Agent-Harness Guild (TS+Py+Cross)`** | `cloudflare-agents`, `openbot`, `wayflow`, `agent-spec` | `project` (TS/PY pairs), `lang` (`PROB-TS-*`, `PROB-PY-*`), **plus** all `cross-framework` / `PROB-ALL-*` |

```text
  [JVM Pairs: embabel-agent, spring-ai, adk-java]
          |
          +--> PROB-JVM-* / project lessons --> JVM+Cross Guild
          |
          +--> PROB-ALL-* / cross-framework --> BOTH Guilds (overlap bridge)
          |
          +--> PROB-TS-*, PROB-PY-* / project -> TS+Py+Cross Guild
          |
  [TS/PY Pairs: cloudflare-agents, openbot, wayflow, agent-spec]
```

## 5. Deterministic Aggregation & CLI

Cross-framework comparison, state validation, and Guild digest generation are executed deterministically (lexicographically sorted keys, IDs, and project lists for byte-for-byte repeatable output) via:

- Cross-learning CLI: `net.aikit.ossmaintainer.learning.CrossLearningMainKt` (`--repo-root <dir>`, `--project <id|all>`, `--mode <cross-compare|validate-state|evaluate-gates>`, `--output-json <file>`, `--output-md <file>`)
- Dogfood & self-rebuild CLI: `net.aikit.ossmaintainer.dogfood.DogfoodMainKt` (`--repo-root <dir>`, `--project <id|all>`, `--mode <detect-drift|selfcheck|rebuild-and-rerun|validate-configs>`, `--fork-dir <dir>`, `--dry-run`, `--output-json <path>`)
- Runner scripts: `scripts/maintainer-pair-runner.sh`, `scripts/dogfood-jvm-runtime.sh`, `scripts/dogfood-ts-runtime.sh`, `scripts/dogfood-py-runtime.sh` (invoked manually via `.github/workflows/multi-repo-maintainer.yml` using `workflow_dispatch` only)
