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

## 2. Vital Gates & `M-SYNC-LAG` (Before → After → Delta)

All 6 Vital Gates (including all 4 Defect Invariants) must pass (`all_vital_gates_passed == true`) for `auto/arcade-*` or `auto/fix-*` fork auto-merge eligibility.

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

## 3. Cross-Reference & Learning

See [`docs/CROSS-LEARNING-TAXONOMY.md`](../docs/CROSS-LEARNING-TAXONOMY.md) and [`registry.yaml`](../registry.yaml).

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

- [ ] **Scope & SSOT**: Target repo matches a registered pair in `registry.yaml`; `triage-state/<project>/` updates validate against `schemas/*.schema.json`.
- [ ] **Fork Internal Auto-Merge Policy** (`auto/arcade-*`, `auto/fix-*` only): Eligible **only** when target is a **fork** (never upstream) **AND** 100% of Vital Gates pass (`all_vital_gates_passed == true`, `fork_auto_merge_eligible == true`) on the exact head SHA.
- [ ] **Upstream Protection**: Zero automated writes, PRs, issues, or comments sent to any upstream repository. Any upstream action requires explicit owner (`tuannx`) approval (and human DCO sign-off where required).
- [ ] **Workflow Triggers**: New/multi-repo workflows use manual `workflow_dispatch` only (no unapproved `schedule` / `cron` triggers).
- [ ] **No Fabricated Evidence**: Zero placeholder PR numbers, guessed SHAs, or fake benchmark scores (`unmappedClaims == 0`); AI-assisted work is disclosed honestly.
