# Hosted dry-run (OSM-HOSTING)

One GitHub Actions run of the triage agent, with persistence in a Postgres service container. The same workflow can be started manually or on a schedule.

| Item | Value |
|---|---|
| Workflow | `.github/workflows/osm-dryrun.yml` |
| Triggers | `workflow_dispatch` (manual) and `schedule: '17 */6 * * *'` (every 6 hours, at minute 17, off the hour). No push or pull_request triggers. |
| Fork guard | Scheduled runs have a job-level `if:` so they execute only when `github.repository == 'AIKitLLC/oss-maintainer-agent'`. Forks never run the cron. Manual dispatch is unchanged. |
| Permissions | `contents: read`. No repo secrets are used or added. |
| Concurrency | Group `osm-dryrun` with `cancel-in-progress: false`, so a new run waits instead of cancelling an in-flight one. Job `timeout-minutes` is 15. |
| Actions | pinned by commit SHA |
| Database | `paradedb/paradedb:0.28.5-pg17` pinned by immutable digest (`@sha256:4e4ad0ce106160b8b35f20e89ba421ba70a9929f62a574c04c29589bfc35abf3`), as a `services:` container of the job (PG 17 + `pg_search` BM25 + `pgvector`). Throwaway: it lives and dies with the job. |
| Persistence | `com.embabel.agent:embabel-agent-jdbc` (`JdbcAgentProcessSnapshotStore` + `schema.sql` for `agent_process_snapshots`) plus idempotent ParadeDB hybrid RAG schema (`net/aikit/ossmaintainer/rag/paradedb-hybrid-rag-schema.sql` -> `osm_knowledge_items` with `USING paradedb` index). Plain Postgres compatibility is preserved when `pg_search` is absent. |
| LLM | none. The triage rules and `$0` BM25 lexical retrieval (`ParadeDbHybridSearchStore` default mode) require zero model keys. |
| GitHub access | none. `FixtureGitHubReadPort` serves a fixed, embedded backlog, so the run triages fixtures, not live upstream data. The real read port is a later checkpoint. |
| Kill switch | Repo variable `OSM_KILL=true` (also `1` or `yes`) or the absolute-path kill file. For a scheduled run, the job-level `if:` skips the job when the variable is set, and a post-checkout guard stops the remaining steps when the kill file is present — both exit before build, test, or dry-run work. On a manual run, the variable or file is also checked inside the entrypoint (before the database is opened, and again before schema init or snapshot persistence). Engaged on a manual run = exit code 3, no work, job passes. |
| How to stop the schedule | Set the repository variable `OSM_KILL` to `true`, or disable the `osm-dryrun` workflow in the Actions tab. |
| Outputs | run artifact `osm-dryrun-<run id>`: `osm-dryrun-full.log` (mvn verify + dry-run) and `osm-dryrun-db.sql` (`pg_dump` via matching PG 17 ParadeDB image). Retention is 7 days for scheduled runs and 14 days for manual runs. No external storage (R2 log upload is deferred). |

## ParadeDB Hybrid RAG & Local Testing

Run a local digest-pinned ParadeDB container with:

```bash
docker compose up -d paradedb
```

- **Triage CLI:** set `OSM_PARADEDB_URL` (plus `OSM_PARADEDB_USER` / `OSM_PARADEDB_PASSWORD`) and `OssMaintainerCli` indexes the current backlog and fork PRs, then uses BM25 retrieval in `ForkWorkDeduplicator` and `FixPlanner`. Unset, or on plain PostgreSQL, retrieval stays off. No embedding provider is wired yet, so the CLI does not use the hybrid mode below.
- **`$0` BM25-only mode (default):** `ParadeDbHybridSearchStore.search(query, filter, limit, queryEmbedding = null)` runs lexical BM25 (`@@@` + `pdb.score(id)`) with metadata filter pushdown (`repo`, `item_type`, `state`) at `$0` cost with zero embedding or LLM API keys.
- **Hybrid BM25 + Vector (RRF) mode:** Supplying `queryEmbedding` combines BM25 lexical recall and `pgvector` cosine distance (`<=>`) via Reciprocal Rank Fusion (`1 / (60 + bm25_rank) + 1 / (60 + vec_rank)`).
- **License boundary (Apache-2.0 / AGPL-3.0):** `oss-maintainer-agent` remains Apache-2.0 and talks to ParadeDB strictly over standard PostgreSQL JDBC wire protocol as an external database container. No AGPL-3.0 code is vendored or linked into the JVM artifact; review ParadeDB's AGPL-3.0 terms for network-hosted deployments or run against plain PostgreSQL for snapshot-only dry-runs.

## Run

```
gh workflow run osm-dryrun.yml --repo AIKitLLC/oss-maintainer-agent --ref main
```

`workflow_dispatch` can only be started once the workflow file exists on the default branch. The schedule starts after this workflow file, including the `schedule` trigger, is on the default branch.

## What it does not do

It does not go through the Embabel `AgentPlatform` planner (that would need an LLM-capable runtime), it does not call GitHub, and it writes nothing outside its own database.
