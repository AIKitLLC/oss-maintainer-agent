#!/usr/bin/env bash
# Copyright 2026 AI Kit LLC.
# Licensed under the Apache License, Version 2.0.
# Updates the living 20-Vital Tracker issue strictly inside AIKitLLC/oss-maintainer-agent.
# NEVER targets any upstream repository or foreign fork.
set -euo pipefail

ALLOWED_REPO="AIKitLLC/oss-maintainer-agent"
MARKER="<!-- osm-vitals-tracker:v1 -->"
REPO="${ALLOWED_REPO}"
ISSUE_NUM="91"
BODY_FILE=""
COMMENT_FILE=""
DRY_RUN="false"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --repo)
      REPO="$2"
      shift 2
      ;;
    --issue)
      ISSUE_NUM="$2"
      shift 2
      ;;
    --body-file)
      BODY_FILE="$2"
      shift 2
      ;;
    --comment-file)
      COMMENT_FILE="$2"
      shift 2
      ;;
    --dry-run)
      DRY_RUN="true"
      shift
      ;;
    -h|--help)
      echo "Usage: $0 --issue <num> [--repo AIKitLLC/oss-maintainer-agent] [--body-file <md>] [--comment-file <md>] [--dry-run]"
      exit 0
      ;;
    *)
      echo "ERROR: Unknown argument '$1'" >&2
      exit 2
      ;;
  esac
done

if [[ "${REPO}" != "${ALLOWED_REPO}" ]]; then
  echo "ERROR: Refusing to update issue on '${REPO}'. Strictly locked to owned repo '${ALLOWED_REPO}'." >&2
  exit 1
fi

if [[ ! "${ISSUE_NUM}" =~ ^[0-9]+$ ]]; then
  echo "ERROR: --issue must be a positive integer (got '${ISSUE_NUM}')" >&2
  exit 1
fi

if [[ -z "${BODY_FILE}" && -z "${COMMENT_FILE}" ]]; then
  echo "ERROR: At least one of --body-file or --comment-file is required." >&2
  exit 1
fi

if [[ -n "${BODY_FILE}" ]]; then
  if [[ ! -f "${BODY_FILE}" ]]; then
    echo "ERROR: --body-file not found: ${BODY_FILE}" >&2
    exit 1
  fi
  if ! grep -qF "${MARKER}" "${BODY_FILE}"; then
    echo "ERROR: --body-file must contain tracker marker '${MARKER}'" >&2
    exit 1
  fi
fi

if [[ -n "${COMMENT_FILE}" && ! -f "${COMMENT_FILE}" ]]; then
  echo "ERROR: --comment-file not found: ${COMMENT_FILE}" >&2
  exit 1
fi

if [[ "${DRY_RUN}" == "true" ]]; then
  echo "[dry-run] Would update ${REPO}#${ISSUE_NUM}"
  [[ -n "${BODY_FILE}" ]] && echo "[dry-run] body-file=${BODY_FILE} (marker verified)"
  [[ -n "${COMMENT_FILE}" ]] && echo "[dry-run] comment-file=${COMMENT_FILE}"
  exit 0
fi

if [[ -n "${BODY_FILE}" ]]; then
  gh issue edit "${ISSUE_NUM}" -R "${REPO}" --body-file "${BODY_FILE}"
fi

if [[ -n "${COMMENT_FILE}" ]]; then
  gh issue comment "${ISSUE_NUM}" -R "${REPO}" --body-file "${COMMENT_FILE}"
fi
