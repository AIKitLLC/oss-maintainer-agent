#!/usr/bin/env bash
# Copyright 2026 AI Kit LLC. Apache-2.0.
# Builds and installs the pinned AIKitLLC/embabel-agent fork modules required by oss-maintainer-agent
# into the local Maven repository (~/.m2/repository) without requiring any private credentials.
set -euo pipefail

EMBABEL_FORK_REPO="${EMBABEL_FORK_REPO:-https://github.com/AIKitLLC/embabel-agent.git}"
EMBABEL_FORK_SHA="${EMBABEL_FORK_SHA:-d0c5cbc5e628145374133a29b5665eed4b3a04b9}"
EMBABEL_FORK_MODULES="${EMBABEL_FORK_MODULES:-embabel-agent-dependencies,embabel-agent-api,embabel-agent-jdbc}"

if [[ -n "${EMBABEL_FORK_DIR:-}" && -d "${EMBABEL_FORK_DIR}" ]]; then
  WORK_DIR="${EMBABEL_FORK_DIR}"
  CLEANUP=0
else
  WORK_DIR="$(mktemp -d)"
  CLEANUP=1
  trap 'if [[ "${CLEANUP}" -eq 1 ]]; then rm -rf "${WORK_DIR}"; fi' EXIT
  git init -q "${WORK_DIR}"
  git -C "${WORK_DIR}" remote add origin "${EMBABEL_FORK_REPO}"
  git -C "${WORK_DIR}" fetch --depth 1 origin "${EMBABEL_FORK_SHA}"
  git -C "${WORK_DIR}" checkout -q FETCH_HEAD
fi

echo "Installing fork embabel-agent (${EMBABEL_FORK_SHA:0:9}) modules: ${EMBABEL_FORK_MODULES}"
mvn -B -ntp -f "${WORK_DIR}/pom.xml" \
  -Dmaven.test.skip=true \
  -Dspotless.check.skip=true \
  -Dmaven.javadoc.skip=true \
  -Dmaven.source.skip=true \
  -pl "${EMBABEL_FORK_MODULES}" -am install
