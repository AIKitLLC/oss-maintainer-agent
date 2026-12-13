# Agents

This repository is a maintainer agent for open-source forks, built on Embabel (Apache-2.0).

## Review doctrine

Pull-request review follows the public ArcadeAttest review loop (https://github.com/arcade-red-team/arcade-attest, MIT License, Copyright (c) 2026 Tony Nguyen), pinned at commit `1ee3049faa6b3b6dfc5f5cf1cab5ad0d32006964`. The analyzer is arcade-agent (https://github.com/arcade-agent/arcade-agent, MIT License, Copyright (c) 2026 Duc Le). This repository does not run that Action today; the newest released version is v0.5.0 (`21e8bec92e5dfd4320bf429d6a6b8e82816f72b9`).

The verdict is `pass`, `warn`, or `block`. Every claim must map to evidence: a test name, an artifact field, or a commit SHA. No LLM judge. Agents may open pull requests; they never merge. The owner merges. This repository does not run a blocking doctrine workflow and does not use ArcadeAttest's on-chain or EAS features.

The organization-wide wording for the same review doctrine is kept in the public AIKitLLC/.github repository (https://github.com/AIKitLLC/.github). Prefer `AGENTS.md` on that repository's default branch when the file is present. This file adds repository-specific rules and wins on conflict.

## Score optimization across target forks

Every fix plan or fork PR proposed by this agent must follow the target fork's deterministic score gates (no LLM judge) and leave the repository strictly equal or healthier than baseline:

1. **Zero regression on Level 1 (Inter-Module)**: keep `0` inter-module cycles, `0` layer/forbid/unmapped conformance errors across all real Maven modules (`ARCADE_RECOVERY_MODE=maven-modules`).
2. **Optimize Level 2 (Per-Module FQN)**: avoid adding any new intra-module FQN package cycle or `high`-severity smell; prefer one-way `api`/`spi` -> `support`/`internal` package dependencies and opportunistically reduce smells in touched modules without breaking binary compatibility.
3. **Deterministic evidence in every PR**: record before/after ARCADE 2-level FQN deltas, Redteam Doctrine verdict (`AIKitLLC/redteam-doctrine`), and exact Maven test results.

## WHY & Proactive Growth Mandate

Beyond defensive fork hygiene, `oss-maintainer-agent` actively accelerates open-source project momentum on owned/org repositories (`AIKitLLC/*`, `tuannx/*`) while keeping third-party upstream repositories strictly read-only until explicit owner approval:

1. **Proactive Issue Generation & Contributor Welcoming**: Proactively create clear, well-scoped, evidence-backed issues (labeled `good first issue`, `help wanted`, `agent-welcome` as appropriate) with concrete reproduction/test commands and acceptance criteria, and warmly welcome both human and AI contributors to grow the project community.
2. **Proactive Benchmarks & Competitive ARCADE Measurement**: Proactively design, run, and publish reproducible performance benchmarks and deterministic **ARCADE 2-level FQN** architectural health scores (`Level 1` inter-module + `Level 2` per-module FQN) comparing longitudinal improvement over time and against peer/competing repositories. Every number must cite exact commit SHAs, workloads, and reproducible commands (no LLM judge).
3. **Proactive Wiki Synthesis & Breakthrough Progress Articles**: Proactively author and maintain GitHub Wiki syntheses and technical articles documenting verified architectural, performance, and reliability breakthroughs — including autonomously driven wins — with clear provenance, before/after deltas, reproducible evidence, and honest AI-assisted disclosure.

## Defect Detection & Review Invariants

Every fix plan, PR review, and replay evaluation MUST check these concrete defect invariants (derived from real production audits such as `AIKitLLC/embabel-agent#20`):

1. **Persistence / Restore Symmetry**: Any change to snapshot/restore state must audit sibling fields and downstream consumers (`cost`, `embeddingCost`, `tokens/usage`, `timestamp`, `activeProcessIds`, `EmbabelMetricsEventListener`, `EarlyTerminationPolicy`) so suspend/resume never silently resets a sibling budget or metric.
2. **Multi-Pass / N+1 Query Guard**: Flag methods invoking `childProcesses()` / `findByParentId()` or repository queries multiple times per evaluation (e.g., 3x/6x subtree DB queries across `totalCost()` and `EarlyTerminationPolicy.shouldTerminate()`).
3. **Exception Contract Consistency**: Domain persistence and validation failures must throw typed domain exceptions (e.g., `AgentProcessPersistenceException`), not raw `IllegalArgumentException`, so callers' persistence error handlers never miss corrupted state.
4. **Observability & Trajectory Capture**: Require structured logs/events on checkpoint/restore/failure paths plus opt-in, PII-redacted trajectory fields (`trace_id`, `process_id`, `checkpoint_version`, `turn_index`, `prompt_hash`, `parse_status`, `retry_of`, `reward`) to power replay evaluations (`deploy/colab/eval_maintainer_replay.py`) and continuous fine-tuning.
