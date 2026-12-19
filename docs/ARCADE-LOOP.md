# ARCADE closed loop for Embabel Agent

This repository already contains the pieces of an improvement loop. `arcade-speed-loop.yml`
closes the gap between "optimizer opened a PR" and "next optimizer task is running" without a
human in the loop.

## Loop at a glance

```text
  hourly (Cloud Scheduler -> repository_dispatch)
            |
            v
  arcade-optimizer.yml ---- picks up to 2 ARCADE tasks (cycle / high smell)
            |                 tool-using agent -> Maven + Spotless + ARCADE hard gates
            |                 opens a Draft PR on AIKitLLC/embabel-agent (auto/arcade-*)
            v
  embabel-agent CI --------- 4/4 checks: ARCADE gate, Maven verify, Arcade Analysis, Redteam
            |
            v
  arcade-speed-loop.yml ---- every 10 min (fast lane)
            |                 ForkPrReviewMergeAgent: scope lock + CI + diff policy + LLM review
            |                 mark ready -> squash-merge -> branch deleted
            |                 if merged: --dispatch-optimizer (repository_dispatch) -> next run
            v
  main CI ------------------ baseline improves; next task is discovered from the new HEAD
```

`harness/metrics.jsonl` and `harness/lessons.json` on the `triage-state` branch carry the
outcome of every run back into the next optimizer run (cooldowns, instruction version win-rates,
distilled lessons).

## Components

| Part | Where | Trigger | Role |
|---|---|---|---|
| Optimizer | `.github/workflows/arcade-optimizer.yml` | hourly repository_dispatch + workflow_dispatch | Find an ARCADE task, optimize, verify gates, open a Draft PR |
| Speed loop (fast lane) | `.github/workflows/arcade-speed-loop.yml` | `workflow_run` (after each optimizer run) + `*/10 * * * *` + `repository_dispatch` (`arcade-speed-loop`) + workflow_dispatch | Review, mark ready, squash-merge eligible auto PRs; wait for pending CI; re-dispatch the optimizer after a merge |
| CI gates | `AIKitLLC/embabel-agent` workflows | on PR / push | ARCADE spec & ArcadeAttest gate, Maven verify (JDK 21), Arcade Architecture Analysis, Redteam Doctrine Gate |
| Review + merge | `ForkPrReviewMergeAgent` via `OssMaintainerCli --pr-review-only --auto-merge-fork-prs` | called by the speed loop | 4/4 CI on exact head SHA, diff policy (Kotlin src only, <=15 files, <=400 lines, no secrets), LLM second opinion, atomic squash merge |
| Shared state | `triage-state` branch: `harness/metrics.jsonl`, `harness/lessons.json` | by the optimizer (`--persist-state`) | Cooldown for repeated failures, scorecard, distilled lessons |

## Fast lane details

Triggers: the reliable one is an explicit post-run hand-off: the last step of `arcade-optimizer.yml` (`if: always()`) calls `OssMaintainerCli --dispatch-speed-loop`, which sends `repository_dispatch` with event type `arcade-speed-loop` (same App-token mechanism as `--dispatch-optimizer`). `workflow_run` on the ARCADE optimizer is also configured as a belt-and-braces trigger; GitHub's 10-minute cron is only a backstop because schedule runs on this repo are often delayed by hours.

Because PR CI takes ~13 minutes, the review step polls: while it sees `WAITING_FOR_CI` it sleeps 50 s and retries (up to 18 attempts / ~15 minutes) instead of ending the run. Once the four checks are green it merges and re-dispatches the optimizer in the same run.

`arcade-speed-loop.yml` only reviews PRs that the existing reviewer already accepts:

- same-repo PR in `AIKitLLC/embabel-agent`, base `main`, branch prefix `auto/arcade-` (also `auto/fix-`),
  allowed author (`aikit-oss-maintainer[bot]`),
- 4/4 required CI checks `completed/success` on the exact head SHA,
- allowed paths, max 15 files / 400 changed lines, Apache header on new Kotlin files, no deleted tests,
  no forbidden patterns, no secrets,
- the semantic LLM review must approve at LOW/MEDIUM risk.

When a merge happens (the CLI prints `-> MERGED (`), the next step runs
`OssMaintainerCli --dispatch-optimizer` which sends the `arcade-optimize` repository_dispatch, so
the next optimizer run starts immediately instead of waiting for the hourly schedule.

The hourly schedule remains a backup. Both paths use the same `arcade-optimizer-*` concurrency
group, so runs never overlap.

## Configuration (repository secrets)

Already present for the optimizer workflow:

| Secret | Use |
|---|---|
| `META_API_KEY` | Optimizer Muse lane (Meta Model API, default `muse-ember-1.1`; `MODEL_API_KEY` is also accepted) |
| `GEMINI_API_KEY` | Optimizer + semantic review (Google Free Gemini) |
| `OSM_GITHUB_APP_ID`, `OSM_GITHUB_APP_INSTALLATION_ID`, `OSM_GITHUB_APP_PRIVATE_KEY` | GitHub App for review, merge, state branch and repository_dispatch |

Optional: add the Colab/NInfer endpoint secrets from `deploy/colab/README.md` to let the optimizer
try Qwen4-35B-A3B first and fall back to Gemini. The speed loop itself is LLM-light and can stay on
Gemini.

## Safety / rollback

- Manual cooldown retry: `workflow_dispatch` with `ignore_cooldown=true` (or CLI `--ignore-cooldown`,
  env `OSM_OPTIMIZE_IGNORE_COOLDOWN=true`) bypasses the 12h failed-task cooldown for one run.
- Kill switch: set repo variable `OSM_KILL=true` or disable the two workflows in the Actions tab.
- The speed loop never touches upstream `embabel/embabel-agent`; the reviewer is scope-locked to the fork.
- It merges only PRs whose CI is green, policy allows and the reviewer approves; the merge is
  pinned to the audited head SHA.
- Rollback: disable `arcade-speed-loop.yml`; the hourly optimizer keeps opening Draft PRs for manual
  review/merge as before.

## Codegraph-informed optimization (v3 instructions)

The optimizer already ingests a JVM codegraph with the `rulite-mcp` sidecar (17k nodes / 36k edges in ~1s) but the first three v2 runs never called its tools (`graph_lookup`, `graph_blast_radius`, `semantic_search`).
`instructions/arcade-optimizer/v3.md` (`v3.0-arcade-kotlin-codegraph`) makes the sidecar first-class:

- documents the three codegraph tool schemas and requires at least one `graph_blast_radius` action on Turn 1 when the sidecar is available;
- preloads a blast-radius block into the task header before Turn 1 (works even if the model does not call the tool);
- records `codegraphCalls` in `harness/metrics.jsonl` (backward compatible: missing field = 0) so adoption is measurable against turns/success.

### 2026-12-15 — 50-turn budget + rulite-codegraph 0.2.0

- `OptimizationRunRequest.DEFAULT_MAX_TURNS` is now `50` and the `--max-turns` cap rose from 25 to 50; the `arcade-optimizer.yml` workflow default is 50 (job timeout 45 → 75 min) so a task can use the full budget.
- The `rulite-mcp` pin moved `f99bb43` → `e642942` (`AIKitLLC/rul-sqlite` 0.2.0 line / `rulite-codegraph` sidecar bundle): pure-Rust codegraph frontends (TS oxc AST, SCIP, C/C++/PHP), CSR Kosaraju + bitset BFS, and 1-based declaration `line` numbers on node payloads.
- `graph_lookup` / `graph_blast_radius` / `semantic_search` now print `path:line`, so the model can read the exact range instead of whole files.

### 2026-12-18 — 100-turn budget

- `OptimizationRunRequest.MAX_TURNS_LIMIT` and `DEFAULT_MAX_TURNS` rose `50` → `100`; `--max-turns` accepts up to 100.
- Both optimizer workflows default `max_turns` to `100` (job timeout 75 → 150 min); the Colab batch runner defaults `OSM_OPTIMIZE_MAX_TURNS=100` (`colab exec --timeout` 2400 → 4800 s).
- `DailyBudgetGuard.HARD_MAX_LLM_CALLS_PER_DAY` 200 → 300 so `optimizerLlmBudget(100, 2)` = 220 calls (100 turns × 2 tasks + 20 headroom) fits the hard cap.
- v3 instructions now read `Turns 6-100`.

### 2026-12-19 — Meta Model API Muse lane

- `META_API_KEY` (or the docs-standard alias `MODEL_API_KEY`) adds a Meta Model API endpoint
  `https://api.meta.ai/v1` ahead of OpenRouter and Gemini. Default model is `muse-ember-1.1`
  (cheapest Muse: $0.07 input / $0.35 output per 1M tokens, cached input $0.002; pay-as-you-go,
  so the Meta account needs a payment method before an API key can be created).
- Configure the chain with the `meta_models` workflow input / `OSM_META_MODELS` / `--meta-models`
  (comma-separated; defaults to `muse-ember-1.1`).
- Meta Chat Completions is OpenAI-compatible but only accepts `json_schema` structured output
  (not `json_object`), so this lane omits `response_format` and relies on the prompt's raw-JSON contract.

### 2026-12-19 — 256K Muse output + rulite-codegraph latest, version-gated installer

- Meta Chat Completions requests now send `max_tokens: 262144` (256K) for `MetaModelApi` turns
  (was the 8192 request default). Muse Ember's max output is 524,288 tokens and its default
  `reasoning_effort=max` counts reasoning tokens toward the cap.
- `rulite-mcp` (rulite-codegraph) pin advanced `0eb9e802` → `335377d1`: new `graph_save`/`graph_load`/
  `graph_hotspots` ops plus codegraph conformance and ingest-speed fixes.
- `scripts/build-rulite-mcp.sh` is now idempotent and version-gated: it reads `rulite-mcp --version`
  and skips the cargo build when the installed binary already matches the pinned SHA; otherwise it
  rebuilds, installs atomically, verifies the built revision and runs the stdio smoke test.
  All 5 workflows call it after cache restore (cache keys bumped to the new pin).

## Verify

```bash
# latest optimizer runs and outcomes
gh run list -R AIKitLLC/oss-maintainer-agent -L 10
gh run view <run-id> -R AIKitLLC/oss-maintainer-agent --log | grep -E "Baseline ARCADE|RESULT|Overall Pass Rate"
# speed loop runs
gh run list -R AIKitLLC/oss-maintainer-agent -w arcade-speed-loop.yml -L 5
# state on the triage-state branch
gh api "repos/AIKitLLC/oss-maintainer-agent/contents/harness/metrics.jsonl?ref=triage-state" --jq .content | base64 -d | tail -3
```
