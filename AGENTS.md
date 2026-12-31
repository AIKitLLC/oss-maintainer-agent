# Agents

This repository is a multi-repo maintainer agent and cross-framework learning harness for open-source agent forks, built on Embabel (Apache-2.0).

## Source of Truth (SSOT)

1. **`registry.yaml`** — single source of truth for all 7 registered upstream/fork pairs (`embabel-agent`, `spring-ai`, `adk-java`, `cloudflare-agents`, `wayflow`, `agent-spec`, `openbot`), language adapters, Guild channels, branch patterns, 12 Vital Gates, extended/custom gates, `rul_codegraph_mcp`, `self_dogfood_policy`, `studio_mcp`, unified default `llm_provider` (`deepseek` / `deepseek-flash` on `https://api.deepseek.com/v1`), and merge policy.
2. **`maintainers/<project>/maintainer.yaml`** — customizable per-fork dogfood lifecycle config, `rul-codegraph` MCP settings, `llm_provider` (`deepseek-flash`, `DEEPSEEK_API_KEY`, `OSM_DEEPSEEK_MODELS`, `max_output_tokens: 262144`, `omit_json_object_response_format: true`), thresholds, and `GATE-CUSTOM-*` checks.
3. **`triage-state/<project>/`** and **`triage-state/studio-mcp-registration.json`** — per-pair state (`metrics.jsonl`, `lessons.json`, `xref-index.json`, `runtime-manifest.json`, `benchmarks/` including `codegraph-receipt.json`) plus redacted Studio MCP registration receipt. Never commit fabricated PR numbers, SHAs, benchmark scores (`unmappedClaims == 0`), or tokens.
4. **`schemas/`** — **8** Draft 2020-12 JSON Schemas validating state, configs, registration, and registry (`registry.yaml.schema.json`, `maintainer-config.yaml.schema.json`, `runtime-manifest.json.schema.json`, `codegraph-receipt.json.schema.json`, `metrics.jsonl.schema.json`, `lessons.json.schema.json`, `xref-index.json.schema.json`, `studio-mcp-registration.json.schema.json`).
5. **Per-fork `AGENTS.md`** — target repository-specific rules win on local implementation details inside that fork.
6. **Governance & taxonomy docs** — [`docs/SEVEN-AXES-AND-VITAL-GATES.md`](docs/SEVEN-AXES-AND-VITAL-GATES.md), [`docs/CROSS-LEARNING-TAXONOMY.md`](docs/CROSS-LEARNING-TAXONOMY.md), [`docs/POLYGLOT-DOGFOOD-AND-CODEGRAPH.md`](docs/POLYGLOT-DOGFOOD-AND-CODEGRAPH.md), [`docs/ECOSYSTEM.md`](docs/ECOSYSTEM.md), [`docs/FREE_LLM.md`](docs/FREE_LLM.md), and [`.github/PULL_REQUEST_TEMPLATE.md`](.github/PULL_REQUEST_TEMPLATE.md).

## Merge, Upstream & Trigger Governance

This section explicitly reconciles fork automation (`.github/workflows/arcade-speed-loop.yml` and `ForkPrReviewMergeAgent`) with strict upstream read-only safety:

1. **Fork Internal Policy (`auto/arcade-*`, `auto/fix-*`)**: Auto-merge on a registered **fork** repository is allowed **ONLY** when **100% of the 12 Vital Gates and all blocking Extended/Custom gates pass** (`all_vital_gates_passed == true` and `fork_auto_merge_eligible == true`), all checks pass on the exact head SHA, and the `ForkPrReviewMergeAgent` policy gates pass (same-repo fork PR, allowed author, diff limits, Apache-2.0 header on new Kotlin files, no secrets, no deleted tests). Fork `sync/upstream-*` and `fix/issue-<n>-<slug>` PRs require human review and merge on the fork.
2. **Upstream Policy**: Upstream PRs, issues, and comments are **NEVER automated**. Every upstream write or proposal requires explicit project-owner (**`tuannx`**) approval (plus named human DCO sign-off where required). Agents never push to, comment on, label, close, or merge upstream repositories.
3. **Workflow Trigger Policy**: New and multi-repo workflows (including `.github/workflows/multi-repo-maintainer.yml`) must use **manual `workflow_dispatch` only**. `cron` / `schedule` triggers are disabled unless explicitly requested by `tuannx`. Existing legacy `embabel-agent` workflows remain intact as documented in [`docs/ARCADE-LOOP.md`](docs/ARCADE-LOOP.md) and [`docs/HOSTED-DRYRUN.md`](docs/HOSTED-DRYRUN.md).
4. **AI Kit Studio MCP Policy (`BP-M10`, `ADR-025`)**: Outbound Studio MCP v2 auth uses 1-click PKCE Cloud OAuth (`/oauth/cloud/start` → `/oauth/cloud/poll`) with RAM-only tokens (never written to disk/logs); every registered resource carries mandatory `(orgId, projectId)` scope (zero orphans); Fleet `user_confirmation_required` responses are surfaced and never auto-confirmed (see [`docs/ECOSYSTEM.md`](docs/ECOSYSTEM.md) §6).
5. **Target → Self-Update Fallback Policy**: When an autonomous optimizer run (`.github/workflows/arcade-optimizer.yml`) finishes with `opened_prs == 0` on a target fork (e.g., all target candidates are in cooldown or no eligible target tasks were discovered), the workflow evaluates `SelfUpdateFallbackPolicy` (`net.aikit.ossmaintainer.harness.SelfUpdateFallbackMain`) and transitions into the self-update flow on `AIKitLLC/oss-maintainer-agent` (`--goal=performance --max-tasks=1 --open-pr`, or read-only `DogfoodMainKt --mode=selfcheck --dry-run` in dry-run mode). Mandatory safety and anti-loop guards always apply: (a) skip if `opened_prs > 0`, (b) honor `OSM_KILL` / `.osm-kill`, (c) skip if `target_repo == AIKitLLC/oss-maintainer-agent` or `is_self_fallback == true`, (d) skip if an automated self-update PR (`auto/*` or `self-update/*`) is already open (`cap = 1`), and (e) **owner-only merge** on `AIKitLLC/oss-maintainer-agent` (self-update PRs are never auto-merged). Every run reports target repo, opened PRs, target no-op reason, self-update fallback status/PR links, and accurate `Prompt Cache Hit Rate` to living Issue `#91`.

## Review Doctrine, 7 Axes & 12 Vital Gates

Pull-request review follows the public ArcadeAttest review loop (https://github.com/arcade-red-team/arcade-attest, MIT License, Copyright (c) 2026 Tony Nguyen), pinned at commit `1ee3049faa6b3b6dfc5f5cf1cab5ad0d32006964`. The analyzer is arcade-agent (https://github.com/arcade-agent/arcade-agent, MIT License, Copyright (c) 2026 Duc Le); `.github/workflows/arcade-agent-analysis.yml` pins `v0.4.2` (`2d26423c085b1e9e7cc678bdbc393c31a64b6240`), and the newest cited upstream release is `v0.5.0` (`21e8bec92e5dfd4320bf429d2a6b8e82816f72b9`).

The verdict is `pass`, `warn`, or `block`. Every claim must map to evidence: a test name, an artifact field, or a commit SHA. No LLM judge. This repository does not use ArcadeAttest's on-chain or EAS features.

The organization-wide wording for the same review doctrine is kept in the public AIKitLLC/.github repository (https://github.com/AIKitLLC/.github). Prefer `AGENTS.md` on that repository's default branch when the file is present. This file adds repository-specific rules and wins on conflict.

Every PR and review must complete:

- **7 Mandatory Axes**: `WHY`, `SKY`, `Goals`, `Rules`, `Gates`, `Arch`, `Sec` (see [`docs/SEVEN-AXES-AND-VITAL-GATES.md`](docs/SEVEN-AXES-AND-VITAL-GATES.md) and [`.github/PULL_REQUEST_TEMPLATE.md`](.github/PULL_REQUEST_TEMPLATE.md)).
- **12 Canonical Vital Gates** (before → after delta recorded in `triage-state/<project>/metrics.jsonl`):
  1. `GATE-BUILD-TEST` — Build & test pass via language adapter.
  2. `GATE-LINT-FORMAT` — Lint/format pass via language adapter (JVM: Maven/Spotless or pair override; TypeScript: pnpm/eslint/prettier or `oxlint`/`oxfmt`/`biome`; Python: pytest/ruff).
  3. `GATE-ARCADE-L1-L2` — Arcade 2-level analysis (L1 inter-module + 5-layer spec; L2 per-module FQN: cycles, high smells, `BalancedArchitectureScore`).
  4. `GATE-ARCADE-ATTEST` — ArcadeAttest (`decision-record.json`, verdict `pass`).
  5. `GATE-REDTEAM-DOCTRINE` — Redteam Doctrine (`0 unresolvedSymbols`, `0 secretsFound`, `0 unmappedClaims`, `0 newSmells`).
  6. **4 Defect Invariants** (`4/4` required): `GATE-DEFECT-PERSISTENCE-SYMMETRY`, `GATE-DEFECT-MULTIPASS-GUARD`, `GATE-DEFECT-EXCEPTION-CONTRACT`, `GATE-DEFECT-OBSERVABILITY-TRAJECTORY`.
  7. `GATE-RUL-CODEGRAPH` — `rul-codegraph` MCP (`~/.local/bin/rulite-mcp`) Turn-1 blast-radius & lookup receipt (`codegraph-receipt.json`).
  8. `GATE-DOGFOOD-SELFHOST` — Native polyglot maintainer self-host check (`run_maintainer_selfcheck`).
  9. `GATE-SELF-REBUILD-RERUN` — Autonomous Detect → Build New Runtime (`gen N → N+1`) → Self-Re-Run with fail-closed rollback on failure.
- **Extended & Custom Runtime Gates**: `GATE-PUBLIC-API-COMPAT`, `GATE-SUPPLYCHAIN-HYGIENE`, and per-pair `GATE-CUSTOM-*` checks declared in `maintainers/<project>/maintainer.yaml` (see [`docs/POLYGLOT-DOGFOOD-AND-CODEGRAPH.md`](docs/POLYGLOT-DOGFOOD-AND-CODEGRAPH.md)).
- **Cross-Learning Taxonomy & Guilds**: Use `PROB-<JVM|TS|PY|ALL>-<PATTERN>`, `GATE-<NAME>`, `LESSON-<NAME>`, `scope: project | lang | cross-framework`, and bidirectional `xref-index.json` links across `OSS/Agent-Harness Guild (JVM+Cross)` and `OSS/Agent-Harness Guild (TS+Py+Cross)` (see [`docs/CROSS-LEARNING-TAXONOMY.md`](docs/CROSS-LEARNING-TAXONOMY.md)).

## Score Optimization Across Target Forks

Every fix plan or fork PR proposed by this agent must follow the target fork's deterministic score gates (no LLM judge) and leave the repository strictly equal or healthier than baseline:

1. **Zero regression on Level 1 (Inter-Module)**: keep `0` inter-module cycles, `0` layer/forbid/unmapped conformance errors across all real modules (`ARCADE_RECOVERY_MODE=maven-modules` for Maven/JVM).
2. **Optimize Level 2 (Per-Module FQN)**: avoid adding any new intra-module FQN package cycle or `high`-severity smell; prefer one-way `api`/`spi` -> `support`/`internal` package dependencies and opportunistically reduce smells in touched modules without breaking binary compatibility.
3. **Deterministic evidence in every PR**: record before/after ARCADE 2-level FQN deltas, Redteam Doctrine verdict (`AIKitLLC/redteam-doctrine`), `M-SYNC-LAG` (when syncing), and exact language-adapter test results.

## WHY & Proactive Growth Mandate

Beyond defensive fork hygiene, `oss-maintainer-agent` actively accelerates open-source project momentum on owned/org repositories (`AIKitLLC/*`, `tuannx/*`) while keeping third-party upstream repositories strictly read-only until explicit `tuannx` approval:

1. **Proactive Issue Generation & Contributor Welcoming**: Proactively create clear, well-scoped, evidence-backed issues (labeled `good first issue`, `help wanted`, `agent-welcome` as appropriate) with concrete reproduction/test commands and acceptance criteria, and warmly welcome both human and AI contributors to grow the project community.
2. **Proactive Benchmarks & Competitive ARCADE Measurement**: Proactively design, run, and publish reproducible performance benchmarks and deterministic **ARCADE 2-level FQN** architectural health scores (`Level 1` inter-module + `Level 2` per-module FQN) comparing longitudinal improvement over time and against peer/competing repositories. Every number must cite exact commit SHAs, workloads, and reproducible commands (no LLM judge).
3. **Proactive Wiki Synthesis & Breakthrough Progress Articles**: Proactively author and maintain GitHub Wiki syntheses and technical articles documenting verified architectural, performance, and reliability breakthroughs — including autonomously driven wins — with clear provenance, before/after deltas, reproducible evidence, and honest AI-assisted disclosure.

## Defect Detection & Review Invariants

Every fix plan, PR review, and replay evaluation MUST check these concrete defect invariants (derived from real production audits such as `AIKitLLC/embabel-agent#20`):

1. **Persistence / Restore Symmetry (`GATE-DEFECT-PERSISTENCE-SYMMETRY`)**: Any change to snapshot/restore state must audit sibling fields and downstream consumers (`cost`, `embeddingCost`, `tokens/usage`, `timestamp`, `activeProcessIds`, `EmbabelMetricsEventListener`, `EarlyTerminationPolicy`) so suspend/resume never silently resets a sibling budget or metric.
2. **Multi-Pass / N+1 Query Guard (`GATE-DEFECT-MULTIPASS-GUARD`)**: Flag methods invoking `childProcesses()` / `findByParentId()` or repository queries multiple times per evaluation (e.g., 3x/6x subtree DB queries across `totalCost()` and `EarlyTerminationPolicy.shouldTerminate()`).
3. **Exception Contract Consistency (`GATE-DEFECT-EXCEPTION-CONTRACT`)**: Domain persistence and validation failures must throw typed domain exceptions (e.g., `AgentProcessPersistenceException`), not raw `IllegalArgumentException`, so callers' persistence error handlers never miss corrupted state.
4. **Observability & Trajectory Capture (`GATE-DEFECT-OBSERVABILITY-TRAJECTORY`)**: Require structured logs/events on checkpoint/restore/failure paths plus opt-in, PII-redacted trajectory fields (`trace_id`, `process_id`, `checkpoint_version`, `turn_index`, `prompt_hash`, `parse_status`, `retry_of`, `reward`) to power replay evaluations (`deploy/colab/eval_maintainer_replay.py`) and continuous fine-tuning.
