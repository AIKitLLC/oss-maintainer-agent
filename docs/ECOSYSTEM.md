# Ecosystem Integrations (Public OSS Stack)

`oss-maintainer-agent` is designed to compose cleanly with companion open-source tooling while preserving its strict read-only upstream and dry-run-by-default boundaries.

## 1. Multi-fork Read-Only Monitoring

By default, the CLI monitors `embabel/embabel-agent` (upstream) against `AIKitLLC/embabel-agent` (fork).
You can monitor any public upstream/fork pair in read-only dry-run mode via flags or environment variables:

```bash
./scripts/run-triage-local.sh \
  --upstream=google/adk-java \
  --fork=tuannx/adk-java \
  --limit=10 \
  --llm=off
```

Environment equivalents: `OSM_UPSTREAM_REPO` and `OSM_FORK_REPO`.
Note: opt-in status publishing (`--publish-status`) remains strictly target-locked to `AIKitLLC/oss-maintainer-agent`, and future CP3 branch writes remain locked behind `WriteGuard`.

## 2. Offline GitHub Search via `github-assets-indexer`

To search historical upstream issues, PRs, and review comments offline without burning GitHub REST rate limits, pair this agent with [AIKitLLC/github-assets-indexer](https://github.com/AIKitLLC/github-assets-indexer) (`github-local-indexer`, SQLite + FTS5):

```bash
./scripts/sync-local-index.sh
GITHUB_LOCAL_INDEXER_GLOBAL=1 github-local-indexer search "NonRetryable" --json
```

The helper stores indexes under `~/.local/share` (`GITHUB_LOCAL_INDEXER_GLOBAL=1`) so no SQLite files enter the git workspace.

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
