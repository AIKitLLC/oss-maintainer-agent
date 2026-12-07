# OSS Maintainer Agent — `triage-state` Branch

This **orphan branch** stores strictly public-safe, redacted operational state for [`AIKitLLC/oss-maintainer-agent`](https://github.com/AIKitLLC/oss-maintainer-agent) without polluting `main` commit history:

- `cache/classifications.json` — semantic classification cache keyed by `repo#number@updatedAt` so unchanged upstream issues consume `0` LLM calls on subsequent runs.
- `history/latest.json` — latest structured triage & operational telemetry snapshot (`M-SYNC-LAG`, `M-FORK-CI`, `M-TRIAGED`, `M-FIX-BRANCHES`, `M-OPS-EFFICIENCY`).
- `history/runs.jsonl` — bounded append-only log (up to 500 recent runs) for longitudinal latency, cache hit-rate, and cost tracking.

All writes are gated by `WriteGuard` (`WriteOp.UPDATE_AGENT_STATE_BRANCH`), restricted to `AIKitLLC/oss-maintainer-agent` branch `triage-state`, and scrubbed by `Redactor` prior to commit.
