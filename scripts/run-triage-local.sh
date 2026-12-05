#!/usr/bin/env bash
# Copyright 2026 AI Kit LLC. Apache-2.0.
# Safe local dry-run runner for oss-maintainer-agent (CP2).
# Never echoes credentials; always runs in read-only dry-run mode.

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

# Load local env file if present (gitignored). Do not print values.
if [[ -f "$ROOT_DIR/.env.local" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT_DIR/.env.local"
  set +a
fi

# Prefer JDK 21 on macOS when JAVA_HOME is not already JDK 21.
if [[ -z "${JAVA_HOME:-}" ]] || ! "$JAVA_HOME/bin/java" -version 2>&1 | grep -q '"21\.'; then
  if command -v /usr/libexec/java_home >/dev/null 2>&1; then
    if JDK21_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null)"; then
      export JAVA_HOME="$JDK21_HOME"
    fi
  fi
fi

JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
if ! "$JAVA_BIN" -version 2>&1 | grep -q '"21\.'; then
  echo "ERROR: JDK 21 is required (found: $("$JAVA_BIN" -version 2>&1 | head -n 1))" >&2
  exit 1
fi

mkdir -p "$ROOT_DIR/drafts"
export OSM_CACHE_PATH="${OSM_CACHE_PATH:-$ROOT_DIR/.osm-triage-cache.json}"
export OSM_OUTPUT_PATH="${OSM_OUTPUT_PATH:-$ROOT_DIR/drafts/triage-latest.md}"

if [[ ! -f "$ROOT_DIR/target/cp.txt" ]] || [[ "$ROOT_DIR/pom.xml" -nt "$ROOT_DIR/target/cp.txt" ]]; then
  mvn -q -B -ntp -DskipTests compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
else
  mvn -q -B -ntp -DskipTests compile
fi

"$JAVA_BIN" -cp "target/classes:$(cat target/cp.txt)" net.aikit.ossmaintainer.cli.OssMaintainerCli "$@"
