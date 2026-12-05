# Security Policy

## Supported versions

This project is in early development (`0.1.0-SNAPSHOT`). Security fixes are applied on the default branch.

## Reporting a vulnerability

Please use [GitHub private vulnerability reporting](https://docs.github.com/en/code-security/security-advisories/guidance-on-reporting-and-writing-information-about-vulnerabilities/privately-reporting-a-security-vulnerability) on this repository (Security → Report a vulnerability).

Do not open a public issue, pull request, or discussion for a suspected vulnerability. Do not include production secrets in a report beyond what is needed to reproduce the issue.

We aim to acknowledge reports within five business days.

## Scope notes

- The agent runs in dry-run mode by default and does not write to GitHub unless explicitly configured.
- There are no tools to comment, close, merge, review, or label issues or pull requests.
- When writes are enabled, they are limited to creating a branch and opening a pull request on the configured fork. Upstream repositories are read-only.
- A kill switch is available: create a `.osm-kill` file in the home directory (or at the absolute path in `OSM_KILL_FILE`) or set `OSM_KILL=1`.
