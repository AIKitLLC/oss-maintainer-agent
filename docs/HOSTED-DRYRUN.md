# Hosted dry-run (OSM-HOSTING)

One manual GitHub Actions run of the triage agent, with persistence in a Postgres service container.

| Item | Value |
|---|---|
| Workflow | `.github/workflows/osm-dryrun.yml` |
| Trigger | `workflow_dispatch` only. No schedule, no push or pull_request triggers (a schedule needs separate owner approval). |
| Permissions | `contents: read`. No repo secrets are used or added. |
| Actions | pinned by commit SHA |
| Database | `postgres:16-alpine` pinned by digest, as a `services:` container of the job. Throwaway: it lives and dies with the job. |
| Persistence | `com.embabel.agent:embabel-agent-jdbc:1.5.4` (Maven Central): `JdbcAgentProcessSnapshotStore` + its `schema.sql` (`agent_process_snapshots`). The autoconfigure and starter artifacts exist at 1.5.4 too; this entrypoint is not a Spring Boot app, so it wires the store directly. |
| LLM | none. The triage rules are deterministic; no model key exists anywhere in the job. |
| GitHub access | none. `FixtureGitHubReadPort` serves a fixed, embedded backlog, so the run triages fixtures, not live upstream data. The real read port is a later checkpoint. |
| Kill switch | `OSM_KILL=1` (repo variable `OSM_KILL`) or the absolute-path kill file. Checked before the database is opened and again before the snapshot is saved. Engaged = exit code 3, no work, job passes. |
| Outputs | run artifact `osm-dryrun-<run id>`: `osm-dryrun-full.log` (mvn verify + dry-run) and `osm-dryrun-db.sql` (`pg_dump`). No external storage. |

## Run

```
gh workflow run osm-dryrun.yml --repo AIKitLLC/oss-maintainer-agent --ref main
```

`workflow_dispatch` can only be started once the workflow file exists on the default branch.

## What it does not do

It does not go through the Embabel `AgentPlatform` planner (that would need an LLM-capable runtime), it does not call GitHub, and it writes nothing outside its own database.
