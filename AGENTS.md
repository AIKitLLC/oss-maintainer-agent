# Agents

This repository is a maintainer agent for open-source forks, built on Embabel (Apache-2.0).

## Review doctrine

Pull-request review follows the public ArcadeAttest review loop (https://github.com/arcade-red-team/arcade-attest, MIT License, Copyright (c) 2026 Tony Nguyen), pinned at commit `1ee3049faa6b3b6dfc5f5cf1cab5ad0d32006964`. The analyzer is arcade-agent (https://github.com/arcade-agent/arcade-agent, MIT License, Copyright (c) 2026 Duc Le). This repository does not run that Action today; the newest released version is v0.4.2 (`2d26423c085b1e9e7cc678bdbc393c31a64b6240`).

The verdict is `pass`, `warn`, or `block`. Every claim must map to evidence: a test name, an artifact field, or a commit SHA. No LLM judge. Agents may open pull requests; they never merge. The owner merges. This repository does not run a blocking doctrine workflow and does not use ArcadeAttest's on-chain or EAS features.

The organization-wide wording for the same review doctrine is kept in the public AIKitLLC/.github repository (https://github.com/AIKitLLC/.github). Prefer `AGENTS.md` on that repository's default branch when the file is present. This file adds repository-specific rules and wins on conflict.

## Score optimization across target forks

Every fix plan or fork PR proposed by this agent must follow the target fork's deterministic score gates (no LLM judge) and leave the repository strictly equal or healthier than baseline:

1. **Zero regression on Level 1 (Inter-Module)**: keep `0` inter-module cycles, `0` layer/forbid/unmapped conformance errors across all real Maven modules (`ARCADE_RECOVERY_MODE=maven-modules`).
2. **Optimize Level 2 (Per-Module FQN)**: avoid adding any new intra-module FQN package cycle or `high`-severity smell; prefer one-way `api`/`spi` -> `support`/`internal` package dependencies and opportunistically reduce smells in touched modules without breaking binary compatibility.
3. **Deterministic evidence in every PR**: record before/after ARCADE 2-level FQN deltas, Redteam Doctrine verdict (`AIKitLLC/redteam-doctrine`), and exact Maven test results.
