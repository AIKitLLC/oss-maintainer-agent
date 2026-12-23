#!/usr/bin/env bash
# Copyright 2026 AI Kit LLC. Apache-2.0.
# Builds and installs embabel-build parent POMs and the pinned AIKitLLC/embabel-agent
# fork modules into ~/.m2/repository using only public Maven Central (no private credentials,
# no repo.embabel.com calls). Fast-paths when cached artifacts are already present.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
SETTINGS_FILE="${MAVEN_SETTINGS_FILE:-${REPO_ROOT}/.mvn/public-maven-settings.xml}"
M2_REPO="${MAVEN_REPO_LOCAL:-${HOME}/.m2/repository}"

EMBABEL_BUILD_ONLY=0
TARGET_POM=""
for arg in "$@"; do
  case "${arg}" in
    --embabel-build-only) EMBABEL_BUILD_ONLY=1 ;;
    --target-pom=*) TARGET_POM="${arg#--target-pom=}" ;;
  esac
done

EMBABEL_BUILD_REPO="${EMBABEL_BUILD_REPO:-https://github.com/embabel/embabel-build.git}"
EMBABEL_BUILD_REF="${EMBABEL_BUILD_REF:-main}"
if [[ -z "${EMBABEL_BUILD_VERSION:-}" && -n "${TARGET_POM}" && -f "${TARGET_POM}" ]]; then
  EMBABEL_BUILD_VERSION="$(awk '/<artifactId>embabel-build-parent<\/artifactId>/{f=1;next} f && /<version>/{gsub(/.*<version>|<\/version>.*/,""); gsub(/^[[:space:]]+|[[:space:]]+$/,""); print; exit}' "${TARGET_POM}")"
fi
EMBABEL_BUILD_VERSION="${EMBABEL_BUILD_VERSION:-2.0.6-SNAPSHOT}"

EMBABEL_FORK_REPO="${EMBABEL_FORK_REPO:-https://github.com/AIKitLLC/embabel-agent.git}"
EMBABEL_FORK_SHA="${EMBABEL_FORK_SHA:-d0c5cbc5e628145374133a29b5665eed4b3a04b9}"
EMBABEL_FORK_VERSION="${EMBABEL_FORK_VERSION:-1.5.6-SNAPSHOT}"
EMBABEL_FORK_MODULES="${EMBABEL_FORK_MODULES:-embabel-agent-dependencies,embabel-agent-api,embabel-agent-jdbc}"

MVN_SETTINGS_ARGS=()
if [[ -f "${SETTINGS_FILE}" ]]; then
  MVN_SETTINGS_ARGS=(-s "${SETTINGS_FILE}")
fi

export GIT_TERMINAL_PROMPT=0

find "${M2_REPO}" -name '*.lastUpdated' -delete 2>/dev/null || true

MVN_HTTP_ARGS=(
  "-Daether.transport.http.retryHandler.count=6"
  "-Daether.transport.http.retryHandler.interval=2000"
  "-Daether.transport.http.retryHandler.intervalMax=15000"
  "-Daether.transport.http.retryHandler.serviceUnavailable=429,503"
  "-Daether.transport.http.maxConnectionsPerRoute=4"
  "-Daether.connector.basic.threads=2"
)

GIT_NET_ARGS=(
  -c http.lowSpeedLimit=1000
  -c http.lowSpeedTime=60
)

git_retry() {
  local attempt=1
  while true; do
    if git "${GIT_NET_ARGS[@]}" "$@"; then
      return 0
    fi
    if [[ "${attempt}" -ge 2 ]]; then
      return 1
    fi
    echo "Transient git failure (attempt ${attempt}/2); retrying in 5s..." >&2
    sleep 5
    attempt=$((attempt + 1))
  done
}

# 1. Install embabel-build parent POMs from public source (cached fast-path; auto-resolves exact commit/tag for version)
BUILD_MARKER="${M2_REPO}/com/embabel/build/embabel-build-parent/${EMBABEL_BUILD_VERSION}/embabel-build-parent-${EMBABEL_BUILD_VERSION}.pom"
if [[ "${FORCE_INSTALL:-0}" == "1" || ! -f "${BUILD_MARKER}" ]]; then
  BUILD_TMP="$(mktemp -d)"
  trap 'rm -rf "${BUILD_TMP}"' EXIT
  echo "Installing embabel-build (${EMBABEL_BUILD_VERSION}) from ${EMBABEL_BUILD_REPO}..."
  if ! git "${GIT_NET_ARGS[@]}" clone --depth 30 --branch "${EMBABEL_BUILD_REF}" -q "${EMBABEL_BUILD_REPO}" "${BUILD_TMP}"; then
    echo "Transient git clone failure (attempt 1/2); retrying in 5s..." >&2
    rm -rf "${BUILD_TMP}"
    BUILD_TMP="$(mktemp -d)"
    sleep 5
    git "${GIT_NET_ARGS[@]}" clone --depth 30 --branch "${EMBABEL_BUILD_REF}" -q "${EMBABEL_BUILD_REPO}" "${BUILD_TMP}"
  fi
  MATCHED_REF=""
  if grep -q "<version>${EMBABEL_BUILD_VERSION}</version>" "${BUILD_TMP}/pom.xml"; then
    MATCHED_REF="HEAD"
  else
    for candidate_tag in "v${EMBABEL_BUILD_VERSION}" "embabel-build-parent-${EMBABEL_BUILD_VERSION}"; do
      if git -C "${BUILD_TMP}" fetch --depth 1 -q origin "refs/tags/${candidate_tag}:refs/tags/${candidate_tag}" 2>/dev/null; then
        git -C "${BUILD_TMP}" checkout -q "tags/${candidate_tag}"
        if grep -q "<version>${EMBABEL_BUILD_VERSION}</version>" "${BUILD_TMP}/pom.xml"; then
          MATCHED_REF="${candidate_tag}"
          break
        fi
      fi
    done
    if [[ -z "${MATCHED_REF}" ]]; then
      for sha in $(git -C "${BUILD_TMP}" log --format=%H -n 30); do
        pom_txt="$(git -C "${BUILD_TMP}" show "${sha}:pom.xml" 2>/dev/null || true)"
        if [[ "${pom_txt}" == *"<version>${EMBABEL_BUILD_VERSION}</version>"* ]]; then
          git -C "${BUILD_TMP}" checkout -q "${sha}"
          MATCHED_REF="${sha}"
          break
        fi
      done
    fi
  fi
  if [[ -z "${MATCHED_REF}" ]]; then
    echo "ERROR: Could not locate embabel-build commit/tag matching version ${EMBABEL_BUILD_VERSION}" >&2
    exit 1
  fi
  echo "Resolved embabel-build ${EMBABEL_BUILD_VERSION} at ${MATCHED_REF}"
  mvn -B -ntp "${MVN_SETTINGS_ARGS[@]}" "${MVN_HTTP_ARGS[@]}" "-Dmaven.repo.local=${M2_REPO}" \
    -Dspotless.check.skip=true -Dspotless.apply.skip=true \
    -f "${BUILD_TMP}/pom.xml" install
  rm -rf "${BUILD_TMP}"
  trap - EXIT
else
  echo "embabel-build ${EMBABEL_BUILD_VERSION} already cached in ${M2_REPO}."
fi

if [[ "${EMBABEL_BUILD_ONLY}" -eq 1 ]]; then
  exit 0
fi

# 2. Fast-path if pinned fork modules (and matching HEAD SHA + module list) are already cached
MOD_HASH="$(printf '%s' "${EMBABEL_FORK_MODULES}" | cksum | awk '{print $1}')"
STAMP_FILE="${M2_REPO}/com/embabel/agent/.aikit-installed-${EMBABEL_FORK_VERSION}-${MOD_HASH}"
API_MARKER="${M2_REPO}/com/embabel/agent/embabel-agent-api/${EMBABEL_FORK_VERSION}/embabel-agent-api-${EMBABEL_FORK_VERSION}.jar"
JDBC_MARKER="${M2_REPO}/com/embabel/agent/embabel-agent-jdbc/${EMBABEL_FORK_VERSION}/embabel-agent-jdbc-${EMBABEL_FORK_VERSION}.jar"
TARGET_SHA="${EMBABEL_FORK_SHA}"
if [[ -n "${EMBABEL_FORK_DIR:-}" && -d "${EMBABEL_FORK_DIR}/.git" ]]; then
  TARGET_SHA="$(git -C "${EMBABEL_FORK_DIR}" rev-parse HEAD)"
fi
if [[ "${FORCE_INSTALL:-0}" != "1" && -f "${API_MARKER}" && -f "${JDBC_MARKER}" ]]; then
  if [[ -f "${STAMP_FILE}" && "$(cat "${STAMP_FILE}")" == "${TARGET_SHA}" ]]; then
    echo "Fork embabel-agent (${TARGET_SHA:0:9}) modules already cached in ${M2_REPO}; skipping rebuild."
    exit 0
  fi
  if [[ -z "${EMBABEL_FORK_DIR:-}" ]]; then
    echo "Fork embabel-agent (${EMBABEL_FORK_VERSION}) already cached in ${M2_REPO}; skipping rebuild."
    exit 0
  fi
fi

if [[ -n "${EMBABEL_FORK_DIR:-}" && -d "${EMBABEL_FORK_DIR}" ]]; then
  WORK_DIR="${EMBABEL_FORK_DIR}"
  CLEANUP=0
else
  WORK_DIR="$(mktemp -d)"
  CLEANUP=1
  trap 'if [[ "${CLEANUP}" -eq 1 ]]; then rm -rf "${WORK_DIR}"; fi' EXIT
  git init -q "${WORK_DIR}"
  git -C "${WORK_DIR}" remote add origin "${EMBABEL_FORK_REPO}"
  git_retry -C "${WORK_DIR}" fetch --depth 1 origin "${EMBABEL_FORK_SHA}"
  git -C "${WORK_DIR}" checkout -q FETCH_HEAD
fi

echo "Installing fork embabel-agent (${TARGET_SHA:0:9}) modules: ${EMBABEL_FORK_MODULES}"
if [[ "${EMBABEL_FORK_MODULES}" == "ALL" ]]; then
  mvn -B -ntp -T 1C "${MVN_SETTINGS_ARGS[@]}" "${MVN_HTTP_ARGS[@]}" "-Dmaven.repo.local=${M2_REPO}" \
    -f "${WORK_DIR}/pom.xml" \
    -DskipTests -Dmaven.test.skip=false \
    -Dspotless.check.skip=true \
    -Dmaven.javadoc.skip=true \
    -Dmaven.source.skip=true \
    -Dmaven.gitcommitid.skip=true \
    install
else
  mvn -B -ntp -T 1C "${MVN_SETTINGS_ARGS[@]}" "${MVN_HTTP_ARGS[@]}" "-Dmaven.repo.local=${M2_REPO}" \
    -f "${WORK_DIR}/pom.xml" \
    -Dmaven.test.skip=true \
    -Dspotless.check.skip=true \
    -Dmaven.javadoc.skip=true \
    -Dmaven.source.skip=true \
    -Dmaven.gitcommitid.skip=true \
    -pl "${EMBABEL_FORK_MODULES}" -am install
fi
mkdir -p "$(dirname "${STAMP_FILE}")"
printf '%s\n' "${TARGET_SHA}" > "${STAMP_FILE}"
