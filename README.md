# oss-maintainer-agent

A GOAP maintainer agent **built on the [Embabel Agent Framework](https://github.com/embabel/embabel-agent)** (Kotlin, JDK 21).
Not affiliated with Embabel.

It maintains the fork `AIKitLLC/embabel-agent`: checks sync lag, ranks open upstream issues (read-only),
and (later) prepares fix branches with tests inside the fork.

- **Dry-run by default.** No comment, close, merge or label tools exist. Writes, when enabled, target the fork only.
- Kill switch: create `~/.osm-kill` (or the absolute path in `OSM_KILL_FILE`; never resolved against the working directory) or set `OSM_KILL=1`.
- Rate cap: 20 req/min (hard max 30), enforced by a single gate on every outbound GitHub and LLM call. Fail-closed: when the cap is reached the call is blocked (or, if `rateLimitMaxWait` is set, delayed up to that wait, max 60 s), never sent anyway.
- No tokens in config or logs.

Design: [docs/DESIGN.md](docs/DESIGN.md)

```bash
mvn test
```

Dry-run live triage (read-only, prints a redacted Markdown draft; optionally set `OSM_GITHUB_READ_TOKEN` for higher GitHub read limits):

```bash
mvn -q -DskipTests compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
java -cp "target/classes:$(cat target/cp.txt)" net.aikit.ossmaintainer.cli.OssMaintainerCli --limit=25
```

Security: see [SECURITY.md](SECURITY.md).

License: Apache-2.0. See `LICENSE` and `NOTICE`.
