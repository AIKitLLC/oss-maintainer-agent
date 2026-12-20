#!/usr/bin/env bash
# Unified runner for Python self-dogfooding OSS maintainers (`wayflow`, `agent-spec`).
# Supports: --project <wayflow|agent-spec|all> --mode <selfcheck|rebuild-and-rerun|codegraph-improve> [--fork-dir <dir>] [--mcp-bin <path>] [--write-state]
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PROJECT=""
MODE="selfcheck"
FORK_DIR=""
MCP_BIN="${OSM_RULITE_MCP_BIN:-${HOME}/.local/bin/rulite-mcp}"
RECEIPT_OUT=""
MANIFEST_OUT=""
WRITE_STATE=0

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
    --mcp-bin)
      MCP_BIN="${2:-}"
      shift 2
      ;;
    --receipt-out)
      RECEIPT_OUT="${2:-}"
      shift 2
      ;;
    --manifest-out)
      MANIFEST_OUT="${2:-}"
      shift 2
      ;;
    --write-state)
      WRITE_STATE=1
      shift
      ;;
    -h|--help)
      echo "Usage: $0 --project <wayflow|agent-spec|all> --mode <selfcheck|rebuild-and-rerun|codegraph-improve> [--fork-dir <dir>] [--mcp-bin <path>] [--receipt-out <path>] [--manifest-out <path>] [--write-state]"
      exit 0
      ;;
    *)
      echo "ERROR: Unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

case "${PROJECT}" in
  wayflow) PROJECTS=("wayflow") ;;
  agent-spec) PROJECTS=("agent-spec") ;;
  all) PROJECTS=("wayflow" "agent-spec") ;;
  *)
    echo "ERROR: --project must be one of: wayflow, agent-spec, all (got '${PROJECT}')" >&2
    exit 2
    ;;
esac

case "${MODE}" in
  selfcheck|rebuild-and-rerun|codegraph-improve) ;;
  *)
    echo "ERROR: --mode must be one of: selfcheck, rebuild-and-rerun, codegraph-improve (got '${MODE}')" >&2
    exit 2
    ;;
esac

PY_BIN="${PYTHON3_BIN:-python3}"
if ! command -v "${PY_BIN}" >/dev/null 2>&1; then
  echo "ERROR: python3 is required." >&2
  exit 1
fi

# Prevent polluting git tree with __pycache__ when invoked during verification.
export PYTHONDONTWRITEBYTECODE=1

SHARED_PATH="${ROOT_DIR}/maintainers/shared_py_codegraph_mcp"
OVERALL_RC=0

for proj in "${PROJECTS[@]}"; do
  echo "=== [dogfood-py-runtime] project=${proj} mode=${MODE} ==="
  case "${proj}" in
    wayflow)
      MOD_DIR="${ROOT_DIR}/maintainers/wayflow"
      MOD_NAME="wayflow_maintainer"
      ENV_FORK="${WAYFLOW_FORK_DIR:-}"
      ;;
    agent-spec)
      MOD_DIR="${ROOT_DIR}/maintainers/agent-spec"
      MOD_NAME="agentspec_maintainer"
      ENV_FORK="${AGENTSPEC_FORK_DIR:-}"
      ;;
  esac

  EFFECTIVE_FORK="${FORK_DIR:-${ENV_FORK}}"
  RUN_ARGS=(--mode "${MODE}" --mcp-bin "${MCP_BIN}")
  if [[ -n "${EFFECTIVE_FORK}" ]]; then
    RUN_ARGS+=(--fork-dir "${EFFECTIVE_FORK}")
  fi
  if [[ -n "${RECEIPT_OUT}" ]]; then
    RUN_ARGS+=(--receipt-out "${RECEIPT_OUT}")
  fi
  if [[ -n "${MANIFEST_OUT}" ]]; then
    RUN_ARGS+=(--manifest-out "${MANIFEST_OUT}")
  fi
  if [[ "${WRITE_STATE}" == "1" ]]; then
    RUN_ARGS+=(--write-state)
  fi

  # Prefer isolated .dogfood-venv when present so real wayflowcore / pyagentspec wheels load.
  PROJ_PY="${PY_BIN}"
  if [[ -x "${MOD_DIR}/.dogfood-venv/bin/python" ]]; then
    PROJ_PY="${MOD_DIR}/.dogfood-venv/bin/python"
  fi

  if ! PYTHONPATH="${SHARED_PATH}:${MOD_DIR}" "${PROJ_PY}" -m "${MOD_NAME}" "${RUN_ARGS[@]}"; then
    echo "ERROR: ${proj} maintainer (${MODE}) failed" >&2
    OVERALL_RC=1
  fi
done

exit "${OVERALL_RC}"
