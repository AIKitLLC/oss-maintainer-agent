#!/usr/bin/env bash
# Copyright 2026 AI Kit LLC. Licensed under the Apache License, Version 2.0.
#
# Wrapper for net.aikit.ossmaintainer.studiomcp.StudioMcpMainKt.
# Supports:
#   --mode dry-run-plan
#   --mode register [--unix-socket <sock>] [--org <slug|id>] [--studio-project <id|name>]
#   --mode oauth-login-and-register
#   --mode serve-stdio
#   --mode serve-http [--host 127.0.0.1] [--port 8788] [--http-path /mcp]
#   --mode emit-mcp-config [<path>]
#
# All build output is routed to stderr so --mode serve-stdio keeps stdout strictly JSON-RPC 2.0.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
MVN_LOCK="${OSM_MVN_LOCK:-/tmp/osm-mvn.lock}"
SETTINGS_FILE="${REPO_ROOT}/.mvn/public-maven-settings.xml"
CP_CACHE="${REPO_ROOT}/target/studiomcp.cp"
CLASSES_DIR="${REPO_ROOT}/target/classes"
MAIN_CLASS="net.aikit.ossmaintainer.studiomcp.StudioMcpMainKt"

usage() {
  cat <<'EOF'
Usage: scripts/register-studio-mcp.sh [OPTIONS]

Modes:
  --mode dry-run-plan              Print offline ADR-025 registration plan JSON (default)
  --mode register                  Register/sync against Studio MCP v2 (--unix-socket or --bearer-env)
  --mode oauth-login-and-register  1-click Cloud OAuth (BP-M10, RAM-only token) + register
  --mode serve-stdio               Run inbound oss-maintainer-mcp server over stdio JSON-RPC 2.0
  --mode serve-http                Run inbound oss-maintainer-mcp server over Streamable HTTP (/mcp)
  --mode emit-mcp-config [path]    Emit .mcp.json wiring oss-maintainer-mcp, rul-codegraph-mcp, aikit-studio

Options:
  --repo-root <dir>                Repository root containing registry.yaml (default: repo parent)
  --studio-origin <url>            Studio origin URL (default: https://studio-api.ai-kit.net)
  --mcp-path <path>                Studio MCP v2 path (default: /mcp/v2)
  --unix-socket <path>             Local 0600 AF_UNIX RAM proxy socket
  --org <slug|id>                  Target Studio organization (default: AIKitLLC)
  --studio-project <id|name>       Target Studio project under org (ADR-025)
  --create-project-if-missing      Create 'OSS Maintainer Polyglot Harness' if missing
  --public-mcp-url <https://...>   Register remote oss-maintainer-mcp via POST /mcp-servers
  --register-fleet-agent           Initiate two-step Fleet agent registration
  --confirmation-token <token>     Single-use Fleet confirmation token (only after human approval)
  --write-receipt                  Write redacted triage-state/studio-mcp-registration.json
  --receipt-path <path>            Override receipt output path
  --emit-mcp-config <path>         Output path for generated .mcp.json
  --host <host>                    Bind host for serve-http (default: 127.0.0.1)
  --port <port>                    Bind port for serve-http (default: 8788)
  --http-path <path>               HTTP path for serve-http (default: /mcp)
  --bearer-env <ENV_NAME>          Env var name holding bearer token (never raw token on CLI)
  -h, --help                       Show this help text and exit
EOF
}

HAS_REPO_ROOT=0
for arg in "$@"; do
  case "${arg}" in
    -h|--help)
      usage
      exit 0
      ;;
    --repo-root|--repo-root=*)
      HAS_REPO_ROOT=1
      ;;
  esac
done

mvn_locked() {
  if command -v flock >/dev/null 2>&1; then
    flock -w 240 "${MVN_LOCK}" mvn "$@"
  else
    mvn "$@"
  fi
}

ensure_classpath() {
  local need_build=0
  if [[ ! -d "${CLASSES_DIR}/net/aikit/ossmaintainer/studiomcp" || ! -s "${CP_CACHE}" ]]; then
    need_build=1
  elif [[ "${REPO_ROOT}/pom.xml" -nt "${CP_CACHE}" ]]; then
    need_build=1
  elif [[ -n "$(find "${REPO_ROOT}/src/main/kotlin" -type f -newer "${CLASSES_DIR}/net/aikit/ossmaintainer/studiomcp/StudioMcpMainKt.class" -print -quit 2>/dev/null || true)" ]]; then
    need_build=1
  fi

  if [[ "${need_build}" -eq 1 ]]; then
    local mvn_settings=()
    [[ -f "${SETTINGS_FILE}" ]] && mvn_settings=(-s "${SETTINGS_FILE}")
    mkdir -p "${REPO_ROOT}/target"
    mvn_locked -B -ntp -q "${mvn_settings[@]}" -f "${REPO_ROOT}/pom.xml" \
      -DskipTests compile dependency:build-classpath -Dmdep.outputFile="${CP_CACHE}" >&2
  fi
}

ensure_classpath
RUNTIME_CP="${CLASSES_DIR}:$(cat "${CP_CACHE}")"

EXTRA_ARGS=()
if [[ "${HAS_REPO_ROOT}" -eq 0 ]]; then
  EXTRA_ARGS=(--repo-root "${REPO_ROOT}")
fi

exec java -cp "${RUNTIME_CP}" "${MAIN_CLASS}" "${EXTRA_ARGS[@]}" "$@"
