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
| Database | `postgres:16-alpine` pinned by digest, as a `services:` container of the job. Throwaway: it lives and dies with the job. |
| Persistence | `com.embabel.agent:embabel-agent-jdbc:1.5.4` (Maven Central): `JdbcAgentProcessSnapshotStore` + its `schema.sql` (`agent_process_snapshots`). The autoconfigure and starter artifacts exist at 1.5.4 too; this entrypoint is not a Spring Boot app, so it wires the store directly. |
| LLM | none. The triage rules are deterministic; no model key exists anywhere in the job. |
| GitHub access | none. `FixtureGitHubReadPort` serves a fixed, embedded backlog, so the run triages fixtures, not live upstream data. The real read port is a later checkpoint. |
| Kill switch | Repo variable `OSM_KILL=true` (also `1` or `yes`) or the absolute-path kill file. For a scheduled run, the job-level `if:` skips the job when the variable is set, and a post-checkout guard stops the remaining steps when the kill file is present — both exit before build, test, or dry-run work. On a manual run, the variable or file is also checked inside the entrypoint (before the database is opened, and again before the snapshot is saved). Engaged on a manual run = exit code 3, no work, job passes. |
| How to stop the schedule | Set the repository variable `OSM_KILL` to `true`, or disable the `osm-dryrun` workflow in the Actions tab. |
| Outputs | run artifact `osm-dryrun-<run id>`: `osm-dryrun-full.log` (mvn verify + dry-run) and `osm-dryrun-db.sql` (`pg_dump`). Retention is 7 days for scheduled runs and 14 days for manual runs. No external storage (R2 log upload is deferred). |

## Run

```
gh workflow run osm-dryrun.yml --repo AIKitLLC/oss-maintainer-agent --ref main
```

`workflow_dispatch` can only be started once the workflow file exists on the default branch. The schedule starts after this workflow file, including the `schedule` trigger, is on the default branch.

## What it does not do

It does not go through the Embabel `AgentPlatform` planner (that would need an LLM-capable runtime), it does not call GitHub, and it writes nothing outside its own database.
