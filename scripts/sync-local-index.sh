#!/usr/bin/env bash
# Sync upstream + fork GitHub metadata into a local SQLite FTS5 index via
# https://github.com/AIKitLLC/github-assets-indexer (github-local-indexer).
# Uses GITHUB_LOCAL_INDEXER_GLOBAL=1 (~/.local/share) so the repository working
# tree stays clean and zero database artifacts are written into git.
set -euo pipefail

UPSTREAM="${OSM_UPSTREAM_REPO:-embabel/embabel-agent}"
FORK="${OSM_FORK_REPO:-AIKitLLC/embabel-agent}"

if ! command -v github-local-indexer >/dev/null 2>&1; then
  echo "github-local-indexer is not installed."
  echo "Install from https://github.com/AIKitLLC/github-assets-indexer (cargo install --path .)."
  exit 1
fi

export GITHUB_LOCAL_INDEXER_GLOBAL=1

for repo in "$UPSTREAM" "$FORK"; do
  if ! github-local-indexer repo list 2>/dev/null | grep -Fq "$repo"; then
    github-local-indexer repo add "$repo"
  fi
  github-local-indexer sync "$repo" --wait
done

github-local-indexer status
