# `embabel-agent` Native Self-Dogfooding Maintainer

- **Upstream:** `embabel/embabel-agent`
- **Fork:** `AIKitLLC/embabel-agent`
- **Language / Tag:** `jvm-kotlin` (`JVM`)
- **Runtime Artifact:** `com.embabel.agent:embabel-agent-api:1.5.6-SNAPSHOT` (plus `embabel-agent-jdbc`)
- **Fork Checkout Env Var:** `EMBABEL_FORK_DIR` (defaults to `/home/antigravity/AIKitLLC/embabel-agent` when present)

## How Self-Dogfooding Works

The root `oss-maintainer-agent` Maven project is built directly on the `AIKitLLC/embabel-agent` fork JARs (`1.5.6-SNAPSHOT`).

1. **Drift Detection:** `scripts/dogfood-jvm-runtime.sh` compares the fork checkout's `HEAD` SHA and SHA-256 tree digest of `watched_paths` against `triage-state/embabel-agent/runtime-manifest.json`.
2. **Build & Install Fork Runtime:** When drift is detected (or forced), `scripts/install-fork-embabel.sh` installs `embabel-agent-dependencies`, `embabel-agent-api`, and `embabel-agent-jdbc` into `~/.m2/repository` from `EMBABEL_FORK_DIR` (using only Maven Central via `.mvn/public-maven-settings.xml`).
3. **Codegraph Analysis (`GATE-RUL-CODEGRAPH`):** Runs `~/.local/bin/rulite-mcp --rows 0` (`graph_ingest` with `lang: "jvm"`, `graph_blast_radius`, and `graph_lookup`) and writes `triage-state/embabel-agent/benchmarks/codegraph-receipt.json`.
4. **Custom Gates:**
   - `GATE-CUSTOM-EMBABEL-JAVA-TYPEALIAS`: verifies Kotlin `typealias` declarations across `embabel-agent-api/src/main/kotlin` do not leave dangling references in `.java` callers.
   - `GATE-CUSTOM-EMBABEL-AGENT-BOOT`: runs the `DryRunTest` Embabel `@Agent` / `JdbcAgentProcessSnapshotStore` smoke test on the installed fork JARs.
5. **Post-Patch Rebuild & Rollback:** If an improvement pass modifies watched fork paths, the generation bumps (`gen N -> gen N+1`), the fork JARs rebuild, and all checks re-run against the newly built runtime. Any blocking gate failure rolls back to `last_known_good_sha`.

## Quick Commands

```bash
# Self-check (reuses cached fork JARs + runs DryRunTest, typealias check, and rulite-mcp scan)
bash scripts/dogfood-jvm-runtime.sh --project embabel-agent --mode selfcheck

# Full drift detection -> fork rebuild -> maintainer re-run
bash scripts/dogfood-jvm-runtime.sh --project embabel-agent --mode rebuild-and-rerun

# Codegraph MCP blast-radius + receipt refresh
bash scripts/dogfood-jvm-runtime.sh --project embabel-agent --mode codegraph-improve
```
