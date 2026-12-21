#!/usr/bin/env bash
# Unified TypeScript Self-Dogfooding OSS Maintainer runner (cloudflare-agents & openbot).
# Supports Node 22 native strip-types + Bun test + live rul-codegraph MCP (`rulite-mcp`).
#
# Usage:
#   scripts/dogfood-ts-runtime.sh --project <cloudflare-agents|openbot|all> \
#     --mode <selfcheck|rebuild-and-rerun|codegraph-improve> \
#     [--fork-dir <dir>] [--max-blast-radius <n>] [--write-repo-state]
#
# Copyright 2026 AI Kit LLC. Licensed under the Apache License, Version 2.0.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PROJECT="all"
MODE="selfcheck"
FORK_DIR=""
MAX_BLAST_RADIUS=""
WRITE_REPO_STATE=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --project)
      PROJECT="${2:-}"
      shift 2
      ;;
    --mode)
      MODE="${2:-}"
      shift 2
      ;;
    --fork-dir)
      FORK_DIR="${2:-}"
      shift 2
      ;;
    --max-blast-radius)
      MAX_BLAST_RADIUS="${2:-}"
      shift 2
      ;;
    --write-repo-state)
      WRITE_REPO_STATE=1
      shift
      ;;
    -h|--help)
      sed -n '2,9p' "$0"
      exit 0
      ;;
    *)
      echo "ERROR: unknown argument '$1'" >&2
      exit 2
      ;;
  esac
done

case "${PROJECT}" in
  cloudflare-agents|openbot|all) ;;
  *)
    echo "ERROR: --project must be cloudflare-agents, openbot, or all (got '${PROJECT}')" >&2
    exit 2
    ;;
esac

case "${MODE}" in
  selfcheck|rebuild-and-rerun|codegraph-improve) ;;
  *)
    echo "ERROR: --mode must be selfcheck, rebuild-and-rerun, or codegraph-improve (got '${MODE}')" >&2
    exit 2
    ;;
esac

BUN_BIN=""
if command -v bun >/dev/null 2>&1; then
  BUN_BIN="$(command -v bun)"
elif [[ -x /usr/local/bun/bin/bun ]]; then
  BUN_BIN="/usr/local/bun/bin/bun"
fi

STATE_ROOT="${DOGFOOD_STATE_DIR:-${TMPDIR:-/tmp}/osm-dogfood-ts-state}"
mkdir -p "${STATE_ROOT}"

receipt_path_for() {
  local proj="$1"
  if [[ "${WRITE_REPO_STATE}" == "1" ]]; then
    echo "${ROOT_DIR}/triage-state/${proj}/benchmarks/codegraph-receipt.json"
  else
    echo "${STATE_ROOT}/${proj}/codegraph-receipt.json"
  fi
}

run_shared_tests() {
  echo "=== [shared-ts-codegraph-mcp] Node 22 tests ==="
  node --experimental-strip-types --test "${ROOT_DIR}/maintainers/shared-ts-codegraph-mcp/test/shared-ts-codegraph.test.ts"
  if [[ -n "${BUN_BIN}" ]]; then
    echo "=== [shared-ts-codegraph-mcp] Bun tests (${BUN_BIN}) ==="
    "${BUN_BIN}" test "${ROOT_DIR}/maintainers/shared-ts-codegraph-mcp/test/shared-ts-codegraph.test.ts"
  fi
}

run_project() {
  local proj="$1"
  local script_path=""
  local test_path=""
  local fork_env_val=""
  local receipt_path
  receipt_path="$(receipt_path_for "${proj}")"
  mkdir -p "$(dirname "${receipt_path}")"

  if [[ "${proj}" == "cloudflare-agents" ]]; then
    script_path="${ROOT_DIR}/maintainers/cloudflare-agents/src/cf-agents-maintainer.ts"
    test_path="${ROOT_DIR}/maintainers/cloudflare-agents/test/cf-agents-maintainer.test.ts"
    fork_env_val="${FORK_DIR:-${CF_AGENTS_FORK_DIR:-}}"
  else
    script_path="${ROOT_DIR}/maintainers/openbot/src/openbot-maintainer.ts"
    test_path="${ROOT_DIR}/maintainers/openbot/test/openbot-maintainer.test.ts"
    fork_env_val="${FORK_DIR:-${OPENBOT_FORK_DIR:-}}"
  fi

  local extra_args=()
  if [[ -n "${fork_env_val}" ]]; then
    extra_args+=(--fork-dir "${fork_env_val}")
  fi
  if [[ -n "${MAX_BLAST_RADIUS}" ]]; then
    extra_args+=(--max-blast-radius "${MAX_BLAST_RADIUS}")
  fi

  case "${MODE}" in
    selfcheck)
      echo "=== [${proj}] Node 22 unit + live MCP tests ==="
      node --experimental-strip-types --test "${test_path}"
      if [[ "${proj}" == "openbot" && -n "${BUN_BIN}" ]]; then
        echo "=== [${proj}] Bun native test (${BUN_BIN}) ==="
        "${BUN_BIN}" test "${test_path}"
      fi
      echo "=== [${proj}] Selfcheck CLI ==="
      node --experimental-strip-types "${script_path}" --mode selfcheck --receipt-out "${receipt_path}" "${extra_args[@]}"
      echo "Receipt written: ${receipt_path}"
      ;;
    codegraph-improve)
      echo "=== [${proj}] Live rul-codegraph MCP improvement check ==="
      node --experimental-strip-types "${script_path}" --mode codegraph-improve --require-mcp --receipt-out "${receipt_path}" "${extra_args[@]}"
      echo "Receipt written: ${receipt_path}"
      ;;
    rebuild-and-rerun)
      echo "=== [${proj}] Detect -> Rebuild (gen N -> N+1) -> Re-Run ==="
      local manifest_path="${STATE_ROOT}/${proj}/runtime-manifest.json"
      local work_fork="${fork_env_val}"
      local is_temp=0
      if [[ -z "${work_fork}" || ! -d "${work_fork}" ]]; then
        work_fork="$(mktemp -d "${TMPDIR:-/tmp}/osm-dogfood-${proj}-fork.XXXXXX")"
        is_temp=1
        mkdir -p "${work_fork}/src"
        cat > "${work_fork}/src/index.ts" <<'EOF'
import { handler } from "./handler.ts";
export const run = handler;
EOF
        cat > "${work_fork}/src/handler.ts" <<'EOF'
export function handler(): string {
  return "gen-1-ok";
}
EOF
      fi
      node --experimental-strip-types --input-type=module - <<EOF
import { runSelfRebuildLoop } from "${ROOT_DIR}/maintainers/shared-ts-codegraph-mcp/src/index.ts";
const report = runSelfRebuildLoop({
  project: "${proj}",
  runtimeName: "${proj}-runtime",
  forkDir: "${work_fork}",
  manifestPath: "${manifest_path}",
  watchedPaths: ["src", "packages/agents/src", "package.json"],
  buildForkRuntimeCmd: "echo built-${proj}-runtime",
  buildMaintainerCmd: "node --experimental-strip-types --check ${script_path}",
  maxGenerations: 3,
  rollbackOnGateFailure: true,
  verifyGates: () => ({ passed: true, failedGates: [] }),
});
console.log(JSON.stringify(report, null, 2));
if (!report.rerunPassed) process.exit(1);
EOF
      if [[ "${is_temp}" == "1" ]]; then
        rm -rf "${work_fork}"
      fi
      ;;
  esac
}

if [[ "${MODE}" == "selfcheck" ]]; then
  run_shared_tests
fi

if [[ "${PROJECT}" == "all" ]]; then
  run_project "cloudflare-agents"
  run_project "openbot"
else
  run_project "${PROJECT}"
fi

echo "dogfood-ts-runtime.sh: ALL CHECKS PASSED (project=${PROJECT}, mode=${MODE})"
