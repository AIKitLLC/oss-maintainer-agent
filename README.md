# oss-maintainer-agent

A GOAP maintainer agent **built on the [Embabel Agent Framework](https://github.com/embabel/embabel-agent)** (Kotlin, JDK 21).
Not affiliated with Embabel.

It maintains the fork `AIKitLLC/embabel-agent`: checks sync lag, ranks open upstream issues (read-only),
and (later) prepares fix branches with tests inside the fork.

## Why

- **Grow the community proactively**: file clear, well-scoped issues (`good first issue`, `help wanted`, `agent-welcome`) on owned/org repos and warmly welcome human & AI contributors.
- **Measure real advantage**: proactively publish reproducible benchmarks and deterministic **ARCADE 2-level FQN** comparisons tracking longitudinal gains and head-to-head improvements against peer/competing repositories.
- **Share verified breakthroughs**: proactively write GitHub Wiki syntheses and technical progress articles documenting verified engineering leaps — even when autonomously driven — backed by exact SHAs, metrics, and honest AI-assisted disclosure.

- **Dry-run by default.** No comment, close, merge or label tools exist. Writes, when enabled, target the fork only.
- **Hosted dry-run.** A manual-only GitHub Actions run with a Postgres service container; see [docs/HOSTED-DRYRUN.md](docs/HOSTED-DRYRUN.md).
- Kill switch: create `~/.osm-kill` (or the absolute path in `OSM_KILL_FILE`; never resolved against the working directory) or set `OSM_KILL=1`.
- Rate cap: 20 req/min (hard max 30), enforced by a single gate on every outbound GitHub and LLM call. Fail-closed: when the cap is reached the call is blocked (or, if `rateLimitMaxWait` is set, delayed up to that wait, max 60 s), never sent anyway.
- No tokens in config or logs.

Design: [docs/DESIGN.md](docs/DESIGN.md) · Free-tier LLM guide: [docs/FREE_LLM.md](docs/FREE_LLM.md) · Ecosystem & multi-fork: [docs/ECOSYSTEM.md](docs/ECOSYSTEM.md) · GCP Cloud Run Jobs ($0 Always Free): [deploy/gcp/README.md](deploy/gcp/README.md)

```bash
mvn test
```

Quick start (local dry-run, read-only; copy `.env.example` to `.env.local` to configure free-tier LLM providers or read-only GitHub token, or pass `--llm=off` for pure deterministic $0 mode):

```bash
cp .env.example .env.local
./scripts/run-triage-local.sh --limit=25
```

Security: see [SECURITY.md](SECURITY.md).

License: Apache-2.0. See `LICENSE` and `NOTICE`.
