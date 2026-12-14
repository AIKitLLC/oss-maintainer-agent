#!/usr/bin/env bash
# Builds and installs AIKitLLC/rul-sqlite's `rulite-mcp` native sidecar binary cleanly outside git.
set -euo pipefail

RULITE_REPO="${RULITE_REPO:-https://github.com/AIKitLLC/rul-sqlite.git}"
RULITE_REF="${RULITE_REF:-feat/jvm-codegraph-and-doc-channel}"
RULITE_INSTALL_DIR="${RULITE_INSTALL_DIR:-${HOME}/.local/bin}"
WORK_DIR="${RULITE_BUILD_DIR:-/tmp/rulite-mcp-build-$$}"

cleanup() {
  rm -rf "${WORK_DIR}"
}
trap cleanup EXIT

if ! command -v cargo >/dev/null 2>&1; then
  echo "ERROR: Rust toolchain (cargo) is required to build rulite-mcp." >&2
  exit 1
fi

echo "Cloning ${RULITE_REPO} @ ${RULITE_REF}..."
git clone --depth 1 --branch "${RULITE_REF}" "${RULITE_REPO}" "${WORK_DIR}"
PINNED_SHA="$(git -C "${WORK_DIR}" rev-parse --short HEAD)"

echo "Building rulite-mcp (release) at ${PINNED_SHA}..."
cargo build --release --manifest-path "${WORK_DIR}/Cargo.toml" -p rulite-mcp

mkdir -p "${RULITE_INSTALL_DIR}"
cp "${WORK_DIR}/target/release/rulite-mcp" "${RULITE_INSTALL_DIR}/rulite-mcp"
chmod +x "${RULITE_INSTALL_DIR}/rulite-mcp"

echo "Installed: ${RULITE_INSTALL_DIR}/rulite-mcp ($(ls -lh "${RULITE_INSTALL_DIR}/rulite-mcp" | awk '{print $5}'), sha=${PINNED_SHA})"

# Smoke test stdio JSON-RPC initialize + describe (--rows 0)
printf '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05"}}\n{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}\n{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"rulite.execute","arguments":{"op":"describe","arguments":{}}}}\n' \
  | "${RULITE_INSTALL_DIR}/rulite-mcp" --rows 0
