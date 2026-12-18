# Contributing to oss-maintainer-agent

Thanks for your interest! This is a GOAP maintainer agent built on the
Embabel Agent Framework (Kotlin, JDK 21). It is dry-run by default:
no comment, close, merge, or label actions exist in the agent itself.

## Getting started

Prerequisites: JDK 21 and Maven.

```bash
mvn test
```

Local dry-run (read-only; `--llm=off` is a pure deterministic $0 mode):

```bash
cp .env.example .env.local
./scripts/run-triage-local.sh --limit=25
```

## Picking a first contribution

Issues labeled `good first issue` are scoped to be self-contained,
with concrete reproduction/test commands and acceptance criteria.
Comment on the issue before starting so work is not duplicated.

## Pull requests

- Keep each PR to one concern; include the exact test command you ran
  and its result in the PR description.
- Every claim should map to evidence: a test name, an artifact field,
  or a commit SHA. No LLM-judge verdicts.
- AI-assisted contributions are welcome; please disclose them honestly.
- Maintainers review and merge; please do not merge your own PR.

## Security

See [SECURITY.md](SECURITY.md). Never commit tokens or secrets;
no tokens belong in config or logs.

License: Apache-2.0. See `LICENSE` and `NOTICE`.
