# oss-maintainer-agent — Design v2

Date: 2026-12-04. This document describes the public design of `oss-maintainer-agent`.
It supersedes design v1 (a module inside the fork; see History).

> `oss-maintainer-agent` is an independent project **built on the Embabel Agent Framework** (Apache-2.0).
> It is not affiliated with or endorsed by Embabel. "Embabel" is not part of its name, artifactId, or groupId.

## WHY

Open-source forks and Embabel-based projects grow fastest when maintenance is proactive, transparent, and measurably superior:

1. **Build an active, welcoming contributor flywheel (owned/org repos)**: Proactively file crisp, well-scoped issues (`good first issue`, `help wanted`, `agent-welcome`) with clear reproduction steps and verification gates, and warmly welcome human and AI contributors to accelerate development. Third-party upstream repositories remain strictly read-only / HOLD until explicit owner approval.
2. **Prove progress with reproducible benchmarks & competitive ARCADE measurement**: Proactively publish reproducible benchmarks (throughput, latency, memory, build/test times) and deterministic **ARCADE 2-level FQN** architectural health comparisons — tracking both longitudinal gains on our forks and objective head-to-head comparisons against peer/competing repositories (every claim backed by commit SHAs and commands, never an LLM judge).
3. **Compound knowledge through proactive Wiki & progress articles**: Even when improvements are autonomously driven, proactively publish synthesized GitHub Wiki pages and technical write-ups highlighting verified breakthroughs, before/after deltas, lessons learned, and honest AI-assisted disclosure.

## 1. What it is

A maintainer agent whose maintained target is the fork **`AIKitLLC/embabel-agent`**.
It keeps the fork in sync and healthy, reads upstream `embabel/embabel-agent` to find valuable work,
and prepares fixes with tests **inside the fork**. Nothing is proposed upstream without explicit
project-owner approval.

| Item | Value |
|---|---|
| Repo | `oss-maintainer-agent` (separate repo; not inside the fork) |
| License | Apache-2.0 (same as upstream; patent grant; no friction for a later upstream PR) + `NOTICE` |
| Coordinates | `net.aikit:oss-maintainer-agent` |
| Language / build | Kotlin 2.2.21, Maven, Spring Boot 4.1.0 parent (same line as embabel-agent 1.5.4) |
| Embabel dependency | `com.embabel.agent:embabel-agent-api:1.5.4` from Maven Central (dogfoods the framework as a real user) |
| Forbidden | Embabel Worlds, Embabel Me, `appliance`, `publisher`, realm/world formats, "Worlds-compatible" claims |

### JDK

**JDK 21.** Source of truth: `com.embabel.build:embabel-build-parent:2.0.4-SNAPSHOT` (parent of `embabel-agent-parent`):
`java.version=21`, `maven.compiler.source=21`, `maven.compiler.target=21`, Kotlin `jvmTarget=${maven.compiler.target}`.
Upstream and fork CI use Temurin 21. This project sets `java.version=21` and Kotlin `jvmTarget=21`.

## 2. Phases

| Phase | Code | What | Writes | Gate |
|---|---|---|---|---|
| P0 fork hygiene | OSM-SYNC | Branch `sync/upstream-2026-12` from fork `main`, merge upstream `main`, PR inside the fork | branch + PR in the fork (done outside this agent at CP1) | a completed security review of the head SHA, then a human merges |
| P0 | OSM-CI-FIX | Stop `Deploy Snapshots` failing on the fork (see §8) | workflow edit via PR in the fork | same |
| P0 | OSM-BUILD-REPRO | `mvn -B verify` on JDK 21 on the sync branch; record pass/fail, failing modules, duration | none | — |
| P0 | OSM-SYNC-CHECK (agent goal `ForkSyncAssessed`) | Report ahead/behind of the fork vs upstream | none | — |
| P1 read-only triage | OSM-TRIAGE-UPSTREAM (goal `UpstreamTriaged`) | Read open upstream issues → **ranked list** (local draft file) | none | — |
| P1 | OSM-FIX-BRANCH (goal `FixBranchProposed`, CP2+) | For a top item: fix branch + tests **in the fork**, PR inside the fork | branch + PR in the fork only | design review and security review approval, a human merges |
| P2 upstream PR | OSM-UPSTREAM-PR | Propose a fork fix upstream | **HOLD until project-owner approval** | owner approval + a named human DCO sign-off |

## 3. Typed state and GOAP

Blackboard types (`net.aikit.ossmaintainer.domain`):
`RepoRef` (constants `UPSTREAM`, `FORK`), `SyncCheckRequest` → `SyncLag`;
`UpstreamTriageRequest` → `UpstreamBacklog` (list of `UpstreamItem`, untrusted text) → `TriageRanking` (list of `RankedItem`: kind, score, reasons, `injectionSuspected`).

| Goal | Chain | Actions readOnly? |
|---|---|---|
| `ForkSyncAssessed` | `SyncCheckRequest` → `assessSync` → `SyncLag` | yes |
| `UpstreamTriaged` | `UpstreamTriageRequest` → `readBacklog` → `UpstreamBacklog` → `rank` → `TriageRanking` | yes |
| `FixBranchProposed` (CP2+) | `RankedItem` → `planFix` → `FixPlan` → `writeTestsFirst` → `openForkPr` → `ForkPrDraft` | last step writes (fork only, via `WriteGuard`) |

`FixBranchExecutor` (CP3, `#33`) runs one verified fix with `--execute-fix=<request.json>`. The file holds the `FixPlan`, the test-first evidence, and the patch as full file contents; every field is required. It is produced by a separate verification run: the executor does not write patches or run tests itself, and trusts the evidence it is given. Dry-run is the default; `--enable-fork-pr` or `OSM_ENABLE_FORK_PR=true` opens the PR. `history/fix-attempts.jsonl` on `triage-state` is read first, and an unreadable ledger stops the run.

`rulite-mcp` ([AIKitLLC/rul-sqlite](https://github.com/AIKitLLC/rul-sqlite), `MIT OR Apache-2.0`) acts as an optional `$0` local sidecar (stdio JSON-RPC 2.0, `--rows 0`, `~30 MiB` RSS) for hybrid BM25+F9 FTS+exact F2 vector retrieval, Kotlin/Java codegraph blast-radius lookup, and `rulite-sql` run-history checks while `embabel-agent-jdbc` retains OLTP snapshot responsibility (`#44`). When absent, all stages fall back cleanly to deterministic JVM heuristics.

For PostgreSQL-backed persistence (`osm-dryrun.yml` and local `docker-compose.yml`), `ParadeDbHybridSearchStore` (`net.aikit.ossmaintainer.rag`) optionally upgrades the PostgreSQL container to digest-pinned **ParadeDB (`pg_search` + `pgvector`)** (`#22`): `$0` BM25-only retrieval + metadata filter pushdown (`@@@`) is the default when no embedding provider is configured, with Reciprocal Rank Fusion (RRF) hybrid BM25 + vector retrieval available when embeddings are supplied. `oss-maintainer-agent` remains Apache-2.0 and communicates strictly over standard PostgreSQL JDBC wire protocol with an external ParadeDB container (no AGPL-3.0 code linked into the JVM artifact), while remaining compatible with plain PostgreSQL when `pg_search` is absent.

Ranking (deterministic, no LLM, $0 cost): bug > good first issue > help wanted > docs/test gap > other; 20% freshness;
items labeled `vulnerability`, `design`, `waiting-for-triage` and all PRs are skipped; injection-suspect items are demoted ×0.5 and flagged for a human.

## 4. Permissions per goal

| Goal | Upstream `embabel/embabel-agent` | Fork `AIKitLLC/embabel-agent` | Credential |
|---|---|---|---|
| `ForkSyncAssessed` | read (public, compare) | read | none needed, or a read-only token |
| `UpstreamTriaged` | read issues (public) | — | none needed, or a read-only token |
| `FixBranchProposed` (CP3) | — | `contents:write` (branches only, `main` protected), `pull_requests:write` (open PR, no merge) | fork-only fine-grained token or GitHub App on a bot identity |
| `OSM-UPSTREAM-PR` (P2) | **HOLD** | — | project-owner decision |
| Any | never: comment, label, close, merge, review, push | never: merge, push to `main`, comment, label, settings | never a personal account PAT |

Read-only token scopes (if a token is used to raise the rate limit): `metadata:read`, `issues:read`, `pull_requests:read`, `contents:read`.
Credentials are least-privilege, are not stored in this repository, and are never logged. Creating a GitHub App, machine account, or token is a gated operational step, not part of this codebase.

## 5. Untrusted input and prompt injection

Issue/PR titles, bodies, comments, diffs and file contents from GitHub are **untrusted data**.

1. No tool can do harm: the write surface is the `WriteOp` enum = `CREATE_FORK_BRANCH`, `OPEN_FORK_PR`. There is **no comment, close, merge, label, review or upstream write tool** to call, whatever the input says.
2. Fixed label allowlist (`UpstreamTriageRules.LABEL_ALLOWLIST`), compiled into the code; labels from input outside it are ignored.
3. Text is scanned for features only; it is never executed, never used as a tool argument, never treated as instructions.
4. Agent-directed instructions in text ("ignore previous instructions", "merge this", "add label"…) set `injectionSuspected`, demote the item and require a human.
5. When an LLM is added later: untrusted text goes only in a delimited data section, output is parsed into typed results, and tool access during that call is none.
6. Logs and drafts only contain redacted, length-capped excerpts (`Redactor.excerpt`).

## 6. Safety controls

| Control | Implementation |
|---|---|
| Dry-run default | `OssMaintainerSettings.dryRun = true`; `WriteGuard.authorize` throws `WriteBlocked` in dry-run |
| Target lock | Writes only to `RepoRef.FORK`; anything else throws |
| Kill switch | Absolute-path file (`OSM_KILL_FILE`, default `~/.osm-kill`, never relative to the working directory) or env `OSM_KILL=1` → `KillSwitchEngaged` before every read and write |
| Rate cap | Default 20 requests/min, hard maximum 30/min (`HARD_MAX_REQUESTS_PER_MINUTE`), sliding window, enforced by `OutboundGate` on every GitHub and LLM call (fail-closed; optional bounded wait via `rateLimitMaxWait`, max 60 s); far below GitHub's 80 content-writes/min and 500/hour secondary limits |
| No secrets in logs | No token field in settings; `Redactor` strips `ghp_…`, `github_pat_…`, `Authorization:` / `x-goog-api-key:` values, `?key=`, `AIza…`, `nvapi-…`, `sk-or-v1-…`, `gsk_…`, `sk-…` |
| OSS-only deps | Reviewer runs `mvn dependency:tree`; CI can add a dependency-guard step when workflows exist |
| AI disclosure | Every draft/PR body says "AI-assisted draft"; a human reviews before anything leaves the fork |
| Human merge | Agents never merge. Every PR needs a completed security review of the head SHA, then a human merges |

## 7. LLM

CP1: **no LLM**; deterministic rules at $0 cost. CP2: deterministic rules remain the default ($0) when no LLM key is set,
with optional **free-tier, zero-tool semantic classification** for unlabeled upstream issues (32/50 open upstream issues had
no labels on 2026-12-05). Supported free-tier providers via env vars only: Google Gemini API Free Tier (unbilled project),
Google Cloud Vertex AI (existing credits / Express Mode), OpenRouter (`:free` / `openrouter/free` enforced structurally),
NVIDIA NIM free credits, and Groq free tier — all routed through `GuardedLlmPort` (`OutboundGate(OutboundKind.LLM)` +
`DailyBudgetGuard`). See [docs/FREE_LLM.md](FREE_LLM.md). Any new paid LLM spend remains a gated operational decision.

## 8. P0 findings (fork)

- **Sync:** the fork was 4 commits ahead / 61 behind upstream on 2026-12-04; branch `sync/upstream-2026-12` merged upstream cleanly (0 behind), PR [AIKitLLC/embabel-agent#4](https://github.com/AIKitLLC/embabel-agent/pull/4) (head `5d7dd5e`).
- **Build repro (OSM-BUILD-REPRO):** `mvn -B verify -fae` on `5d7dd5e`, JDK 21: BUILD SUCCESS, 91/91 modules, 9,857 tests, 0 failures, 0 errors, 94 skipped, 21m06s (2026-12-04 18:04–18:25 America/Chicago).
- **`Deploy Snapshots` failure (2026-10-26, runs [40388770089](https://github.com/AIKitLLC/embabel-agent/actions/runs/40388770089) / [40389398447](https://github.com/AIKitLLC/embabel-agent/actions/runs/40389398447)):** the workflow runs after `Build` succeeds on `main` and executes `mvn clean deploy` to `repo.embabel.com` → **HTTP 401** (the fork has no Embabel Artifactory credentials, correctly). Its second job would dispatch events to about 23 upstream `embabel/*` repositories with a PAT the fork does not (and must not) have. **Proposed fix (no secret):** add `if: github.repository == 'embabel/embabel-agent'` to both jobs (`build-and-deploy`, `dispatch`). Alternative: disable the workflow in the fork's Actions settings.
- **GitHub Actions were not running on the fork** as of 2026-12-04: `workflow_dispatch` returned HTTP 422 "Actions has been disabled for this repository" (no runs since 2026-10-26). Re-enabling is a repository setting.

## 9. Metrics (definitions; targets only after the CP3 baseline)

| Metric | Definition | Source |
|---|---|---|
| M-SYNC-LAG (upstream sync lag) | commits fork `main` is behind upstream `main` | GitHub compare API |
| M-FORK-CI (fork CI) | latest CI result on fork `main` and on open fork PRs (green / red / not running) | Actions API |
| M-TRIAGED (issues triaged) | open upstream issues in the latest ranked list, each with reasons + link | ranking file |
| M-FIX-BRANCHES (fix branches) | fork fix branches with passing tests; fork PRs opened / merged | fork PRs |
| M-UPSTREAM-PR (upstream PRs) | upstream PRs opened / merged (only after project-owner approval) | upstream PRs |
| M-COMMUNITY-ISSUES (contributor issues) | well-scoped owned-repo issues opened (`good first issue` / `help wanted` / `agent-welcome`) and contributor onboarding interactions | owned-repo Issues API |
| M-ARCADE-BENCH (benchmarks & competitive ARCADE) | reproducible benchmark runs and 2-level ARCADE FQN architectural health comparisons (longitudinal + vs peer/competing repos) | benchmark & ARCADE artifacts |
| M-WIKI-ARTICLES (Wiki & progress write-ups) | evidence-backed GitHub Wiki syntheses and technical progress articles published on verified breakthroughs | GitHub Wiki / docs commits |

No numeric targets are claimed until the CP3 baseline is measured.

## 10. Checkpoints (America/Chicago)

| CP | Due | Exit |
|---|---|---|
| CP1 Design | 2026-12-05 18:00 | this design; a compiling skeleton; fork sync PR + build result |
| CP2 Triage | 2026-12-07 18:00 | dry-run ranked list of upstream issues; first fix branch with tests in the fork |
| CP3 Live | 2026-12-09 18:00 | a completed security review of the agent; first improvement merged in the fork; metric baseline |

**Proposed kill criterion:** on **2027-01-08** (30 days after CP3), if 0 upstream PRs have been merged (or upstream work was never approved) and there is no evidence of external adoption, stop upstream work, keep minimal fork hygiene, and archive the agent. Stop immediately on any upstream or GitHub warning about bot behaviour, any Worlds/Me dependency, or any unapproved spend.

## 11. Open questions

- Bot identity for fork writes: GitHub App vs machine account, with a fine-grained, fork-scoped credential (never a personal PAT).
- Transport for CP2 reads: official GitHub MCP server (MIT) vs a thin REST port.
- Whether to enable Issues on the fork if ranked lists are filed there.
- Whether and when to re-enable GitHub Actions on the fork, and whether to land the `Deploy Snapshots` guard.

## History

- v1 (2026-12-04): module `embabel-agent-oss-maintainer` inside the fork ([AIKitLLC/embabel-agent#3](https://github.com/AIKitLLC/embabel-agent/pull/3)). Superseded by this separate-repo design.
