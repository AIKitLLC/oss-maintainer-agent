#!/usr/bin/env bash
# Copyright 2026 AI Kit LLC. Licensed under the Apache License, Version 2.0.
#
# Multi-repo maintainer runner for AIKitLLC/oss-maintainer-agent.
# Drives all 7 registered upstream/fork pairs from registry.yaml across:
#   - sync-fork
#   - arcade-improve
#   - bug-fix-scaffold
#   - cross-compare
#   - dogfood-selfcheck
#   - self-rebuild-rerun
#   - register-studio-mcp
#   - fleet-status
#
# Hard safety invariants:
#   1. Dry-run is true by default.
#   2. Upstream repositories listed in registry.yaml are strictly read-only.
#      Any write targeting an upstream repo aborts immediately (assert_never_upstream_write).
#   3. Upstream PRs, issues, and comments are NEVER automated (owner tuannx approval required).
#   4. Fork auto-merge is permitted ONLY when:
#      - target repo is a registered fork (never upstream),
#      - branch matches auto/arcade-* or auto/fix-*,
#      - all 12 Vital Gates (including rul-codegraph, dogfood-selfhost, self-rebuild-rerun)
#        and all blocking Custom Gates (GATE-CUSTOM-*) pass,
#      - --enable-fork-auto-merge=true is explicitly passed.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
PROJECT="all"
MODE="cross-compare"
ISSUE_NUMBER=""
DRY_RUN="true"
ENABLE_FORK_AUTO_MERGE="false"
ALLOW_CLOSED_ISSUE="false"
OFFLINE_SMOKE="false"
GATE_PROFILE="standard"
AUTO_REBUILD_RERUN="true"
CODEGRAPH_MAX_BLAST_RADIUS=""
STUDIO_ORG="AIKitLLC"
STUDIO_PROJECT=""
DEEPSEEK_MODELS="${OSM_DEEPSEEK_MODELS:-deepseek-flash}"
LLM_PROVIDERS="${OSM_LLM_PROVIDERS:-deepseek,openrouter,gemini}"
OUTPUT_DIR=""
TARGET_DIR=""
REGISTRY_JSON_CACHE=""

usage() {
  cat <<'EOF'
Usage: scripts/maintainer-pair-runner.sh [OPTIONS]

Options:
  --repo-root <dir>                  Repository root containing registry.yaml (default: parent of scripts/)
  --project <id|all>                 Target pair ID from registry.yaml or 'all' (default: all)
  --mode <mode>                      sync-fork | arcade-improve | bug-fix-scaffold | cross-compare | dogfood-selfcheck | self-rebuild-rerun | register-studio-mcp | fleet-status (default: cross-compare)
  --issue-number <n>                 Upstream issue number for bug-fix-scaffold (read-only metadata lookup)
  --dry-run[=true|false]             Report-only mode without mutating remotes or tracked state (default: true)
  --offline-smoke                    Zero-network deterministic mode (used by fleet-status CI/local tests)
  --enable-fork-auto-merge[=true|false]
                                     Allow fork-only auto-merge on auto/arcade-* or auto/fix-* when 100% Vital + blocking Custom Gates pass (default: false)
  --gate-profile <profile>           standard | strict | all-custom (default: standard)
  --auto-rebuild-rerun[=true|false]  Auto-detect runtime drift, rebuild new runtime version, and re-run on new build (default: true)
  --codegraph-max-blast-radius <n>   Optional override for rul-codegraph MCP max_blast_radius_nodes threshold
  --studio-org <slug|id>             Optional AI Kit Studio org slug or ID for register-studio-mcp (default: AIKitLLC)
  --studio-project <id|name>         Optional AI Kit Studio project ID or name for register-studio-mcp
  --deepseek-models <chain>          DeepSeek Flash model chain (default: deepseek-flash on https://api.deepseek.com/v1)
  --allow-closed-issue               Override closed-issue refusal guard in bug-fix-scaffold (default: false)
  --target-dir <dir>                 Local checkout directory of target fork (optional)
  --output-dir <dir>                 Directory for JSON/Markdown report artifacts (default: <repo-root>/out/multi-repo-maintainer)
  -h, --help                         Show this help text and exit
EOF
}

normalize_bool() {
  local raw="${1:-}"
  case "$(printf '%s' "${raw}" | tr '[:upper:]' '[:lower:]')" in
    true|1|yes) echo "true" ;;
    false|0|no|"") echo "false" ;;
    *)
      echo "ERROR: Invalid boolean value '${raw}' (expected true or false)." >&2
      exit 2
      ;;
  esac
}

parse_args() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --repo-root)
        REPO_ROOT="$2"
        shift 2
        ;;
      --repo-root=*)
        REPO_ROOT="${1#*=}"
        shift
        ;;
      --project)
        PROJECT="$2"
        shift 2
        ;;
      --project=*)
        PROJECT="${1#*=}"
        shift
        ;;
      --mode)
        MODE="$2"
        shift 2
        ;;
      --mode=*)
        MODE="${1#*=}"
        shift
        ;;
      --issue-number)
        ISSUE_NUMBER="$2"
        shift 2
        ;;
      --issue-number=*)
        ISSUE_NUMBER="${1#*=}"
        shift
        ;;
      --dry-run)
        DRY_RUN="true"
        shift
        ;;
      --dry-run=*)
        DRY_RUN="$(normalize_bool "${1#*=}")"
        shift
        ;;
      --enable-fork-auto-merge)
        ENABLE_FORK_AUTO_MERGE="true"
        shift
        ;;
      --enable-fork-auto-merge=*)
        ENABLE_FORK_AUTO_MERGE="$(normalize_bool "${1#*=}")"
        shift
        ;;
      --gate-profile)
        GATE_PROFILE="$2"
        shift 2
        ;;
      --gate-profile=*)
        GATE_PROFILE="${1#*=}"
        shift
        ;;
      --auto-rebuild-rerun)
        AUTO_REBUILD_RERUN="true"
        shift
        ;;
      --auto-rebuild-rerun=*)
        AUTO_REBUILD_RERUN="$(normalize_bool "${1#*=}")"
        shift
        ;;
      --codegraph-max-blast-radius)
        CODEGRAPH_MAX_BLAST_RADIUS="$2"
        shift 2
        ;;
      --codegraph-max-blast-radius=*)
        CODEGRAPH_MAX_BLAST_RADIUS="${1#*=}"
        shift
        ;;
      --studio-org)
        STUDIO_ORG="$2"
        shift 2
        ;;
      --studio-org=*)
        STUDIO_ORG="${1#*=}"
        shift
        ;;
      --studio-project)
        STUDIO_PROJECT="$2"
        shift 2
        ;;
      --studio-project=*)
        STUDIO_PROJECT="${1#*=}"
        shift
        ;;
      --deepseek-models)
        DEEPSEEK_MODELS="$2"
        shift 2
        ;;
      --deepseek-models=*)
        DEEPSEEK_MODELS="${1#*=}"
        shift
        ;;
      --allow-closed-issue)
        ALLOW_CLOSED_ISSUE="true"
        shift
        ;;
      --offline-smoke)
        OFFLINE_SMOKE="true"
        shift
        ;;
      --target-dir)
        TARGET_DIR="$2"
        shift 2
        ;;
      --target-dir=*)
        TARGET_DIR="${1#*=}"
        shift
        ;;
      --output-dir)
        OUTPUT_DIR="$2"
        shift 2
        ;;
      --output-dir=*)
        OUTPUT_DIR="${1#*=}"
        shift
        ;;
      -h|--help)
        usage
        exit 0
        ;;
      *)
        echo "ERROR: Unknown option '$1'." >&2
        usage >&2
        exit 2
        ;;
    esac
  done

  case "${GATE_PROFILE}" in
    standard|strict|all-custom) ;;
    *)
      echo "ERROR: Invalid --gate-profile '${GATE_PROFILE}' (expected: standard, strict, or all-custom)." >&2
      exit 2
      ;;
  esac
  if [[ -n "${CODEGRAPH_MAX_BLAST_RADIUS}" && ! "${CODEGRAPH_MAX_BLAST_RADIUS}" =~ ^[0-9]+$ ]]; then
    echo "ERROR: Invalid --codegraph-max-blast-radius '${CODEGRAPH_MAX_BLAST_RADIUS}' (expected non-negative integer)." >&2
    exit 2
  fi

  REPO_ROOT="$(cd "${REPO_ROOT}" && pwd)"
  if [[ -z "${OUTPUT_DIR}" ]]; then
    OUTPUT_DIR="${REPO_ROOT}/out/multi-repo-maintainer"
  fi
  mkdir -p "${OUTPUT_DIR}"

  export OSM_GATE_PROFILE="${GATE_PROFILE}"
  export OSM_AUTO_REBUILD_RERUN="${AUTO_REBUILD_RERUN}"
  export OSM_CODEGRAPH_MAX_BLAST_RADIUS="${CODEGRAPH_MAX_BLAST_RADIUS}"
  export OSM_STUDIO_ORG="${STUDIO_ORG}"
  export OSM_STUDIO_PROJECT="${STUDIO_PROJECT}"
  export OSM_DEEPSEEK_MODELS="${DEEPSEEK_MODELS}"
  export OSM_LLM_PROVIDERS="${LLM_PROVIDERS}"
  export OSM_RULITE_MCP_BIN="${OSM_RULITE_MCP_BIN:-${HOME}/.local/bin/rulite-mcp}"
}

# Parse registry.yaml into JSON using PyYAML when installed, or a strict stdlib
# fallback covering the indentation-structured YAML used by registry.yaml.
load_registry_json() {
  if [[ -n "${REGISTRY_JSON_CACHE}" ]]; then
    printf '%s' "${REGISTRY_JSON_CACHE}"
    return 0
  fi

  local registry_path="${REPO_ROOT}/registry.yaml"
  if [[ ! -f "${registry_path}" ]]; then
    echo "ERROR: registry.yaml not found at ${registry_path}" >&2
    exit 1
  fi

  REGISTRY_JSON_CACHE="$(python3 - "${registry_path}" <<'PY'
import json
import re
import sys

path = sys.argv[1]
text = open(path, "r", encoding="utf-8").read()

try:
    import yaml  # type: ignore
    data = yaml.safe_load(text)
    print(json.dumps(data, sort_keys=True))
    sys.exit(0)
except ImportError:
    pass

# Minimal stdlib YAML parser for indentation-based mappings, sequences, and scalars.
def parse_scalar(val: str):
    v = val.strip()
    if v in ("", "null", "~"):
        return None
    if v == "true":
        return True
    if v == "false":
        return False
    if v == "[]":
        return []
    if v == "{}":
        return {}
    if (v.startswith('"') and v.endswith('"')) or (v.startswith("'") and v.endswith("'")):
        return v[1:-1]
    if re.fullmatch(r"-?\d+", v):
        return int(v)
    if re.fullmatch(r"-?\d+\.\d+", v):
        return float(v)
    return v

raw_lines = []
for line in text.splitlines():
    stripped = line.strip()
    if not stripped or stripped.startswith("#"):
        continue
    # Strip trailing inline comments outside quotes.
    in_q = None
    out = []
    for ch in line:
        if ch in ('"', "'") and in_q is None:
            in_q = ch
        elif ch == in_q:
            in_q = None
        elif ch == "#" and in_q is None:
            break
        out.append(ch)
    cleaned = "".join(out).rstrip()
    if not cleaned.strip():
        continue
    indent = len(cleaned) - len(cleaned.lstrip(" "))
    raw_lines.append((indent, cleaned.lstrip(" ")))

def parse_block(idx: int, min_indent: int):
    if idx >= len(raw_lines):
        return None, idx
    indent, content = raw_lines[idx]
    if content.startswith("- "):
        arr = []
        while idx < len(raw_lines):
            cur_ind, cur = raw_lines[idx]
            if cur_ind < indent or not cur.startswith("- ") or cur_ind != indent:
                break
            item_rest = cur[2:].strip()
            if ":" in item_rest and not (item_rest.startswith('"') or item_rest.startswith("'")):
                k, v = item_rest.split(":", 1)
                obj = {}
                v = v.strip()
                if v == "":
                    nested, idx = parse_block(idx + 1, cur_ind + 2)
                    obj[k.strip()] = nested
                else:
                    obj[k.strip()] = parse_scalar(v)
                    idx += 1
                while idx < len(raw_lines) and raw_lines[idx][0] > cur_ind:
                    sub_ind, sub = raw_lines[idx]
                    if sub.startswith("- "):
                        break
                    sk, sv = sub.split(":", 1)
                    sv = sv.strip()
                    if sv == "":
                        nested, idx = parse_block(idx + 1, sub_ind + 1)
                        obj[sk.strip()] = nested
                    else:
                        obj[sk.strip()] = parse_scalar(sv)
                        idx += 1
                arr.append(obj)
            else:
                arr.append(parse_scalar(item_rest))
                idx += 1
        return arr, idx
    obj = {}
    while idx < len(raw_lines):
        cur_ind, cur = raw_lines[idx]
        if cur_ind < indent or cur_ind != indent or cur.startswith("- "):
            break
        k, v = cur.split(":", 1)
        v = v.strip()
        if v == "":
            if idx + 1 < len(raw_lines) and raw_lines[idx + 1][0] > cur_ind:
                nested, idx = parse_block(idx + 1, cur_ind + 1)
                obj[k.strip()] = nested
            elif idx + 1 < len(raw_lines) and raw_lines[idx + 1][0] == cur_ind and raw_lines[idx + 1][1].startswith("- "):
                nested, idx = parse_block(idx + 1, cur_ind)
                obj[k.strip()] = nested
            else:
                obj[k.strip()] = None
                idx += 1
        else:
            obj[k.strip()] = parse_scalar(v)
            idx += 1
    return obj, idx

parsed, _ = parse_block(0, 0)
print(json.dumps(parsed, sort_keys=True))
PY
)"
  printf '%s' "${REGISTRY_JSON_CACHE}"
}

# Hard safety guard: aborts if target_repo matches ANY upstream_repo in registry.yaml
# OR is not a registered fork_repo.
assert_never_upstream_write() {
  local target_repo="${1:-}"
  if [[ -z "${target_repo}" ]]; then
    echo "SAFETY ABORT: assert_never_upstream_write called with empty target repo." >&2
    exit 3
  fi

  local registry_json
  registry_json="$(load_registry_json)"

  python3 - "${target_repo}" "${registry_json}" <<'PY'
import json
import sys

target = sys.argv[1].strip().lower()
reg = json.loads(sys.argv[2])
pairs = reg.get("pairs", [])
upstreams = {p["upstream_repo"].lower() for p in pairs}
forks = {p["fork_repo"].lower() for p in pairs}

if target in upstreams:
    print(
        f"SAFETY ABORT: Write targeting upstream repository '{sys.argv[1]}' is strictly forbidden. "
        "Upstream PRs, issues, and comments require explicit owner (tuannx) approval.",
        file=sys.stderr,
    )
    sys.exit(3)

if target not in forks:
    print(
        f"SAFETY ABORT: Target repository '{sys.argv[1]}' is not a registered fork_repo in registry.yaml.",
        file=sys.stderr,
    )
    sys.exit(3)
PY
}

# Hard guard for HTTP/gh API calls: blocks any non-GET call against any upstream repo.
assert_no_upstream_write_api() {
  local method="$(printf '%s' "${1:-GET}" | tr '[:lower:]' '[:upper:]')"
  local endpoint="${2:-}"
  if [[ "${method}" == "GET" || "${method}" == "HEAD" ]]; then
    return 0
  fi

  local registry_json
  registry_json="$(load_registry_json)"
  python3 - "${method}" "${endpoint}" "${registry_json}" <<'PY'
import json
import sys

method = sys.argv[1]
endpoint = sys.argv[2].lower()
reg = json.loads(sys.argv[3])
for pair in reg.get("pairs", []):
    upstream = pair["upstream_repo"].lower()
    if f"repos/{upstream}" in endpoint or upstream in endpoint:
        print(
            f"SAFETY ABORT: Blocked {method} API call against upstream repo '{pair['upstream_repo']}' ({sys.argv[2]}). "
            "Upstream automation is disabled (owner tuannx approval required).",
            file=sys.stderr,
        )
        sys.exit(3)
PY
}

# Enforce fork-only auto-merge policy: requires registered fork, auto/(arcade|fix)-* branch,
# enable_fork_auto_merge=true, 100% Vital Gates (12/12), and all blocking Custom Gates pass.
assert_fork_auto_merge_allowed() {
  local target_repo="${1:-}"
  local branch="${2:-}"
  local all_gates_passed="${3:-false}"
  local blocking_custom_gates_passed="${4:-${all_gates_passed}}"

  assert_never_upstream_write "${target_repo}" || return $?

  if [[ "${ENABLE_FORK_AUTO_MERGE}" != "true" ]]; then
    echo "FORK AUTO-MERGE SKIPPED: enable_fork_auto_merge is false."
    return 1
  fi
  if [[ ! "${branch}" =~ ^auto/(arcade|fix)-.+ ]]; then
    echo "FORK AUTO-MERGE BLOCKED: branch '${branch}' does not match auto/arcade-* or auto/fix-*."
    return 1
  fi
  if [[ "${all_gates_passed}" != "true" ]]; then
    echo "FORK AUTO-MERGE BLOCKED: all_vital_gates_passed is '${all_gates_passed}' (12/12 required)."
    return 1
  fi
  if [[ "${blocking_custom_gates_passed}" != "true" ]]; then
    echo "FORK AUTO-MERGE BLOCKED: blocking custom gates did not all pass (profile=${GATE_PROFILE})."
    return 1
  fi
  echo "FORK AUTO-MERGE ELIGIBLE: ${target_repo} branch=${branch} vital_gates=12/12 custom_gates=pass profile=${GATE_PROFILE}"
  return 0
}

validate_registry_and_state() {
  local registry_json
  registry_json="$(load_registry_json)"

  echo "==> Validating registry.yaml, maintainer configs, and triage-state/ against schemas/*.schema.json"
  python3 - "${REPO_ROOT}" "${registry_json}" <<'PY'
import json
import pathlib
import sys

root = pathlib.Path(sys.argv[1])
reg = json.loads(sys.argv[2])

required_schemas = [
    "schemas/registry.yaml.schema.json",
    "schemas/metrics.jsonl.schema.json",
    "schemas/lessons.json.schema.json",
    "schemas/xref-index.json.schema.json",
]
optional_wave2_schemas = [
    "schemas/maintainer-config.yaml.schema.json",
    "schemas/runtime-manifest.json.schema.json",
    "schemas/codegraph-receipt.json.schema.json",
    "schemas/studio-mcp-registration.json.schema.json",
]
for rel in required_schemas:
    p = root / rel
    if not p.is_file():
        print(f"ERROR: Missing required schema file: {rel}", file=sys.stderr)
        sys.exit(1)
    json.loads(p.read_text(encoding="utf-8"))

available_wave2 = {}
for rel in optional_wave2_schemas:
    p = root / rel
    if p.is_file():
        json.loads(p.read_text(encoding="utf-8"))
        available_wave2[rel] = True

pairs = reg.get("pairs", [])
if len(pairs) != 7:
    print(f"ERROR: Expected 7 registered pairs in registry.yaml, found {len(pairs)}", file=sys.stderr)
    sys.exit(1)

merge_policy = reg.get("merge_policy", {})
if merge_policy.get("upstream_automation") is not False:
    print("ERROR: registry.yaml merge_policy.upstream_automation must be false", file=sys.stderr)
    sys.exit(1)
if merge_policy.get("allow_cron_schedule") is not False:
    print("ERROR: registry.yaml merge_policy.allow_cron_schedule must be false", file=sys.stderr)
    sys.exit(1)
if merge_policy.get("upstream_approver") != "tuannx":
    print("ERROR: registry.yaml merge_policy.upstream_approver must be 'tuannx'", file=sys.stderr)
    sys.exit(1)

try:
    import jsonschema  # type: ignore
    from jsonschema import Draft202012Validator  # type: ignore
    have_jsonschema = True
except ImportError:
    have_jsonschema = False

try:
    import yaml  # type: ignore
    have_yaml = True
except ImportError:
    have_yaml = False

def validate_obj(instance, schema_rel, label):
    if not have_jsonschema:
        return
    if schema_rel not in required_schemas and schema_rel not in available_wave2:
        return
    schema = json.loads((root / schema_rel).read_text(encoding="utf-8"))
    validator = Draft202012Validator(schema)
    errors = sorted(validator.iter_errors(instance), key=lambda e: list(e.path))
    if errors:
        first = errors[0]
        print(f"ERROR: Schema validation failed for {label} ({schema_rel}): {first.message}", file=sys.stderr)
        sys.exit(1)

validate_obj(reg, "schemas/registry.yaml.schema.json", "registry.yaml")

wave2_checked = 0
for pair in pairs:
    pid = pair["id"]
    sp = pair["state_paths"]
    for key in ("metrics", "lessons", "xref_index"):
        p = root / sp[key]
        if not p.is_file():
            print(f"ERROR: Missing state file for {pid}: {sp[key]}", file=sys.stderr)
            sys.exit(1)
        if key == "metrics":
            for lineno, line in enumerate(p.read_text(encoding="utf-8").splitlines(), start=1):
                if not line.strip():
                    continue
                rec = json.loads(line)
                validate_obj(rec, "schemas/metrics.jsonl.schema.json", f"{sp[key]}:{lineno}")
        elif key == "lessons":
            validate_obj(json.loads(p.read_text(encoding="utf-8")), "schemas/lessons.json.schema.json", sp[key])
        elif key == "xref_index":
            validate_obj(json.loads(p.read_text(encoding="utf-8")), "schemas/xref-index.json.schema.json", sp[key])

    manifest_path = root / "triage-state" / pid / "runtime-manifest.json"
    if manifest_path.is_file():
        validate_obj(json.loads(manifest_path.read_text(encoding="utf-8")), "schemas/runtime-manifest.json.schema.json", str(manifest_path.relative_to(root)))
        wave2_checked += 1

    receipt_path = root / "triage-state" / pid / "benchmarks" / "codegraph-receipt.json"
    if receipt_path.is_file():
        validate_obj(json.loads(receipt_path.read_text(encoding="utf-8")), "schemas/codegraph-receipt.json.schema.json", str(receipt_path.relative_to(root)))
        wave2_checked += 1

    cfg_path = root / "maintainers" / pid / "maintainer.yaml"
    if cfg_path.is_file() and have_yaml:
        cfg_data = yaml.safe_load(cfg_path.read_text(encoding="utf-8"))
        validate_obj(cfg_data, "schemas/maintainer-config.yaml.schema.json", str(cfg_path.relative_to(root)))
        wave2_checked += 1

studio_reg_path = root / "triage-state" / "studio-mcp-registration.json"
if studio_reg_path.is_file():
    validate_obj(json.loads(studio_reg_path.read_text(encoding="utf-8")), "schemas/studio-mcp-registration.json.schema.json", str(studio_reg_path.relative_to(root)))
    wave2_checked += 1

schema_count = len(required_schemas) + len(available_wave2)
mode_note = "Draft 2020-12 jsonschema" if have_jsonschema else "structural JSON/YAML check (install python jsonschema for full Draft 2020-12 validation)"
print(f"OK: Validated registry.yaml, {schema_count} schemas, 7 pair state directories, and {wave2_checked} Wave 2/3 artifacts ({mode_note}).")
PY
}

resolve_pair_ids() {
  local registry_json
  registry_json="$(load_registry_json)"

  python3 - "${PROJECT}" "${registry_json}" <<'PY'
import json
import sys

requested = sys.argv[1]
reg = json.loads(sys.argv[2])
ids = [p["id"] for p in reg.get("pairs", [])]

if requested == "all":
    for pid in ids:
        print(pid)
elif requested in ids:
    print(requested)
else:
    print(f"ERROR: Unknown project '{requested}'. Valid values: all, {', '.join(ids)}", file=sys.stderr)
    sys.exit(2)
PY
}

get_pair_json() {
  local pid="$1"
  local registry_json
  registry_json="$(load_registry_json)"
  python3 - "${pid}" "${registry_json}" <<'PY'
import json
import sys

pid = sys.argv[1]
reg = json.loads(sys.argv[2])
adapters = reg.get("language_adapters", {})
for pair in reg.get("pairs", []):
    if pair["id"] == pid:
        base = dict(adapters.get(pair["language"], {}))
        overrides = pair.get("adapter_overrides", {}) or {}
        effective = dict(base)
        effective.update(overrides)
        out = dict(pair)
        out["effective_adapter"] = effective
        print(json.dumps(out, sort_keys=True))
        sys.exit(0)
sys.exit(2)
PY
}

append_summary() {
  local file="$1"
  if [[ -n "${GITHUB_STEP_SUMMARY:-}" && -f "${file}" ]]; then
    cat "${file}" >> "${GITHUB_STEP_SUMMARY}"
    printf '\n' >> "${GITHUB_STEP_SUMMARY}"
  fi
}

slugify() {
  printf '%s' "$1" \
    | tr '[:upper:]' '[:lower:]' \
    | sed -E 's/[^a-z0-9]+/-/g; s/^-+//; s/-+$//' \
    | cut -c1-40
}

write_metrics_record() {
  local pid="$1"
  local metrics_json="$2"
  local dest="${REPO_ROOT}/triage-state/${pid}/metrics.jsonl"
  local preview="${OUTPUT_DIR}/metrics-preview-${pid}.jsonl"

  if [[ "${DRY_RUN}" == "true" ]]; then
    printf '%s\n' "${metrics_json}" >> "${preview}"
    echo "    [dry-run] Wrote schema-shaped metrics preview to ${preview}"
  else
    printf '%s\n' "${metrics_json}" >> "${dest}"
    echo "    Appended metrics record to ${dest}"
  fi
}

run_sync_fork() {
  local pid="$1"
  local pair_json upstream fork up_branch fork_branch lang today
  pair_json="$(get_pair_json "${pid}")"
  upstream="$(jq -r '.upstream_repo' <<<"${pair_json}")"
  fork="$(jq -r '.fork_repo' <<<"${pair_json}")"
  up_branch="$(jq -r '.upstream_default_branch' <<<"${pair_json}")"
  fork_branch="$(jq -r '.fork_default_branch' <<<"${pair_json}")"
  lang="$(jq -r '.language' <<<"${pair_json}")"
  today="$(date -u +%Y%m%d)"

  # Always verify we never write to upstream.
  assert_never_upstream_write "${fork}"

  local up_sha="" fork_sha="" lag_commits=0 lag_hours=0 status_note="offline dry-run preview"
  if command -v gh >/dev/null 2>&1 && [[ -n "${GH_TOKEN:-}" ]]; then
    set +e
    up_sha="$(gh api -X GET "repos/${upstream}/commits/${up_branch}" --jq '.sha' 2>/dev/null || true)"
    fork_sha="$(gh api -X GET "repos/${fork}/commits/${fork_branch}" --jq '.sha' 2>/dev/null || true)"
    if [[ -n "${up_sha}" && -n "${fork_sha}" ]]; then
      local cmp_json up_date fork_date
      cmp_json="$(gh api -X GET "repos/${fork}/compare/${fork_branch}...${upstream%%/*}:${up_branch}" 2>/dev/null || true)"
      if [[ -n "${cmp_json}" ]]; then
        lag_commits="$(jq -r '.ahead_by // 0' <<<"${cmp_json}" 2>/dev/null || echo 0)"
      fi
      up_date="$(gh api -X GET "repos/${upstream}/commits/${up_sha}" --jq '.commit.committer.date' 2>/dev/null || true)"
      fork_date="$(gh api -X GET "repos/${fork}/commits/${fork_sha}" --jq '.commit.committer.date' 2>/dev/null || true)"
      if [[ -n "${up_date}" && -n "${fork_date}" ]]; then
        lag_hours="$(python3 - "${up_date}" "${fork_date}" <<'PY'
import datetime as dt, sys
u = dt.datetime.fromisoformat(sys.argv[1].replace("Z", "+00:00"))
f = dt.datetime.fromisoformat(sys.argv[2].replace("Z", "+00:00"))
print(round(max(0.0, (u - f).total_seconds() / 3600.0), 2))
PY
)"
      fi
      status_note="live read-only compare completed"
    fi
    set -e
  fi

  local short_sha="dryrun0"
  if [[ -n "${up_sha}" ]]; then
    short_sha="${up_sha:0:7}"
  fi
  local sync_branch="sync/upstream-${today}-${short_sha}"
  local report_md="${OUTPUT_DIR}/sync-fork-${pid}.md"

  cat > "${report_md}" <<EOF
## sync-fork — \`${pid}\`

- **Upstream (read-only)**: \`${upstream}\` (\`${up_branch}\`, sha: \`${up_sha:-unavailable}\`)
- **Fork (write target)**: \`${fork}\` (\`${fork_branch}\`, sha: \`${fork_sha:-unavailable}\`)
- **Prepared branch**: \`${sync_branch}\`
- **M-SYNC-LAG**: \`${lag_commits}\` commits / \`${lag_hours}\` hours
- **Dry-run**: \`${DRY_RUN}\` (${status_note})
- **Upstream write guard**: enforced (\`assert_never_upstream_write\`)
EOF
  append_summary "${report_md}"
  echo "==> sync-fork [${pid}]: branch=${sync_branch} lag_commits=${lag_commits} lag_hours=${lag_hours} dry_run=${DRY_RUN}"

  if [[ -n "${up_sha}" && -n "${fork_sha}" ]]; then
    local ts run_id record
    ts="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    run_id="sync-${pid}-${today}-${short_sha}"
    record="$(python3 - "${run_id}" "${ts}" "${pid}" "${lang}" "${sync_branch}" "${upstream}" "${fork}" "${lag_commits}" "${lag_hours}" "${up_sha}" "${fork_sha}" <<'PY'
import json, sys
run_id, ts, pid, lang, branch, upstream, fork, lag_c, lag_h, up_sha, fork_sha = sys.argv[1:]
rec = {
    "schema_version": "1.0",
    "run_id": run_id,
    "timestamp": ts,
    "project": pid,
    "language": lang,
    "mode": "sync-fork",
    "branch": branch,
    "upstream_repo": upstream,
    "fork_repo": fork,
    "sync_lag": {
        "m_sync_lag_commits": int(lag_c),
        "m_sync_lag_hours": float(lag_h),
        "upstream_head_sha": up_sha,
        "fork_head_sha": fork_sha,
    },
    "vital_gates": {
        "build_test": {"gate_id": "GATE-BUILD-TEST", "before": None, "after": False, "delta": "pending", "passed": False},
        "lint_format": {"gate_id": "GATE-LINT-FORMAT", "before": None, "after": False, "delta": "pending", "passed": False},
        "arcade_l1_l2": {"gate_id": "GATE-ARCADE-L1-L2", "before": None, "after": {"l1_spec_violations": 0, "l2_cycles": 0, "high_smells": 0, "balanced_architecture_score": 0.0}, "delta": None, "passed": False},
        "arcade_attest": {"gate_id": "GATE-ARCADE-ATTEST", "before": None, "after": {"verdict": "warn", "score": 0.0, "decision_record_path": "pending"}, "delta": None, "passed": False},
        "redteam_doctrine": {"gate_id": "GATE-REDTEAM-DOCTRINE", "before": None, "after": {"unresolvedSymbols": 0, "secretsFound": 0, "unmappedClaims": 0, "newSmells": 0}, "delta": None, "passed": False},
        "defect_invariants": {
            "before": None,
            "after": 0,
            "delta": None,
            "passed": False,
            "persistence_restore_symmetry": {"gate_id": "GATE-DEFECT-PERSISTENCE-SYMMETRY", "before": None, "after": False, "delta": "pending", "passed": False},
            "multi_pass_n_plus_1_guard": {"gate_id": "GATE-DEFECT-MULTIPASS-GUARD", "before": None, "after": False, "delta": "pending", "passed": False},
            "exception_contract_consistency": {"gate_id": "GATE-DEFECT-EXCEPTION-CONTRACT", "before": None, "after": False, "delta": "pending", "passed": False},
            "observability_trajectory_capture": {"gate_id": "GATE-DEFECT-OBSERVABILITY-TRAJECTORY", "before": None, "after": False, "delta": "pending", "passed": False},
        },
        "rul_codegraph": {"gate_id": "GATE-RUL-CODEGRAPH", "before": None, "after": False, "delta": "pending", "passed": False},
        "dogfood_selfhost": {"gate_id": "GATE-DOGFOOD-SELFHOST", "before": None, "after": False, "delta": "pending", "passed": False},
        "self_rebuild_rerun": {
            "gate_id": "GATE-SELF-REBUILD-RERUN",
            "generation_before": None,
            "generation_after": 0,
            "rebuilt": False,
            "rerun_passed": False,
            "before": None,
            "after": False,
            "delta": "pending",
            "passed": False,
        },
    },
    "all_vital_gates_passed": False,
    "fork_auto_merge_eligible": False,
    "notes": "sync-fork measurement recorded; Vital Gates pending full fork verification run.",
}
print(json.dumps(rec, sort_keys=True))
PY
)"
    write_metrics_record "${pid}" "${record}"
  fi

  if [[ "${DRY_RUN}" != "true" && -n "${TARGET_DIR}" && -d "${TARGET_DIR}/.git" ]]; then
    assert_never_upstream_write "${fork}"
    git -C "${TARGET_DIR}" checkout -B "${sync_branch}"
    echo "    Prepared local fork branch ${sync_branch} in ${TARGET_DIR} (push remains explicit/controlled)."
  fi
}

run_arcade_improve() {
  local pid="$1"
  local pair_json upstream fork lang build_cmd lint_cmd arcade_lang today branch
  pair_json="$(get_pair_json "${pid}")"
  upstream="$(jq -r '.upstream_repo' <<<"${pair_json}")"
  fork="$(jq -r '.fork_repo' <<<"${pair_json}")"
  lang="$(jq -r '.language' <<<"${pair_json}")"
  build_cmd="$(jq -r '.effective_adapter.build_test_cmd' <<<"${pair_json}")"
  lint_cmd="$(jq -r '.effective_adapter.lint_format_cmd' <<<"${pair_json}")"
  arcade_lang="$(jq -r '.effective_adapter.arcade_language' <<<"${pair_json}")"
  today="$(date -u +%Y%m%d)"
  branch="auto/arcade-${pid}-${today}"

  assert_never_upstream_write "${fork}"

  local build_ok="false" lint_ok="false" arcade_ok="false" attest_ok="false" redteam_ok="false"
  local rul_codegraph_ok="false" dogfood_selfhost_ok="false" self_rebuild_ok="false" custom_gates_ok="false"
  local all_gates_passed="false" auto_merge_status="disabled (dry-run)"

  if [[ "${DRY_RUN}" != "true" && -n "${TARGET_DIR}" && -d "${TARGET_DIR}" ]]; then
    echo "==> arcade-improve [${pid}]: executing adapter gates in ${TARGET_DIR} (profile=${GATE_PROFILE})"
    if [[ -d "${TARGET_DIR}/.git" ]]; then
      git -C "${TARGET_DIR}" checkout -B "${branch}"
    fi
    if (cd "${TARGET_DIR}" && bash -lc "${build_cmd}"); then
      build_ok="true"
    fi
    if (cd "${TARGET_DIR}" && bash -lc "${lint_cmd}"); then
      lint_ok="true"
    fi
    if [[ -f "${TARGET_DIR}/scripts/arcade_check.py" ]]; then
      if (cd "${TARGET_DIR}" && ARCADE_FQN_NAMES=1 python3 scripts/arcade_check.py --repo-root . --languages "${arcade_lang}" --levels both --fail-on error --json-out "${OUTPUT_DIR}/arcade-${pid}.json"); then
        arcade_ok="true"
      fi
    elif command -v uvx >/dev/null 2>&1; then
      if uvx --from "arcade-agent[languages]==0.4.2" arcade analyze "${TARGET_DIR}" --language "${arcade_lang}" > "${OUTPUT_DIR}/arcade-${pid}.txt"; then
        arcade_ok="true"
      fi
    fi
    if [[ "${build_ok}" == "true" && "${lint_ok}" == "true" && "${arcade_ok}" == "true" && "${attest_ok}" == "true" && "${redteam_ok}" == "true" && "${rul_codegraph_ok}" == "true" && "${dogfood_selfhost_ok}" == "true" && "${self_rebuild_ok}" == "true" ]]; then
      all_gates_passed="true"
    fi
    if assert_fork_auto_merge_allowed "${fork}" "${branch}" "${all_gates_passed}" "${custom_gates_ok}" >/dev/null 2>&1; then
      auto_merge_status="eligible (fork-only, 12/12 Vital Gates + blocking Custom Gates pass)"
    else
      auto_merge_status="blocked (requires 12/12 Vital Gates + blocking Custom Gates + auto/arcade-* or auto/fix-* + enable_fork_auto_merge=true)"
    fi
  fi

  local report_md="${OUTPUT_DIR}/arcade-improve-${pid}.md"
  cat > "${report_md}" <<EOF
## arcade-improve — \`${pid}\`

- **Upstream (read-only)**: \`${upstream}\`
- **Fork (write target)**: \`${fork}\`
- **Branch**: \`${branch}\`
- **Language / Arcade language**: \`${lang}\` / \`${arcade_lang}\`
- **Gate profile**: \`${GATE_PROFILE}\`
- **Auto rebuild & rerun**: \`${AUTO_REBUILD_RERUN}\`
- **Codegraph max blast radius override**: \`${CODEGRAPH_MAX_BLAST_RADIUS:-default}\`
- **Adapter build/test**: \`${build_cmd}\`
- **Adapter lint/format**: \`${lint_cmd}\`
- **Arcade levels**: L1 (inter-module + 5-layer spec) + L2 (per-module FQN)
- **Wave 2 gates**: \`GATE-RUL-CODEGRAPH=${rul_codegraph_ok}\`, \`GATE-DOGFOOD-SELFHOST=${dogfood_selfhost_ok}\`, \`GATE-SELF-REBUILD-RERUN=${self_rebuild_ok}\`, \`GATE-CUSTOM-*=${custom_gates_ok}\`
- **Dry-run**: \`${DRY_RUN}\`
- **All Vital Gates passed (12/12)**: \`${all_gates_passed}\`
- **Fork auto-merge requested**: \`${ENABLE_FORK_AUTO_MERGE}\` -> **${auto_merge_status}**
EOF
  append_summary "${report_md}"
  echo "==> arcade-improve [${pid}]: branch=${branch} lang=${lang} profile=${GATE_PROFILE} auto_merge=${auto_merge_status}"
}

run_bug_fix_scaffold() {
  if [[ "${PROJECT}" == "all" ]]; then
    echo "ERROR: bug-fix-scaffold requires a single --project pair ID (not 'all')." >&2
    exit 2
  fi
  if [[ -z "${ISSUE_NUMBER}" || ! "${ISSUE_NUMBER}" =~ ^[0-9]+$ ]]; then
    echo "ERROR: bug-fix-scaffold requires a numeric --issue-number (e.g. 7661)." >&2
    exit 2
  fi

  local pair_json upstream fork lang
  pair_json="$(get_pair_json "${PROJECT}")"
  upstream="$(jq -r '.upstream_repo' <<<"${pair_json}")"
  fork="$(jq -r '.fork_repo' <<<"${pair_json}")"
  lang="$(jq -r '.language' <<<"${pair_json}")"

  assert_never_upstream_write "${fork}"
  assert_no_upstream_write_api "GET" "repos/${upstream}/issues/${ISSUE_NUMBER}"

  # Check registry.yaml excluded_closed_issues first (blocks e.g. spring-ai#7510 even offline).
  local excluded_reason
  excluded_reason="$(python3 - "${ISSUE_NUMBER}" "${pair_json}" <<'PY'
import json, sys
num = int(sys.argv[1])
pair = json.loads(sys.argv[2])
for ex in pair.get("excluded_closed_issues", []) or []:
    if int(ex.get("number", -1)) == num:
        print(f"{ex.get('state', 'closed')}: {ex.get('reason', ex.get('title', 'excluded closed issue'))}")
        sys.exit(0)
PY
)"
  if [[ -n "${excluded_reason}" && "${ALLOW_CLOSED_ISSUE}" != "true" ]]; then
    echo "REFUSED: ${upstream}#${ISSUE_NUMBER} is excluded in registry.yaml (${excluded_reason}). Pass --allow-closed-issue to override." >&2
    exit 4
  fi

  local issue_title="" issue_state="unknown"
  if command -v gh >/dev/null 2>&1 && [[ -n "${GH_TOKEN:-}" ]]; then
    local issue_json
    issue_json="$(gh api -X GET "repos/${upstream}/issues/${ISSUE_NUMBER}" 2>/dev/null || true)"
    if [[ -n "${issue_json}" ]]; then
      issue_title="$(jq -r '.title // ""' <<<"${issue_json}")"
      issue_state="$(jq -r '.state // "unknown"' <<<"${issue_json}")"
      if [[ "${issue_state}" == "closed" && "${ALLOW_CLOSED_ISSUE}" != "true" ]]; then
        echo "REFUSED: ${upstream}#${ISSUE_NUMBER} is CLOSED upstream ('${issue_title}'). Pass --allow-closed-issue to override." >&2
        exit 4
      fi
    fi
  fi

  local slug branch pr_body_file
  slug="$(slugify "${issue_title}")"
  if [[ -z "${slug}" ]]; then
    slug="scaffold"
  fi
  if [[ -z "${issue_title}" ]]; then
    issue_title="Upstream issue ${upstream}#${ISSUE_NUMBER}"
  fi
  branch="fix/issue-${ISSUE_NUMBER}-${slug}"
  pr_body_file="${OUTPUT_DIR}/pr-body-${PROJECT}-${ISSUE_NUMBER}.md"

  cat > "${pr_body_file}" <<EOF
## Summary

Fork-only scaffold addressing \`${upstream}#${ISSUE_NUMBER}\` (${issue_state}): ${issue_title}

- **Fork target**: \`${fork}\` (branch \`${branch}\`)
- **Upstream target**: **NONE** — upstream PRs, issues, and comments are strictly forbidden without explicit owner \`tuannx\` approval.

## 7-Axis Evidence Table

| Axis | Evidence |
| --- | --- |
| WHY | Upstream issue \`${upstream}#${ISSUE_NUMBER}\` (${issue_state}) |
| SKY | Pending reproduction test on \`${fork}\` |
| Goals | Minimal fix + regression test on \`${fork}\` |
| Rules | \`AGENTS.md\`, \`registry.yaml\`, \`docs/SEVEN-AXES-AND-VITAL-GATES.md\` |
| Gates | All 12 Vital Gates + Extended/Custom Gates required (profile: \`${GATE_PROFILE}\`) |
| Arch | Arcade L1 + L2 non-regression + \`rul-codegraph\` MCP blast radius on \`${fork}\` |
| Sec | Read-only upstream lookup; \`0\` secrets; \`0\` upstream API writes |

## Vital Gates Before -> After (12/12)

| Gate ID | Before | After | Delta | Passed |
| --- | --- | --- | --- | --- |
| \`GATE-BUILD-TEST\` | pending | pending | pending | false |
| \`GATE-LINT-FORMAT\` | pending | pending | pending | false |
| \`GATE-ARCADE-L1-L2\` | pending | pending | pending | false |
| \`GATE-ARCADE-ATTEST\` | pending | pending | pending | false |
| \`GATE-REDTEAM-DOCTRINE\` | pending | pending | pending | false |
| \`GATE-DEFECT-PERSISTENCE-SYMMETRY\` | pending | pending | pending | false |
| \`GATE-DEFECT-MULTIPASS-GUARD\` | pending | pending | pending | false |
| \`GATE-DEFECT-EXCEPTION-CONTRACT\` | pending | pending | pending | false |
| \`GATE-DEFECT-OBSERVABILITY-TRAJECTORY\` | pending | pending | pending | false |
| \`GATE-RUL-CODEGRAPH\` | pending | pending | pending | false |
| \`GATE-DOGFOOD-SELFHOST\` | pending | pending | pending | false |
| \`GATE-SELF-REBUILD-RERUN\` | pending | pending | pending | false |

## Extended & Custom Runtime Gates

| Gate ID | Before | After | Delta | Passed |
| --- | --- | --- | --- | --- |
| \`GATE-PUBLIC-API-COMPAT\` | pending | pending | pending | false |
| \`GATE-SUPPLYCHAIN-HYGIENE\` | pending | pending | pending | false |
| \`GATE-CUSTOM-*\` (from \`maintainers/${PROJECT}/maintainer.yaml\`) | pending | pending | pending | false |

## Governance Checklist

- [x] Target repository is registered fork \`${fork}\` (not upstream \`${upstream}\`).
- [x] Branch \`${branch}\` is NOT eligible for fork auto-merge (\`fix/issue-*\` requires review).
- [ ] Explicit owner (\`tuannx\`) approval obtained before any upstream submission.
EOF
  append_summary "${pr_body_file}"

  # Update xref-index preview (dry-run) or real xref-index.json (live).
  local xref_path="${REPO_ROOT}/triage-state/${PROJECT}/xref-index.json"
  local xref_preview="${OUTPUT_DIR}/xref-preview-${PROJECT}-${ISSUE_NUMBER}.json"
  python3 - "${xref_path}" "${xref_preview}" "${DRY_RUN}" "${PROJECT}" "${upstream}" "${ISSUE_NUMBER}" "${issue_state}" "${issue_title}" <<'PY'
import json, pathlib, sys
xref_path, xref_preview, dry_run, pid, upstream, num, state, title = sys.argv[1:]
src = pathlib.Path(xref_path)
data = json.loads(src.read_text(encoding="utf-8"))
issue_ref = f"{upstream}#{num}"
entry_state = "closed" if state == "closed" else "open"
found = False
for entry in data.get("entries", []):
    if entry.get("upstream_issue") == issue_ref:
        found = True
        break
if not found:
    data.setdefault("entries", []).append({
        "xref_id": f"XREF-{pid.upper()}-{num}",
        "upstream_issue": issue_ref,
        "issue_state": entry_state,
        "fork_prs": [],
        "arcade_prs": [],
        "problem_ids": [],
        "gate_ids": ["GATE-BUILD-TEST", "GATE-LINT-FORMAT", "GATE-ARCADE-L1-L2", "GATE-ARCADE-ATTEST", "GATE-REDTEAM-DOCTRINE"],
        "lesson_ids": [],
        "status": "historical" if entry_state == "closed" else "tracked",
        "title": title,
    })
out = pathlib.Path(xref_preview if dry_run == "true" else xref_path)
out.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
PY

  if [[ "${DRY_RUN}" != "true" && -n "${TARGET_DIR}" && -d "${TARGET_DIR}/.git" ]]; then
    assert_never_upstream_write "${fork}"
    git -C "${TARGET_DIR}" checkout -B "${branch}"
  fi
  echo "==> bug-fix-scaffold [${PROJECT}]: issue=${upstream}#${ISSUE_NUMBER} branch=${branch} pr_body=${pr_body_file} dry_run=${DRY_RUN}"
}

ensure_compiled_classpath() {
  local main_class_file="${REPO_ROOT}/target/classes/net/aikit/ossmaintainer/learning/CrossLearningMainKt.class"
  local dogfood_src="${REPO_ROOT}/src/main/kotlin/net/aikit/ossmaintainer/dogfood/DogfoodMain.kt"
  local dogfood_class="${REPO_ROOT}/target/classes/net/aikit/ossmaintainer/dogfood/DogfoodMainKt.class"
  local studio_src="${REPO_ROOT}/src/main/kotlin/net/aikit/ossmaintainer/studiomcp/StudioMcpMain.kt"
  local studio_class="${REPO_ROOT}/target/classes/net/aikit/ossmaintainer/studiomcp/StudioMcpMainKt.class"
  local cp_file="${REPO_ROOT}/target/cp.txt"
  local need_compile="false"
  if [[ ! -f "${main_class_file}" || ! -f "${cp_file}" || "${REPO_ROOT}/pom.xml" -nt "${cp_file}" ]]; then
    need_compile="true"
  fi
  if [[ -f "${dogfood_src}" && ! -f "${dogfood_class}" ]]; then
    need_compile="true"
  fi
  if [[ -f "${studio_src}" && ! -f "${studio_class}" ]]; then
    need_compile="true"
  fi
  if [[ "${need_compile}" == "false" ]]; then
    return 0
  fi

  local mvn_cmd=(mvn -q -B -ntp -f "${REPO_ROOT}/pom.xml" -DskipTests compile dependency:build-classpath "-Dmdep.outputFile=${cp_file}")
  echo "==> Compiling project and resolving classpath via Maven"
  if command -v flock >/dev/null 2>&1; then
    flock -w 240 /tmp/osm-mvn.lock "${mvn_cmd[@]}"
  else
    "${mvn_cmd[@]}"
  fi
}

dispatch_language_dogfood_runner() {
  local pid="$1"
  local runner_mode="$2"
  local pair_json lang runner_script
  pair_json="$(get_pair_json "${pid}")"
  lang="$(jq -r '.language' <<<"${pair_json}")"

  case "${lang}" in
    jvm-kotlin|jvm-java)
      runner_script="${REPO_ROOT}/scripts/dogfood-jvm-runtime.sh"
      ;;
    typescript)
      runner_script="${REPO_ROOT}/scripts/dogfood-ts-runtime.sh"
      ;;
    python)
      runner_script="${REPO_ROOT}/scripts/dogfood-py-runtime.sh"
      ;;
    *)
      echo "ERROR: Unsupported language '${lang}' for pair '${pid}'." >&2
      exit 2
      ;;
  esac

  if [[ ! -f "${runner_script}" ]]; then
    echo "ERROR: Missing polyglot dogfood runner script: ${runner_script}" >&2
    exit 1
  fi

  local args=(--project "${pid}" --mode "${runner_mode}")
  if [[ -n "${TARGET_DIR}" ]]; then
    args+=(--fork-dir "${TARGET_DIR}")
  fi
  echo "==> Dispatching ${runner_script} ${args[*]}"
  bash "${runner_script}" "${args[@]}"
}

run_dogfood_selfcheck() {
  ensure_compiled_classpath
  local cp_file="${REPO_ROOT}/target/cp.txt"
  local dogfood_class="${REPO_ROOT}/target/classes/net/aikit/ossmaintainer/dogfood/DogfoodMainKt.class"

  if [[ -f "${dogfood_class}" ]]; then
    echo "==> Running DogfoodMainKt validate-configs (project=${PROJECT})"
    java -cp "${REPO_ROOT}/target/classes:$(cat "${cp_file}")" \
      net.aikit.ossmaintainer.dogfood.DogfoodMainKt \
      --repo-root "${REPO_ROOT}" \
      --project "${PROJECT}" \
      --mode validate-configs
  fi

  while IFS= read -r pid; do
    local pair_json fork
    pair_json="$(get_pair_json "${pid}")"
    fork="$(jq -r '.fork_repo' <<<"${pair_json}")"
    assert_never_upstream_write "${fork}"

    local lang
    lang="$(jq -r '.language' <<<"${pair_json}")"
    dispatch_language_dogfood_runner "${pid}" "selfcheck"

    local report_md="${OUTPUT_DIR}/dogfood-selfcheck-${pid}.md"
    cat > "${report_md}" <<EOF
## dogfood-selfcheck — \`${pid}\`

- **Fork (write-scoped)**: \`${fork}\`
- **Language**: \`${lang}\`
- **Gate profile**: \`${GATE_PROFILE}\`
- **Auto rebuild & rerun**: \`${AUTO_REBUILD_RERUN}\`
- **Codegraph max blast radius override**: \`${CODEGRAPH_MAX_BLAST_RADIUS:-default}\`
- **rulite-mcp binary**: \`${OSM_RULITE_MCP_BIN}\`
- **Dry-run**: \`${DRY_RUN}\`
- **Upstream write guard**: enforced (\`assert_never_upstream_write\`)
EOF
    append_summary "${report_md}"
  done < <(resolve_pair_ids)
}

run_self_rebuild_rerun() {
  ensure_compiled_classpath
  local cp_file="${REPO_ROOT}/target/cp.txt"
  local dogfood_class="${REPO_ROOT}/target/classes/net/aikit/ossmaintainer/dogfood/DogfoodMainKt.class"
  local orchestrator_mode="rebuild-and-rerun"
  if [[ "${AUTO_REBUILD_RERUN}" != "true" ]]; then
    orchestrator_mode="detect-drift"
  fi

  while IFS= read -r pid; do
    local pair_json fork lang out_json
    pair_json="$(get_pair_json "${pid}")"
    fork="$(jq -r '.fork_repo' <<<"${pair_json}")"
    lang="$(jq -r '.language' <<<"${pair_json}")"
    assert_never_upstream_write "${fork}"

    out_json="${OUTPUT_DIR}/self-rebuild-${pid}.json"
    if [[ -f "${dogfood_class}" ]]; then
      local df_args=(
        --repo-root "${REPO_ROOT}"
        --project "${pid}"
        --mode "${orchestrator_mode}"
        --output-json "${out_json}"
      )
      if [[ "${DRY_RUN}" == "true" ]]; then
        df_args+=(--dry-run)
      fi
      if [[ -n "${TARGET_DIR}" ]]; then
        df_args+=(--fork-dir "${TARGET_DIR}")
      fi
      echo "==> Running DogfoodMainKt ${df_args[*]}"
      java -cp "${REPO_ROOT}/target/classes:$(cat "${cp_file}")" \
        net.aikit.ossmaintainer.dogfood.DogfoodMainKt \
        "${df_args[@]}"
    fi

    if [[ "${AUTO_REBUILD_RERUN}" == "true" && "${DRY_RUN}" != "true" ]]; then
      dispatch_language_dogfood_runner "${pid}" "rebuild-and-rerun"
    fi

    local report_md="${OUTPUT_DIR}/self-rebuild-rerun-${pid}.md"
    cat > "${report_md}" <<EOF
## self-rebuild-rerun — \`${pid}\`

- **Fork (write-scoped)**: \`${fork}\`
- **Language**: \`${lang}\`
- **Orchestrator mode**: \`${orchestrator_mode}\`
- **Gate profile**: \`${GATE_PROFILE}\`
- **Auto rebuild & rerun**: \`${AUTO_REBUILD_RERUN}\`
- **Codegraph max blast radius override**: \`${CODEGRAPH_MAX_BLAST_RADIUS:-default}\`
- **Report JSON**: \`${out_json}\`
- **Dry-run**: \`${DRY_RUN}\`
- **Upstream write guard**: enforced (\`assert_never_upstream_write\`)
EOF
    append_summary "${report_md}"
  done < <(resolve_pair_ids)
}

run_cross_compare() {
  ensure_compiled_classpath

  local cp_file="${REPO_ROOT}/target/cp.txt"
  local out_json="${OUTPUT_DIR}/cross-compare-${PROJECT}.json"
  local out_md="${OUTPUT_DIR}/cross-compare-${PROJECT}.md"

  echo "==> Running CrossLearningMainKt validate-state (project=${PROJECT})"
  java -cp "${REPO_ROOT}/target/classes:$(cat "${cp_file}")" \
    net.aikit.ossmaintainer.learning.CrossLearningMainKt \
    --repo-root "${REPO_ROOT}" \
    --project "${PROJECT}" \
    --mode validate-state

  echo "==> Running CrossLearningMainKt cross-compare (project=${PROJECT})"
  java -cp "${REPO_ROOT}/target/classes:$(cat "${cp_file}")" \
    net.aikit.ossmaintainer.learning.CrossLearningMainKt \
    --repo-root "${REPO_ROOT}" \
    --project "${PROJECT}" \
    --mode cross-compare \
    --output-json "${out_json}" \
    --output-md "${out_md}"

  append_summary "${out_md}"
  echo "==> cross-compare complete: json=${out_json} md=${out_md}"
}

run_register_studio_mcp() {
  local reg_script="${REPO_ROOT}/scripts/register-studio-mcp.sh"
  if [[ ! -f "${reg_script}" ]]; then
    echo "ERROR: Missing Studio MCP registrar script: ${reg_script}" >&2
    exit 1
  fi

  local sub_mode="dry-run-plan"
  if [[ "${DRY_RUN}" != "true" ]]; then
    sub_mode="register"
  fi

  local args=(--mode "${sub_mode}")
  if [[ -n "${STUDIO_ORG}" ]]; then
    args+=(--org "${STUDIO_ORG}")
  fi
  if [[ -n "${STUDIO_PROJECT}" ]]; then
    args+=(--studio-project "${STUDIO_PROJECT}")
  fi
  if [[ "${DRY_RUN}" != "true" ]]; then
    args+=(--write-receipt)
  fi

  echo "==> Dispatching ${reg_script} ${args[*]}"
  bash "${reg_script}" "${args[@]}"

  local report_md="${OUTPUT_DIR}/register-studio-mcp.md"
  cat > "${report_md}" <<EOF
## register-studio-mcp

- **Registrar mode**: \`${sub_mode}\`
- **Studio org (ADR-025)**: \`${STUDIO_ORG:-unspecified}\`
- **Studio project (ADR-025)**: \`${STUDIO_PROJECT:-default}\`
- **Dry-run**: \`${DRY_RUN}\`
- **Schema validated**: \`schemas/studio-mcp-registration.json.schema.json\`
- **Upstream write guard**: enforced (upstream repos strictly read-only)
EOF
  append_summary "${report_md}"
}

run_fleet_status() {
  local fleet_script="${REPO_ROOT}/scripts/fleet-health-report.sh"
  if [[ ! -f "${fleet_script}" ]]; then
    echo "ERROR: Missing fleet health report script: ${fleet_script}" >&2
    exit 1
  fi

  local out_json="${OUTPUT_DIR}/fleet-status-${PROJECT}.json"
  local out_md="${OUTPUT_DIR}/fleet-status-${PROJECT}.md"
  local args=(
    --repo-root "${REPO_ROOT}"
    --project "${PROJECT}"
    --output-json "${out_json}"
    --output-md "${out_md}"
  )
  if [[ "${OFFLINE_SMOKE}" == "true" ]]; then
    args+=(--offline-smoke)
  fi

  echo "==> Dispatching ${fleet_script} ${args[*]}"
  bash "${fleet_script}" "${args[@]}"
  append_summary "${out_md}"
  echo "==> fleet-status complete: json=${out_json} md=${out_md}"
}

main() {
  parse_args "$@"
  validate_registry_and_state

  case "${MODE}" in
    sync-fork)
      while IFS= read -r pid; do
        run_sync_fork "${pid}"
      done < <(resolve_pair_ids)
      ;;
    arcade-improve)
      while IFS= read -r pid; do
        run_arcade_improve "${pid}"
      done < <(resolve_pair_ids)
      ;;
    bug-fix-scaffold)
      resolve_pair_ids >/dev/null
      run_bug_fix_scaffold
      ;;
    cross-compare)
      resolve_pair_ids >/dev/null
      run_cross_compare
      ;;
    dogfood-selfcheck)
      resolve_pair_ids >/dev/null
      run_dogfood_selfcheck
      ;;
    self-rebuild-rerun)
      resolve_pair_ids >/dev/null
      run_self_rebuild_rerun
      ;;
    register-studio-mcp)
      resolve_pair_ids >/dev/null
      run_register_studio_mcp
      ;;
    fleet-status)
      resolve_pair_ids >/dev/null
      run_fleet_status
      ;;
    *)
      echo "ERROR: Invalid mode '${MODE}'. Valid modes: sync-fork, arcade-improve, bug-fix-scaffold, cross-compare, dogfood-selfcheck, self-rebuild-rerun, register-studio-mcp, fleet-status" >&2
      exit 2
      ;;
  esac
}

main "$@"
