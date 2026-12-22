<!--
  AI-assisted draft disclosure: if an agent prepared or assisted this PR, state it explicitly.
  Every claim must map to verifiable evidence (test name, artifact field, schema record, or commit SHA).
  No LLM judge. See AGENTS.md and docs/SEVEN-AXES-AND-VITAL-GATES.md.
-->

## 1. Seven Mandatory Axes

| Axis | Summary & Verifiable Evidence (test name, artifact field, SHA, or link) |
| --- | --- |
| **WHY** | |
| **SKY** | |
| **Goals** | |
| **Rules** | |
| **Gates** | |
| **Arch** | |
| **Sec** | |

## 2. Vital Gates, Extended Gates & `M-SYNC-LAG` (Before → After → Delta)

All **12 canonical Vital Gates** (including 4 Defect Invariants and 3 Dogfood/`rul-codegraph` gates) **and** every configured blocking Extended/Custom gate must pass (`all_vital_gates_passed == true`) for `auto/arcade-*` or `auto/fix-*` fork auto-merge eligibility.

| Gate / Metric | Canonical ID | Before | After | Delta | Passed? | Evidence / Artifact Path |
| --- | --- | --- | --- | --- | --- | --- |
| Sync Lag (`sync/upstream-*`) | `M-SYNC-LAG` | `commits: — / hours: —` | `commits: — / hours: —` | `—` | N/A | `triage-state/<project>/metrics.jsonl` |
| 1. Build & Test | `GATE-BUILD-TEST` | | | | [ ] | |
| 2. Lint & Format (adapter) | `GATE-LINT-FORMAT` | | | | [ ] | |
| 3. Arcade 2-Level (`L1` spec / `L2` cycles / high smells / `BalancedArchitectureScore`) | `GATE-ARCADE-L1-L2` | | | | [ ] | |
| 4. ArcadeAttest (`verdict` / `score`) | `GATE-ARCADE-ATTEST` | | | | [ ] | `decision-record.json` |
| 5. Redteam Doctrine (`unresolvedSymbols` / `secretsFound` / `unmappedClaims` / `newSmells`) | `GATE-REDTEAM-DOCTRINE` | | | | [ ] | `0 / 0 / 0 / 0` required |
| 6a. Defect: Persistence / Restore Symmetry | `GATE-DEFECT-PERSISTENCE-SYMMETRY` | | | | [ ] | |
| 6b. Defect: Multi-Pass / N+1 Query Guard | `GATE-DEFECT-MULTIPASS-GUARD` | | | | [ ] | |
| 6c. Defect: Exception Contract Consistency | `GATE-DEFECT-EXCEPTION-CONTRACT` | | | | [ ] | |
| 6d. Defect: Observability & Trajectory Capture | `GATE-DEFECT-OBSERVABILITY-TRAJECTORY` | | | | [ ] | |
| 7. `rul-codegraph` MCP (`calls` / `max_affected_nodes` / `hub_fanout_delta`) | `GATE-RUL-CODEGRAPH` | | | | [ ] | `triage-state/<project>/benchmarks/codegraph-receipt.json` |
| 8. Dogfood Self-Host (`run_maintainer_selfcheck`) | `GATE-DOGFOOD-SELFHOST` | | | | [ ] | `maintainers/<project>/maintainer.yaml` |
| 9. Self-Rebuild & Re-Run (`gen N -> N+1`, `rebuilt`, `rerun_passed`) | `GATE-SELF-REBUILD-RERUN` | | | | [ ] | `triage-state/<project>/runtime-manifest.json` |
| Ext. Public API Compat | `GATE-PUBLIC-API-COMPAT` | | | | [ ] | |
| Ext. Supply-Chain Hygiene | `GATE-SUPPLYCHAIN-HYGIENE` | | | | [ ] | |
| Custom Runtime Gate(s) | `GATE-CUSTOM-*` | | | | [ ] | `maintainers/<project>/maintainer.yaml` |

### 2b. 20-Vital Before → After Summary (`V01`–`V20`)

Matches `AgentFrameworkVitals.DEFINITIONS` (`triage-state/vitals-baseline.json`). Maintain `--min-cache-rate=95.0 --enforce-ratchet` and zero regression on `V17`/`V18` (`criticalNoRegress`).

| ID | Vital | Level | Axis | Weight | Before | After | Delta | Status |
| --- | --- | --- | --- | ---: | ---: | ---: | ---: | --- |
| `V01` | BalancedArchitectureScore | L1 | Arch | `0.06` | | | | [ ] |
| `V02` | Acyclic Dependency Ratio | L1 | Arch | `0.05` | | | | [ ] |
| `V03` | Smell Reduction Rate | L1 | Arch | `0.05` | | | | [ ] |
| `V04` | Codegraph MCP Coverage | L1 | Arch | `0.04` | | | | [ ] |
| `V05` | LLM Prompt Cache Hit Rate | L2 | SKY | `0.06` | | | | [ ] |
| `V06` | Task Completion Rate | L2 | Goals | `0.06` | | | | [ ] |
| `V07` | Turn Efficiency Score | L2 | Goals | `0.05` | | | | [ ] |
| `V08` | Compile First-Pass Rate | L2 | Goals | `0.04` | | | | [ ] |
| `V09` | Primary LLM Hit Rate (`deepseek-flash`) | L2 | SKY | `0.04` | | | | [ ] |
| `V10` | CI Pass Rate | L3 | Gates | `0.06` | | | | [ ] |
| `V11` | CI Cancel Stability | L3 | Gates | `0.04` | | | | [ ] |
| `V12` | CI Cache Hit Rate | L3 | Rules | `0.05` | | | | [ ] |
| `V13` | CI Speed Index | L3 | Gates | `0.05` | | | | [ ] |
| `V14` | Diff Budget Compliance | L3 | Rules | `0.05` | | | | [ ] |
| `V15` | Sync Freshness (`M-SYNC-LAG`) | L4 | WHY | `0.03` | | | | [ ] |
| `V16` | PR Merge Velocity | L4 | WHY | `0.04` | | | | [ ] |
| `V17` | Redteam Doctrine Pass Rate *(no-regress)* | L4 | Sec | `0.08` | | | | [ ] |
| `V18` | Defect Invariant Coverage *(no-regress)* | L4 | Sec | `0.07` | | | | [ ] |
| `V19` | Self-Rebuild Dogfood Health | L4 | WHY | `0.04` | | | | [ ] |
| `V20` | Cross-Framework Learning Density | L4 | WHY | `0.04` | | | | [ ] |
| **ALL** | **Composite Weighted Score / KV-Prefix Cache** | **L1–L4** | **7 Axes** | **`1.00`** | | | | [ ] |

## 3. Cross-Reference & Learning

See [`docs/CROSS-LEARNING-TAXONOMY.md`](../docs/CROSS-LEARNING-TAXONOMY.md), [`docs/POLYGLOT-DOGFOOD-AND-CODEGRAPH.md`](../docs/POLYGLOT-DOGFOOD-AND-CODEGRAPH.md), [`docs/ECOSYSTEM.md`](../docs/ECOSYSTEM.md), and [`registry.yaml`](../registry.yaml).

- **Project Pair ID** (`registry.yaml`): ``
- **Upstream Issue** (`owner/repo#<n>` or `n/a`): ``
- **Fork PR / Arcade PR**: ``
- **Problem IDs** (`PROB-<JVM|TS|PY|ALL>-<PATTERN>`): ``
- **Gate IDs** (`GATE-<NAME>`): ``
- **Lesson IDs / Scope** (`LESSON-<NAME>` · `project | lang | cross-framework`): ``
- **Guild Channel(s)**:
  - [ ] `OSS/Agent-Harness Guild (JVM+Cross)`
  - [ ] `OSS/Agent-Harness Guild (TS+Py+Cross)`

## 4. Merge & Upstream Governance Checklist

- [ ] **Scope & SSOT**: Target repo matches a registered pair in `registry.yaml`; `triage-state/` and `maintainers/<project>/maintainer.yaml` validate against all 8 `schemas/*.schema.json` files.
- [ ] **Fork Internal Auto-Merge Policy** (`auto/arcade-*`, `auto/fix-*` only): Eligible **only** when target is a **fork** (never upstream) **AND** 100% of all 12 Vital Gates plus all blocking Extended/Custom gates pass (`all_vital_gates_passed == true`, `fork_auto_merge_eligible == true`) on the exact head SHA.
- [ ] **Upstream Protection**: Zero automated writes, PRs, issues, or comments sent to any upstream repository. Any upstream action requires explicit owner (`tuannx`) approval (and human DCO sign-off where required).
- [ ] **Studio MCP (`BP-M10`, `ADR-025`)**: Any Studio MCP v2 change keeps OAuth tokens in RAM only, enforces mandatory `(orgId, projectId)` scope, never auto-confirms Fleet `user_confirmation_required` actions, and stores only redacted fields in `triage-state/studio-mcp-registration.json`.
- [ ] **Workflow Triggers**: New/multi-repo workflows use manual `workflow_dispatch` only (no unapproved `schedule` / `cron` triggers).
- [ ] **No Fabricated Evidence**: Zero placeholder PR numbers, guessed SHAs, or fake benchmark scores (`unmappedClaims == 0`); AI-assisted work is disclosed honestly.
