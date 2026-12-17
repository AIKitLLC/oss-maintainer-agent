#!/usr/bin/env bash
# Copyright 2026 AI Kit LLC. Apache-2.0.
# Lightweight GitHub Issues coordination layer (label: arcade-claim) so parallel
# ARCADE optimizer lanes (Gemini, Colab RUL Inference, local MLX) never collide on
# the same task or module. Stale claims older than CLAIM_TTL_SEC (default 7200s) are
# automatically ignored (and closed when write access is available).
set -euo pipefail

CLAIM_REPO="${OSM_CLAIM_REPO:-AIKitLLC/oss-maintainer-agent}"
CLAIM_LABEL="${OSM_CLAIM_LABEL:-arcade-claim}"
CLAIM_TTL_SEC="${OSM_CLAIM_TTL_SEC:-7200}"
CMD="${1:-list}"
shift || true

py_bin="${PYTHON3_BIN:-python3}"
if [[ -x /opt/homebrew/bin/python3 ]]; then
  py_bin="/opt/homebrew/bin/python3"
fi

case "${CMD}" in
  list)
    # Public read-only query; prints comma-separated active taskIds to stdout.
    RAW_JSON=""
    if command -v gh >/dev/null 2>&1 && gh auth status >/dev/null 2>&1; then
      RAW_JSON="$(gh api "repos/${CLAIM_REPO}/issues?state=open&labels=${CLAIM_LABEL}&per_page=50" 2>/dev/null || echo '[]')"
    else
      AUTH_HDR=()
      [[ -n "${GITHUB_TOKEN:-}" ]] && AUTH_HDR=(-H "Authorization: Bearer ${GITHUB_TOKEN}")
      RAW_JSON="$(curl -sfL -H "Accept: application/vnd.github+json" -H "User-Agent: oss-maintainer-agent" "${AUTH_HDR[@]}" \
        "https://api.github.com/repos/${CLAIM_REPO}/issues?state=open&labels=${CLAIM_LABEL}&per_page=50" 2>/dev/null || echo '[]')"
    fi
    printf '%s' "${RAW_JSON:-[]}" | "${py_bin}" - "${CLAIM_TTL_SEC}" <<'PY'
import datetime, json, sys
ttl = int(sys.argv[1])
now = datetime.datetime.now(datetime.timezone.utc)
try:
    items = json.loads(sys.stdin.read() or "[]")
except Exception:
    items = []
if not isinstance(items, list):
    items = []
active = []
for it in items:
    if "pull_request" in it:
        continue
    title = (it.get("title") or "").strip()
    if not title.startswith("[arcade-claim] "):
        continue
    task_id = title.removeprefix("[arcade-claim] ").strip()
    created = datetime.datetime.fromisoformat(it["created_at"].replace("Z", "+00:00"))
    if (now - created).total_seconds() <= ttl and task_id:
        active.append(task_id)
print(",".join(sorted(set(active))))
PY
    ;;

  claim)
    TASK_ID="${1:?Usage: arcade-claim.sh claim <task_id> [lane]}"
    LANE="${2:-unknown-lane}"
    # Check if an active claim already exists
    ACTIVE="$(bash "$0" list)"
    if [[ ",${ACTIVE}," == *",${TASK_ID},"* ]]; then
      echo "ALREADY_CLAIMED:${TASK_ID}" >&2
      exit 10
    fi
    URL="$(gh issue create -R "${CLAIM_REPO}" \
      --label "${CLAIM_LABEL}" \
      --title "[arcade-claim] ${TASK_ID}" \
      --body "Claimed by lane \`${LANE}\` at \`$(date -u +%Y-%m-%dT%H:%M:%SZ)\` (TTL: ${CLAIM_TTL_SEC}s). Auto-closed when batch finishes.")"
    echo "${URL##*/}"
    ;;

  release)
    ISSUE_NUM="${1:?Usage: arcade-claim.sh release <issue_num> [summary]}"
    SUMMARY="${2:-Completed batch run.}"
    gh issue close "${ISSUE_NUM}" -R "${CLAIM_REPO}" --comment "${SUMMARY}" >/dev/null
    ;;

  *)
    echo "Usage: $0 {list|claim <task_id> [lane]|release <issue_num> [summary]}" >&2
    exit 2
    ;;
esac
