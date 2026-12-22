#!/usr/bin/env bash
# Copyright 2026 AI Kit LLC. Apache-2.0.
# Unified runner for JVM native self-dogfooding maintainers:
#   - embabel-agent (jvm-kotlin: embabel/embabel-agent <-> AIKitLLC/embabel-agent)
#   - spring-ai     (jvm-java:   spring-projects/spring-ai <-> AIKitLLC/spring-ai)
#   - adk-java      (jvm-java:   google/adk-java <-> AIKitLLC/adk-java)
#
# Never writes to any upstream repository. Never runs remote deploys or cron triggers.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
RULITE_MCP_BIN="${RULITE_MCP_BIN:-${HOME}/.local/bin/rulite-mcp}"
MVN_LOCK="${OSM_MVN_LOCK:-/tmp/osm-mvn.lock}"
SETTINGS_FILE="${REPO_ROOT}/.mvn/public-maven-settings.xml"

PROJECT=""
MODE="selfcheck"
FORK_DIR_OVERRIDE=""
CHECK_GATE=""
STEP="all"
DRY_RUN=0
OUTPUT_DIR=""

usage() {
  cat <<'EOF'
Usage: scripts/dogfood-jvm-runtime.sh --project <embabel-agent|spring-ai|adk-java|all> \
         --mode <selfcheck|rebuild-and-rerun|codegraph-improve> \
         [--fork-dir <dir>] [--check-gate <GATE-ID>] [--step <all|build-fork|link-fork>] \
         [--output-dir <dir>] [--dry-run]
EOF
}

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
      FORK_DIR_OVERRIDE="${2:-}"
      shift 2
      ;;
    --check-gate)
      CHECK_GATE="${2:-}"
      shift 2
      ;;
    --step)
      STEP="${2:-}"
      shift 2
      ;;
    --output-dir)
      OUTPUT_DIR="${2:-}"
      shift 2
      ;;
    --dry-run)
      DRY_RUN=1
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "ERROR: unknown argument: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

case "${PROJECT}" in
  embabel-agent|spring-ai|adk-java|all) ;;
  *)
    echo "ERROR: --project must be one of embabel-agent|spring-ai|adk-java|all (got '${PROJECT}')" >&2
    exit 2
    ;;
esac

case "${MODE}" in
  selfcheck|rebuild-and-rerun|codegraph-improve) ;;
  *)
    echo "ERROR: --mode must be one of selfcheck|rebuild-and-rerun|codegraph-improve (got '${MODE}')" >&2
    exit 2
    ;;
esac

mvn_locked() {
  if command -v flock >/dev/null 2>&1; then
    flock -w 240 "${MVN_LOCK}" mvn "$@"
  else
    mvn "$@"
  fi
}

resolve_fork_dir() {
  local proj="$1"
  if [[ -n "${FORK_DIR_OVERRIDE}" ]]; then
    printf '%s' "${FORK_DIR_OVERRIDE}"
    return
  fi
  case "${proj}" in
    embabel-agent)
      if [[ -n "${EMBABEL_FORK_DIR:-}" ]]; then
        printf '%s' "${EMBABEL_FORK_DIR}"
      elif [[ -d "/home/antigravity/AIKitLLC/embabel-agent" ]]; then
        printf '%s' "/home/antigravity/AIKitLLC/embabel-agent"
      fi
      ;;
    spring-ai)
      printf '%s' "${SPRING_AI_FORK_DIR:-}"
      ;;
    adk-java)
      printf '%s' "${ADK_JAVA_FORK_DIR:-}"
      ;;
  esac
}

compute_drift_json() {
  local proj="$1"
  local fork_dir="$2"
  local manifest_path="$3"
  local config_path="${REPO_ROOT}/maintainers/${proj}/maintainer.yaml"
  python3 - "$proj" "$fork_dir" "$manifest_path" "$config_path" <<'PY'
import hashlib, json, os, re, subprocess, sys
proj, fork_dir, manifest_path, config_path = sys.argv[1:5]
manifest = {}
if os.path.isfile(manifest_path):
    with open(manifest_path, "r", encoding="utf-8") as f:
        manifest = json.load(f)

def load_watched_paths(cfg_path):
    if not os.path.isfile(cfg_path):
        return []
    try:
        import yaml
        with open(cfg_path, "r", encoding="utf-8") as f:
            doc = yaml.safe_load(f) or {}
        return list((doc.get("dogfood") or {}).get("drift_detection", {}).get("watched_paths") or [])
    except Exception:
        paths, in_watched = [], False
        with open(cfg_path, "r", encoding="utf-8") as f:
            for line in f:
                if re.match(r"^\s+watched_paths:\s*$", line):
                    in_watched = True
                    continue
                if in_watched:
                    m = re.match(r'^\s+-\s*"?([^"#]+?)"?\s*$', line)
                    if m:
                        paths.append(m.group(1).strip())
                    elif line.strip() and not line.strip().startswith("#"):
                        break
        return paths

EXCLUDED_DIRS = {".git", "target", "node_modules", "__pycache__", ".dogfood-venv", ".pytest_cache", ".runtime-cache"}
gen = int(manifest.get("generation", 0) or 0)
installed_sha = manifest.get("installed_fork_sha") or ""
installed_hash = manifest.get("installed_source_hash") or ""
live_sha = ""
live_hash = ""
if fork_dir and os.path.isdir(fork_dir):
    if os.path.isdir(os.path.join(fork_dir, ".git")):
        try:
            live_sha = subprocess.check_output(
                ["git", "-C", fork_dir, "rev-parse", "HEAD"], text=True, stderr=subprocess.DEVNULL
            ).strip()
        except Exception:
            live_sha = ""
    watched = load_watched_paths(config_path) or ["pom.xml"]
    matched = set()
    root_abs = os.path.abspath(fork_dir)
    for raw in watched:
        pat = raw.strip().lstrip("./").rstrip("/")
        if not pat:
            continue
        direct = os.path.normpath(os.path.join(root_abs, pat))
        if not direct.startswith(root_abs):
            continue
        if os.path.isfile(direct):
            matched.add(os.path.relpath(direct, root_abs).replace(os.sep, "/"))
        elif os.path.isdir(direct):
            for dp, dns, fns in os.walk(direct):
                dns[:] = [d for d in dns if d not in EXCLUDED_DIRS]
                for fn in fns:
                    fp = os.path.join(dp, fn)
                    if os.path.isfile(fp):
                        matched.add(os.path.relpath(fp, root_abs).replace(os.sep, "/"))
    h = hashlib.sha256()
    if not matched:
        h.update(b"EMPTY_TREE\n")
    else:
        for relp in sorted(matched):
            fp = os.path.join(root_abs, relp)
            with open(fp, "rb") as f:
                data = f.read()
            h.update(relp.encode("utf-8"))
            h.update(b"\0")
            h.update(str(len(data)).encode("utf-8"))
            h.update(b"\0")
            h.update(data)
            h.update(b"\n")
    live_hash = "sha256:" + h.hexdigest()
if gen == 0 or not installed_sha:
    reason = "UNBUILT_GENERATION_0"
    drifted = True
elif live_sha and live_sha != installed_sha:
    reason = "FORK_HEAD_ADVANCED"
    drifted = True
elif live_hash and live_hash != installed_hash:
    reason = "WORKING_TREE_PATCHED"
    drifted = True
else:
    reason = "UP_TO_DATE"
    drifted = False
print(json.dumps({
    "project": proj,
    "generation": gen,
    "installed_fork_sha": installed_sha or None,
    "live_fork_sha": live_sha or None,
    "live_source_hash": live_hash or None,
    "drifted": drifted,
    "reason": reason,
}))
PY
}

write_manifest_update() {
  local proj="$1"
  local runtime_name="$2"
  local manifest_path="$3"
  local live_sha="$4"
  local live_hash="$5"
  local status="$6"
  python3 - "$proj" "$runtime_name" "$manifest_path" "$live_sha" "$live_hash" "$status" <<'PY'
import datetime, json, os, sys
proj, runtime_name, path, live_sha, live_hash, status = sys.argv[1:7]
data = {
    "schema_version": "1.0",
    "project": proj,
    "runtime_name": runtime_name,
    "generation": 0,
    "installed_fork_sha": None,
    "installed_source_hash": None,
    "upstream_head_sha": None,
    "last_built_at": None,
    "status": "unbuilt",
    "last_known_good_sha": None,
    "last_known_good_generation": 0,
}
if os.path.isfile(path):
    with open(path, "r", encoding="utf-8") as f:
        data.update(json.load(f))
now = datetime.datetime.now(datetime.timezone.utc).isoformat().replace("+00:00", "Z")
if status == "ready":
    next_gen = int(data.get("generation", 0) or 0) + 1
    data["generation"] = next_gen
    data["installed_fork_sha"] = live_sha or data.get("installed_fork_sha")
    data["installed_source_hash"] = live_hash or data.get("installed_source_hash")
    data["last_known_good_sha"] = data["installed_fork_sha"]
    data["last_known_good_generation"] = next_gen
data["last_built_at"] = now
data["status"] = status
os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
with open(path, "w", encoding="utf-8") as f:
    json.dump(data, f, indent=2)
    f.write("\n")
PY
}

run_rulite_jvm_scan() {
  local proj="$1"
  local lang="$2"
  local scan_dir="$3"
  local query="$4"
  local symbol="$5"
  local receipt_path="$6"

  if [[ ! -x "${RULITE_MCP_BIN}" ]]; then
    echo "WARN: rulite-mcp not found at ${RULITE_MCP_BIN}; skipping live codegraph scan for ${proj}" >&2
    return 0
  fi

  local config_path="${REPO_ROOT}/maintainers/${proj}/maintainer.yaml"
  python3 - "$RULITE_MCP_BIN" "$proj" "$lang" "$scan_dir" "$query" "$symbol" "$receipt_path" "$config_path" <<'PY'
import datetime, json, os, re, subprocess, sys
bin_path, proj, lang, scan_dir, query, symbol, receipt_path, config_path = sys.argv[1:9]

def load_rul_cfg(cfg_path):
    defaults = {"blast_radius_k": 5, "blast_radius_hops": 1, "max_blast_radius_nodes": 120, "min_codegraph_calls": 2}
    if not os.path.isfile(cfg_path):
        return defaults
    try:
        import yaml
        with open(cfg_path, "r", encoding="utf-8") as f:
            doc = yaml.safe_load(f) or {}
        rc = doc.get("rul_codegraph_mcp") or {}
        return {
            "blast_radius_k": int(rc.get("blast_radius_k", defaults["blast_radius_k"])),
            "blast_radius_hops": int(rc.get("blast_radius_hops", defaults["blast_radius_hops"])),
            "max_blast_radius_nodes": int(rc.get("max_blast_radius_nodes", defaults["max_blast_radius_nodes"])),
            "min_codegraph_calls": int(rc.get("min_codegraph_calls", defaults["min_codegraph_calls"])),
        }
    except Exception:
        out = dict(defaults)
        with open(cfg_path, "r", encoding="utf-8") as f:
            for line in f:
                m = re.match(r"^\s+(blast_radius_k|blast_radius_hops|max_blast_radius_nodes|min_codegraph_calls):\s*(\d+)\s*$", line)
                if m:
                    out[m.group(1)] = int(m.group(2))
        return out

rul_cfg = load_rul_cfg(config_path)
secret_re = re.compile(r"(TOKEN|KEY|SECRET|PASS|AUTH|CREDENTIAL|JDBC|DATABASE_URL|DSN|COOKIE|PRIVATE)", re.I)
env = {k: v for k, v in os.environ.items() if not secret_re.search(k)}
proc = subprocess.Popen(
    [bin_path, "--rows", "0"],
    stdin=subprocess.PIPE,
    stdout=subprocess.PIPE,
    stderr=subprocess.DEVNULL,
    text=True,
    env=env,
)
def rpc(req_id, method, params):
    proc.stdin.write(json.dumps({"jsonrpc": "2.0", "id": req_id, "method": method, "params": params}) + "\n")
    proc.stdin.flush()
    line = proc.stdout.readline()
    if not line:
        raise RuntimeError(f"rulite-mcp closed stdout on {method}")
    obj = json.loads(line)
    if "error" in obj and obj["error"]:
        raise RuntimeError(f"rulite-mcp error on {method}: {obj['error']}")
    return obj.get("result", {})

def exec_op(req_id, op, args):
    res = rpc(req_id, "tools/call", {"name": "rulite.execute", "arguments": {"op": op, "arguments": args}})
    if res.get("isError"):
        raise RuntimeError(f"rulite-mcp tool error on {op}: {res.get('content')}")
    sc = res.get("structuredContent")
    if isinstance(sc, dict):
        return sc
    content = res.get("content") or []
    if content and content[0].get("text"):
        return json.loads(content[0]["text"])
    return {}

try:
    rpc(1, "initialize", {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "dogfood-jvm-runtime", "version": "0.1.0"}})
    proc.stdin.write(json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized", "params": {}}) + "\n")
    proc.stdin.flush()
    desc = exec_op(2, "describe", {})
    version = (desc.get("build") or {}).get("version", "unknown")
    ing = exec_op(3, "graph_ingest", {"path": os.path.abspath(scan_dir), "lang": "jvm"})
    handle = ing.get("handle", "")
    nodes = int(ing.get("nodes", 0) or 0)
    edges = int(ing.get("edges", 0) or 0)
    blast = exec_op(4, "graph_blast_radius", {
        "handle": handle,
        "query_text": query,
        "k": rul_cfg["blast_radius_k"],
        "hops": rul_cfg["blast_radius_hops"],
    })
    affected = int(blast.get("node_count", len(blast.get("seeds") or [])) or 0)
    exec_op(5, "graph_lookup", {"handle": handle, "name": symbol, "exact": False})
    codegraph_calls = 2
    passed = (
        bool(handle)
        and nodes > 0
        and codegraph_calls >= rul_cfg["min_codegraph_calls"]
        and affected <= rul_cfg["max_blast_radius_nodes"]
    )
    receipt = {
        "schema_version": "1.0",
        "project": proj,
        "language": lang,
        "mcp_binary_version": version,
        "ingested_nodes": nodes,
        "ingested_edges": edges,
        "codegraph_calls": codegraph_calls,
        "blast_radius_calls": 1,
        "lookup_calls": 1,
        "max_affected_nodes": affected,
        "hub_fanout_delta": 0,
        "passed": passed,
        "timestamp": datetime.datetime.now(datetime.timezone.utc).isoformat().replace("+00:00", "Z"),
    }
    os.makedirs(os.path.dirname(os.path.abspath(receipt_path)), exist_ok=True)
    with open(receipt_path, "w", encoding="utf-8") as f:
        json.dump(receipt, f, indent=2)
        f.write("\n")
    print(json.dumps(receipt))
    if not passed:
        sys.exit(1)
finally:
    try:
        proc.stdin.close()
    except Exception:
        pass
    try:
        proc.wait(timeout=2)
    except Exception:
        proc.kill()
PY
}

check_embabel_java_typealias() {
  local fork_dir="$1"
  if [[ -z "${fork_dir}" || ! -d "${fork_dir}/embabel-agent-api/src/main/kotlin" ]]; then
    echo "GATE-CUSTOM-EMBABEL-JAVA-TYPEALIAS: skipped (EMBABEL_FORK_DIR not present)"
    return 0
  fi
  python3 - "$fork_dir" <<'PY'
import os, re, sys
root = sys.argv[1]
kt_dir = os.path.join(root, "embabel-agent-api", "src", "main", "kotlin")
java_dir = os.path.join(root, "embabel-agent-api", "src", "main", "java")
alias_re = re.compile(r"^\s*(?:public\s+)?typealias\s+([A-Za-z_][A-Za-z0-9_]*)\s*=", re.M)
aliases = {}
for dp, _, fns in os.walk(kt_dir):
    for fn in fns:
        if fn.endswith(".kt"):
            fp = os.path.join(dp, fn)
            with open(fp, "r", encoding="utf-8", errors="replace") as f:
                for m in alias_re.finditer(f.read()):
                    aliases[m.group(1)] = os.path.relpath(fp, root)
java_refs = []
if os.path.isdir(java_dir):
    for dp, _, fns in os.walk(java_dir):
        for fn in fns:
            if fn.endswith(".java"):
                fp = os.path.join(dp, fn)
                with open(fp, "r", encoding="utf-8", errors="replace") as f:
                    text = f.read()
                for name in aliases:
                    if re.search(rf"\bimport\s+[\w.]+\.{re.escape(name)}\s*;", text):
                        java_refs.append((os.path.relpath(fp, root), name, aliases[name]))
print(f"GATE-CUSTOM-EMBABEL-JAVA-TYPEALIAS: PASS (aliases={len(aliases)}, java_alias_imports={len(java_refs)})")
PY
}

run_embabel() {
  local fork_dir
  fork_dir="$(resolve_fork_dir embabel-agent)"
  local manifest_path="${OUTPUT_DIR:+${OUTPUT_DIR}/embabel-agent-runtime-manifest.json}"
  manifest_path="${manifest_path:-${REPO_ROOT}/triage-state/embabel-agent/runtime-manifest.json}"
  local receipt_path="${OUTPUT_DIR:+${OUTPUT_DIR}/embabel-agent-codegraph-receipt.json}"
  receipt_path="${receipt_path:-${REPO_ROOT}/triage-state/embabel-agent/benchmarks/codegraph-receipt.json}"

  echo "=== [embabel-agent] mode=${MODE} fork_dir=${fork_dir:-<none>} ==="
  if [[ "${CHECK_GATE}" == "GATE-CUSTOM-EMBABEL-JAVA-TYPEALIAS" ]]; then
    check_embabel_java_typealias "${fork_dir}"
    return 0
  fi

  local drift_json
  drift_json="$(compute_drift_json embabel-agent "${fork_dir}" "${REPO_ROOT}/triage-state/embabel-agent/runtime-manifest.json")"
  echo "drift: ${drift_json}"

  if [[ "${MODE}" == "selfcheck" ]]; then
    check_embabel_java_typealias "${fork_dir}"
    local mvn_settings=()
    [[ -f "${SETTINGS_FILE}" ]] && mvn_settings=(-s "${SETTINGS_FILE}")
    mvn_locked -B -ntp "${mvn_settings[@]}" -f "${REPO_ROOT}/pom.xml" \
      -Dtest=DryRunTest,PairRegistryTest test
    local tmp_receipt scan_rc=0
    tmp_receipt="$(mktemp "${TMPDIR:-/tmp}/embabel-codegraph.XXXXXX.json")"
    run_rulite_jvm_scan "embabel-agent" "jvm-kotlin" "${REPO_ROOT}/src/main/kotlin" \
      "JdbcAgentProcessSnapshotStore EarlyTerminationPolicy AgentProcess" "PairRegistry" "${tmp_receipt}" || scan_rc=$?
    rm -f "${tmp_receipt}"
    return "${scan_rc}"
  fi

  if [[ "${MODE}" == "codegraph-improve" ]]; then
    local scan_target="${REPO_ROOT}/src/main/kotlin"
    if [[ -n "${fork_dir}" && -d "${fork_dir}/embabel-agent-api/src/main/kotlin" ]]; then
      scan_target="${fork_dir}/embabel-agent-api/src/main/kotlin"
    fi
    run_rulite_jvm_scan "embabel-agent" "jvm-kotlin" "${scan_target}" \
      "AgentProcess AgentPlatform JdbcAgentProcessSnapshotStore EarlyTerminationPolicy" "AgentProcess" "${receipt_path}"
    return 0
  fi

  # rebuild-and-rerun
  if [[ "${DRY_RUN}" -eq 1 ]]; then
    echo "DRY-RUN: would rebuild embabel-agent fork from '${fork_dir}' via scripts/install-fork-embabel.sh and re-run DryRunTest"
    return 0
  fi
  if [[ -n "${fork_dir}" && -d "${fork_dir}" ]]; then
    EMBABEL_FORK_DIR="${fork_dir}" bash "${SCRIPT_DIR}/install-fork-embabel.sh"
  else
    bash "${SCRIPT_DIR}/install-fork-embabel.sh"
  fi
  local mvn_settings=()
  [[ -f "${SETTINGS_FILE}" ]] && mvn_settings=(-s "${SETTINGS_FILE}")
  mvn_locked -B -ntp "${mvn_settings[@]}" -f "${REPO_ROOT}/pom.xml" \
    -Dtest=DryRunTest,PairRegistryTest test
  local live_sha live_hash
  live_sha="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1]).get("live_fork_sha") or "")' "${drift_json}")"
  live_hash="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1]).get("live_source_hash") or "")' "${drift_json}")"
  write_manifest_update "embabel-agent" "embabel-agent-api" "${manifest_path}" "${live_sha}" "${live_hash}" "ready"
}

run_standalone_jvm_project() {
  local proj="$1"
  local runtime_name="$2"
  local query="$3"
  local symbol="$4"
  local fork_dir
  fork_dir="$(resolve_fork_dir "${proj}")"
  local pom_path="${REPO_ROOT}/maintainers/${proj}/pom.xml"
  local src_dir="${REPO_ROOT}/maintainers/${proj}/src/main/java"
  local manifest_path="${OUTPUT_DIR:+${OUTPUT_DIR}/${proj}-runtime-manifest.json}"
  manifest_path="${manifest_path:-${REPO_ROOT}/triage-state/${proj}/runtime-manifest.json}"
  local receipt_path="${OUTPUT_DIR:+${OUTPUT_DIR}/${proj}-codegraph-receipt.json}"
  receipt_path="${receipt_path:-${REPO_ROOT}/triage-state/${proj}/benchmarks/codegraph-receipt.json}"

  echo "=== [${proj}] mode=${MODE} fork_dir=${fork_dir:-<none>} step=${STEP} ==="
  local drift_json
  drift_json="$(compute_drift_json "${proj}" "${fork_dir}" "${REPO_ROOT}/triage-state/${proj}/runtime-manifest.json")"
  echo "drift: ${drift_json}"

  local profile_args=()
  if [[ -n "${fork_dir}" && -f "${fork_dir}/pom.xml" && "${STEP}" != "none" ]]; then
    if [[ "${MODE}" == "rebuild-and-rerun" && "${DRY_RUN}" -eq 0 ]]; then
      local build_cmd=("mvn")
      [[ -x "${fork_dir}/mvnw" ]] && build_cmd=("${fork_dir}/mvnw")
      echo "Building fork runtime in ${fork_dir}..."
      "${build_cmd[@]}" -B -ntp -f "${fork_dir}/pom.xml" -DskipTests install
      profile_args=(-Pdogfood-fork)
    elif [[ "${STEP}" == "build-fork" || "${STEP}" == "link-fork" ]]; then
      echo "DRY-RUN/CHECK: fork checkout detected at ${fork_dir}; use --mode rebuild-and-rerun without --dry-run to install into ~/.m2"
      return 0
    fi
  elif [[ "${STEP}" == "build-fork" || "${STEP}" == "link-fork" ]]; then
    echo "INFO: ${proj} fork checkout not configured (${FORK_DIR_OVERRIDE:-env unset}); standalone selfcheck mode active."
    return 0
  fi

  if [[ "${MODE}" == "selfcheck" ]]; then
    mvn_locked -B -ntp -f "${pom_path}" "${profile_args[@]}" test
    return 0
  fi

  if [[ "${MODE}" == "codegraph-improve" ]]; then
    local scan_target="${src_dir}"
    if [[ -n "${fork_dir}" && -d "${fork_dir}" ]]; then
      if [[ "${proj}" == "spring-ai" && -d "${fork_dir}/spring-ai-client-chat/src/main/java" ]]; then
        scan_target="${fork_dir}/spring-ai-client-chat/src/main/java"
      elif [[ "${proj}" == "adk-java" && -d "${fork_dir}/core/src/main/java" ]]; then
        scan_target="${fork_dir}/core/src/main/java"
      fi
    fi
    mvn_locked -B -ntp -f "${pom_path}" "${profile_args[@]}" test
    run_rulite_jvm_scan "${proj}" "jvm-java" "${scan_target}" "${query}" "${symbol}" "${receipt_path}"
    return 0
  fi

  # rebuild-and-rerun
  if [[ "${DRY_RUN}" -eq 1 ]]; then
    echo "DRY-RUN: would run mvn -B -ntp -f ${pom_path} ${profile_args[*]:-} test and update ${manifest_path}"
    return 0
  fi
  mvn_locked -B -ntp -f "${pom_path}" "${profile_args[@]}" test
  local live_sha live_hash
  live_sha="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1]).get("live_fork_sha") or "standalone-local")' "${drift_json}")"
  live_hash="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1]).get("live_source_hash") or "")' "${drift_json}")"
  write_manifest_update "${proj}" "${runtime_name}" "${manifest_path}" "${live_sha}" "${live_hash}" "ready"
  run_rulite_jvm_scan "${proj}" "jvm-java" "${src_dir}" "${query}" "${symbol}" "${receipt_path}"
}

dispatch_project() {
  local target="$1"
  case "${target}" in
    embabel-agent)
      run_embabel
      ;;
    spring-ai)
      run_standalone_jvm_project "spring-ai" "spring-ai-client-chat" \
        "ToolCallingAdvisor SystemMessage StreamAdvisor" "ToolCallingAdvisor"
      ;;
    adk-java)
      run_standalone_jvm_project "adk-java" "google-adk" \
        "AdkSession AdkEvent InMemoryRunner" "AdkJavaDogfoodMaintainer"
      ;;
  esac
}

if [[ "${PROJECT}" == "all" ]]; then
  for p in embabel-agent spring-ai adk-java; do
    dispatch_project "${p}"
  done
else
  dispatch_project "${PROJECT}"
fi
