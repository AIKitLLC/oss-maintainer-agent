# oss-maintainer-agent

> **Onboard via your AI agent:** Feed [`https://github-atlas.com/onboard.md`](https://github-atlas.com/onboard.md) into Claude Code, Codex, Cursor, or ChatGPT (or [try zero-secret OIDC onboarding](https://github-atlas.com/contribute.html?utm_source=github)) — it guides you to the right workflow for your repo.

A GOAP maintainer agent **built on the [Embabel Agent Framework](https://github.com/embabel/embabel-agent)** (Kotlin, JDK 21).
Not affiliated with Embabel.

It maintains the fork `AIKitLLC/embabel-agent`: checks sync lag, ranks open upstream issues (read-only),
and (later) prepares fix branches with tests inside the fork.

## Why

- **Grow the community proactively**: file clear, well-scoped issues (`good first issue`, `help wanted`, `agent-welcome`) on owned/org repos and warmly welcome human & AI contributors.
- **Measure real advantage**: proactively publish reproducible benchmarks and deterministic **ARCADE 2-level FQN** comparisons tracking longitudinal gains and head-to-head improvements against peer/competing repositories.
- **Share verified breakthroughs**: proactively write GitHub Wiki syntheses and technical progress articles documenting verified engineering leaps — even when autonomously driven — backed by exact SHAs, metrics, and honest AI-assisted disclosure.

- **Dry-run by default.** No comment, close, merge or label tools exist. Writes, when enabled, target the fork only.
- **Hosted dry-run.** A GitHub Actions run with a Postgres service container, triggerable manually or on a 6-hour schedule (`17 */6 * * *`). Scheduled runs execute only on `AIKitLLC/oss-maintainer-agent` (forks never run the cron). See [docs/HOSTED-DRYRUN.md](docs/HOSTED-DRYRUN.md).
- Kill switch: create `~/.osm-kill` (or the absolute path in `OSM_KILL_FILE`; never resolved against the working directory) or set `OSM_KILL=true` (also `1` or `yes`). To stop the scheduled hosted dry-run, set the repo variable `OSM_KILL=true` or disable the `osm-dryrun` workflow in the Actions tab.
- Rate cap: 20 req/min (hard max 30), enforced by a single gate on every outbound GitHub and LLM call. Fail-closed: when the cap is reached the call is blocked (or, if `rateLimitMaxWait` is set, delayed up to that wait, max 60 s), never sent anyway.
- No tokens in config or logs.

Closed-loop improvement (ARCADE): [docs/ARCADE-LOOP.md](docs/ARCADE-LOOP.md) · Design: [docs/DESIGN.md](docs/DESIGN.md) · Free-tier LLM guide: [docs/FREE_LLM.md](docs/FREE_LLM.md) · Local agent setup (Ollama & MCP): [docs/LOCAL-AGENT-SETUP.md](docs/LOCAL-AGENT-SETUP.md) · Ecosystem & multi-fork: [docs/ECOSYSTEM.md](docs/ECOSYSTEM.md) · GCP Cloud Run Jobs ($0 Always Free): [deploy/gcp/README.md](deploy/gcp/README.md) · Zero-tunnel Colab GPU batch: [deploy/colab/README.md](deploy/colab/README.md)

```bash
mvn test
```

Quick start (local dry-run, read-only; copy `.env.example` to `.env.local` to configure free-tier LLM providers or read-only GitHub token, or pass `--llm=off` for pure deterministic $0 mode):

```bash
cp .env.example .env.local
./scripts/run-triage-local.sh --limit=25
```

More from AI Kit: [Game & Product Design Skills](https://aikitllc.github.io/game-product-design-skills/) gives coding agents six catalogs for game tactics, player psychology, economy, polish, maps and 3D (`npx skills add AIKitLLC/game-product-design-skills`).

Security: see [SECURITY.md](SECURITY.md).

License: Apache-2.0. See `LICENSE` and `NOTICE`.
