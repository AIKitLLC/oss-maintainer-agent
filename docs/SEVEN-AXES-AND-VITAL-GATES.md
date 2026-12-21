# Seven Mandatory Axes & Six Vital Gates

This document defines the deterministic review, evidence, gate, and merge-governance contract for `oss-maintainer-agent` across all registered upstream/fork pairs in [`registry.yaml`](../registry.yaml). Every claim must map to verifiable evidence (a test name, artifact field, schema-validated record, or commit SHA) — never an LLM judge.

## 1. The 7 Mandatory Axes

Every pull request (fork internal or upstream draft) and every PR review must complete all 7 axes in [`.github/PULL_REQUEST_TEMPLATE.md`](../.github/PULL_REQUEST_TEMPLATE.md):

| Axis | Question Answered | Concrete Evidence Expected |
| --- | --- | --- |
| **WHY** | What real defect, architectural smell, sync lag, or contributor/growth need motivates this change? | Upstream issue link (`owner/repo#<n>`), `M-SYNC-LAG` reading, ARCADE smell/cycle baseline, or real production audit reference (e.g., `AIKitLLC/embabel-agent#20`). |
| **SKY** | How does this change align with system scope, registered pair boundaries, and cross-framework learning? | Exact `registry.yaml` pair ID, target repo (fork vs read-only upstream), affected Guild channel(s), and confirmation that changes stay scoped to one concern / distinct module. |
| **Goals** | What measurable outcome defines done? | Concrete target deltas (e.g., `l2_cycles: -1`, `high_smells: -2`, `m_sync_lag_commits: -> 0`, or regression test green for `upstream#<n>`). |
| **Rules** | Which repository, org, and governance rules apply? | Compliance with root [`AGENTS.md`](../AGENTS.md), target per-fork `AGENTS.md`, language adapter conventions, Apache-2.0 header requirements, no unapproved dependencies, and honest AI-assisted disclosure. |
| **Gates** | Did all 6 Vital Gates (including all 4 Defect Invariants) pass on the exact head SHA? | Before → After → Delta table matching `triage-state/<project>/metrics.jsonl` (validated by [`schemas/metrics.jsonl.schema.json`](../schemas/metrics.jsonl.schema.json)), CI run links, and `decision-record.json` / Redteam verdict artifact paths. |
| **Arch** | What is the architectural impact at Level 1 (inter-module) and Level 2 (per-module FQN)? | ARCADE 2-level delta (`l1_spec_violations`, `l2_cycles`, `high_smells`, `balanced_architecture_score`), dependency direction (`api`/`spi` → `support`/`internal`), and `rulite-mcp` blast-radius notes when available. |
| **Sec** | Are secrets, supply chain, prompt-injection boundaries, and upstream write locks intact? | `secretsFound == 0`, no static PATs or credentials in diffs/logs, untrusted GitHub text treated as passive data, `WriteGuard` / upstream write block intact, and `tuannx` explicit approval recorded for any upstream action. |

## 2. The 12 Vital Gates, Extended Gates & Delta Rules

All **12 canonical Vital Gate IDs** (original 6 gate groups — including 4 Defect Invariants — plus 3 Wave 2 dogfood/`rul-codegraph` gates) **and** every configured blocking Custom/Extended gate must pass for a run record to set `all_vital_gates_passed: true`. Gate IDs match [`schemas/metrics.jsonl.schema.json`](../schemas/metrics.jsonl.schema.json) and [`registry.yaml`](../registry.yaml) verbatim.

| # | Canonical Gate ID | `metrics.jsonl` Key | What It Verifies | Pass / Delta Rule (Before → After) |
| --- | --- | --- | --- | --- |
| 1 | `GATE-BUILD-TEST` | `vital_gates.build_test` | Full build and test suite via the pair's language adapter | `after == true` and `passed == true`. No deleted tests, no skipped regressions introduced by the change. |
| 2 | `GATE-LINT-FORMAT` | `vital_gates.lint_format` | Lint and formatting via the pair's language adapter (see §3) | `after == true` and `passed == true`. Zero formatting drift or new lint errors. |
| 3 | `GATE-ARCADE-L1-L2` | `vital_gates.arcade_l1_l2` | Arcade 2-level architecture analysis: **L1** inter-module + 5-layer spec conformance; **L2** per-module FQN (`ARCADE_FQN_NAMES=1`) | `l1_spec_violations` after `== 0` (and delta `<= 0`); `l2_cycles` delta `<= 0`; `high_smells` delta `<= 0`; `balanced_architecture_score` (0–100) delta `>= 0.0`. |
| 4 | `GATE-ARCADE-ATTEST` | `vital_gates.arcade_attest` | [ArcadeAttest](https://github.com/arcade-red-team/arcade-attest) deterministic decision record (`decision-record.json`) and score report | `after.verdict == "pass"` (`warn` and `block` fail auto-merge eligibility), `score_delta >= 0` when a baseline exists, and non-empty `decision_record_path`. No on-chain/EAS features. |
| 5 | `GATE-REDTEAM-DOCTRINE` | `vital_gates.redteam_doctrine` | [Redteam Doctrine](https://github.com/AIKitLLC/redteam-doctrine) deterministic PR gate (`.github/workflows/redteam-doctrine.yml` pattern) | All four counters **must be zero** after the change: `unresolvedSymbols == 0`, `secretsFound == 0`, `unmappedClaims == 0`, `newSmells == 0`. |
| 6 | *Defect Invariants (4/4)* | `vital_gates.defect_invariants` | All 4 concrete runtime/audit defect invariants (§2.1) | `after == 4` and `passed == true`. Every individual invariant below must pass (`delta >= 0` when baseline exists). |
| 7 | `GATE-RUL-CODEGRAPH` | `vital_gates.rul_codegraph` | `rul-codegraph` MCP (`~/.local/bin/rulite-mcp`) Turn-1 blast-radius, lookup, and hub fan-out receipt (`codegraph-receipt.json`) | `passed == true`: `codegraph_calls >= min_codegraph_calls`, `max_affected_nodes <= max_blast_radius_nodes`, and hub fan-out delta non-regressing. See [`POLYGLOT-DOGFOOD-AND-CODEGRAPH.md`](POLYGLOT-DOGFOOD-AND-CODEGRAPH.md). |
| 8 | `GATE-DOGFOOD-SELFHOST` | `vital_gates.dogfood_selfhost` | Native polyglot maintainer self-host smoke/selfcheck (`run_maintainer_selfcheck`) against the pair's fork runtime | `after == true` and `passed == true`. |
| 9 | `GATE-SELF-REBUILD-RERUN` | `vital_gates.self_rebuild_rerun` | Autonomous Detect → Build New Runtime (`gen N → N+1`) → Self-Re-Run loop (`generation_before`, `generation_after`, `rebuilt`, `rerun_passed`) | `rerun_passed == true` and `passed == true`; any build or gate failure triggers fail-closed rollback to `last_known_good_sha` / `last_known_good_generation` and blocks auto-merge. |

### 2.1 The 4 Defect Invariants (Vital Gate Group #6)

Derived from real production audits (such as `AIKitLLC/embabel-agent#20`) and required on every fix plan, PR review, and replay evaluation:

| Canonical Gate ID | `metrics.jsonl` Key | Invariant | Pass Criterion |
| --- | --- | --- | --- |
| `GATE-DEFECT-PERSISTENCE-SYMMETRY` | `persistence_restore_symmetry` | **Persistence / Restore Symmetry** | Snapshot and restore audit all sibling fields and downstream consumers (`cost`, `embeddingCost`, `tokens/usage`, `timestamp`, `activeProcessIds`, `EmbabelMetricsEventListener`, `EarlyTerminationPolicy` or framework equivalents) so suspend/resume never silently resets a sibling budget or metric. |
| `GATE-DEFECT-MULTIPASS-GUARD` | `multi_pass_n_plus_1_guard` | **Multi-Pass / N+1 Query Guard** | No method invokes recursive/repository lookups (e.g., `childProcesses()` / `findByParentId()`) multiple times per evaluation pass across cost aggregation or termination checks. |
| `GATE-DEFECT-EXCEPTION-CONTRACT` | `exception_contract_consistency` | **Exception Contract Consistency** | Domain persistence and validation failures throw typed domain exceptions (e.g., `AgentProcessPersistenceException`), never raw `IllegalArgumentException` or swallowed errors, so persistence error handlers catch corrupted state consistently. |
| `GATE-DEFECT-OBSERVABILITY-TRAJECTORY` | `observability_trajectory_capture` | **Observability & Trajectory Capture** | Checkpoint, restore, and failure paths emit structured logs/events plus opt-in, PII-redacted trajectory fields (`trace_id`, `process_id`, `checkpoint_version`, `turn_index`, `prompt_hash`, `parse_status`, `retry_of`, `reward`) compatible with replay evaluation (`deploy/colab/eval_maintainer_replay.py`). |

### 2.2 Extended Blocking Gates & Custom Runtime Gates

Declared in [`registry.yaml`](../registry.yaml) and per-pair `maintainers/<project>/maintainer.yaml` (full catalog in [`POLYGLOT-DOGFOOD-AND-CODEGRAPH.md`](POLYGLOT-DOGFOOD-AND-CODEGRAPH.md)):

| Category | Canonical ID / Pattern | `metrics.jsonl` Key | Purpose |
| --- | --- | --- | --- |
| **Extended Blocking** | `GATE-PUBLIC-API-COMPAT` | `extended_gates.public_api_compat` | Public/binary API compatibility across exported symbols, Kotlin `typealias` Java callers, TS barrel exports, and Python `__all__`. |
| **Extended Blocking** | `GATE-SUPPLYCHAIN-HYGIENE` | `extended_gates.supplychain_hygiene` | No unapproved deps, SHA-pinned Actions, license headers, and credential-scrubbed MCP/subprocess environments. |
| **Custom Runtime** | `GATE-CUSTOM-<PROJECT>-<CHECK>` | `custom_gates[]` | Framework-specific blocking/advisory checks (`^GATE-CUSTOM-[A-Z0-9-]+$`) configured per fork in `maintainer.yaml` (`embabel-agent`, `spring-ai`, `adk-java`, `cloudflare-agents`, `openbot`, `wayflow`, `agent-spec`). |

### 2.3 Delta Semantics

- **First run (`before == null`)**: Valid only for initial `baseline` registration records; `delta` is `null`. Baseline records verify current state and do not establish auto-merge eligibility (`fork_auto_merge_eligible: false`).
- **Boolean gates** (`GATE-BUILD-TEST`, `GATE-LINT-FORMAT`, Defect Invariants, `GATE-DOGFOOD-SELFHOST`, extended/custom gates): Record `before`, `after`, `delta` (e.g. `false->true`, `true->true`, or integer delta for `defect_invariants.after - defect_invariants.before`), and `passed`.
- **Numeric gates** (`GATE-ARCADE-L1-L2`, `GATE-ARCADE-ATTEST`, `GATE-REDTEAM-DOCTRINE`, `GATE-RUL-CODEGRAPH`): Compute `delta = after - before` strictly on each field. Any regression on L1 spec violations, L2 cycles, high smells, `balanced_architecture_score`, Redteam counters, or MCP thresholds marks `passed: false` and sets `all_vital_gates_passed: false`.
- **Self-Rebuild Generation Gate** (`GATE-SELF-REBUILD-RERUN`): Records `generation_before`, `generation_after`, `rebuilt`, and `rerun_passed`.
- **Atomic Head-SHA Binding**: All gate results for a PR must be measured against the exact same PR head SHA. A new push invalidates prior gate results.

## 3. Language Adapters (Gates #1–#3)

Adapters are declared in [`registry.yaml`](../registry.yaml) and executed deterministically per pair (with optional per-pair `adapter_overrides` when a repo uses native tooling):

| Adapter | Language Family | Default Build & Test (`GATE-BUILD-TEST`) | Default Lint & Format (`GATE-LINT-FORMAT`) | Arcade Language (`GATE-ARCADE-L1-L2`) |
| --- | --- | --- | --- | --- |
| `jvm-kotlin` | `JVM` | `mvn -B -ntp verify` (JDK 21) | `mvn -B -ntp spotless:check` | `kotlin` (L1 Maven modules + L2 FQN) |
| `jvm-java` | `JVM` | `mvn -B -ntp verify` (JDK 21) | `mvn -B -ntp spotless:check` | `java` (L1 Maven modules + L2 FQN) |
| `typescript` | `TS` | `pnpm test` | `pnpm exec eslint . && pnpm exec prettier --check .` | `typescript` (L1 workspace modules + L2 FQN) |
| `python` | `PY` | `pytest` | `ruff check . && ruff format --check .` | `python` (L1 packages + L2 FQN) |

Verified `adapter_overrides` in [`registry.yaml`](../registry.yaml): `spring-ai` (`./mvnw -B -ntp verify`, `./mvnw -B -ntp spring-javaformat:validate`), `adk-java` (`./mvnw -B -ntp verify`), `cloudflare-agents` (`pnpm exec oxlint && pnpm exec oxfmt --check`), and `openbot` (`bun test`, `bun x biome check .` — uses `bun.lock` / `biome.json`, not `pnpm`).

## 4. `M-SYNC-LAG` Measurement & Persistence

For `sync/upstream-*` branches (and recorded on every run in `triage-state/<project>/metrics.jsonl`), sync lag tracks how far the fork default branch trails the upstream default branch:

| Field (`metrics.jsonl` → `sync_lag`) | Type | Definition |
| --- | --- | --- |
| `m_sync_lag_commits` | integer `>= 0` | Number of commits on upstream's default branch absent from fork's default branch (`git compare` / behind count). |
| `m_sync_lag_hours` | number `>= 0` | Hours elapsed since the oldest missing upstream commit (or `0` when `m_sync_lag_commits == 0`). |
| `upstream_head_sha` | string (7–40 hex) | Exact upstream default-branch head SHA at measurement time. |
| `fork_head_sha` | string (7–40 hex) | Exact fork default-branch head SHA at measurement time. |

All records are appended as one JSON object per line to `triage-state/<project>/metrics.jsonl` and validated against [`schemas/metrics.jsonl.schema.json`](../schemas/metrics.jsonl.schema.json).

**Honesty & Anti-Fabrication Rule (`unmappedClaims == 0`)**: Never append synthetic PR numbers, guessed SHAs, or placeholder benchmark scores to `metrics.jsonl`. An empty `metrics.jsonl` (0 lines) is valid until a real measurement runs.

## 5. Merge & Trigger Governance

| Scope | Branch Pattern | Automation Policy | Required Conditions |
| --- | --- | --- | --- |
| **Fork internal auto-PRs** | `auto/arcade-*`, `auto/fix-*` | Auto-merge on the **fork only** is allowed | `all_vital_gates_passed == true` (**100% of all 12 Vital Gates** + all blocking Extended/Custom gates) AND `fork_auto_merge_eligible == true` AND target repo is a registered fork (never upstream). Existing `ForkPrReviewMergeAgent` / `.github/workflows/arcade-speed-loop.yml` additionally enforce same-repo PR, allowed author, diff bounds, Apache-2.0 header on new Kotlin files, and exact-SHA CI completion. |
| **Fork sync & issue-fix PRs** | `sync/upstream-*`, `fix/issue-<n>-<slug>` | No auto-merge; human review & merge on fork | All 12 Vital Gates recorded with before → after deltas and `M-SYNC-LAG` (for sync branches). |
| **Upstream PRs, issues, comments** | Any | **NEVER automated** | Always require explicit owner (`tuannx`) approval (and named human DCO sign-off where required by upstream). Hard-blocked in `WriteGuard` and `scripts/maintainer-pair-runner.sh`. |

### Workflow Trigger Policy

- **Manual `workflow_dispatch` only**: Multi-repo workflows (`.github/workflows/multi-repo-maintainer.yml`) must use `on: workflow_dispatch` only. `schedule` / `cron` triggers are **disabled** unless explicitly requested by the owner (`tuannx`).
- **Legacy `embabel-agent` workflows**: Existing single-repo workflows (such as `.github/workflows/arcade-speed-loop.yml` and `.github/workflows/arcade-optimizer.yml`, documented in [`docs/ARCADE-LOOP.md`](ARCADE-LOOP.md)) are retained untouched for continuity; do not add new cron/schedule triggers anywhere without explicit owner approval.
