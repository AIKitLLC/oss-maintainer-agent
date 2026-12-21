#!/usr/bin/env bash
# Copyright 2026 AI Kit LLC. Licensed under the Apache License, Version 2.0.
#
# Read-only 7-repo Fleet Scorecard generator for AIKitLLC/oss-maintainer-agent.
# Reads registry.yaml (all 7 pairs + maintainer_repo values) and emits deterministic
# JSON and Markdown reports covering:
#   - Latest GitHub Actions run conclusion per maintainer_repo for:
#       ci.yml, arcade-agent-analysis.yml, redteam-doctrine.yml, maintainer-loop.yml
#   - Fork vs upstream M-SYNC-LAG (ahead_by / behind_by)
#   - Open fork PR count and latest fork default-branch SHA
#
# Safety invariants:
#   - Strictly READ-ONLY (GET requests only; zero writes to any repo, PR, or issue).
#   - Zero secrets echoed or persisted.
#   - --offline-smoke performs zero network calls and emits deterministic output.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
PROJECT="all"
OUTPUT_JSON=""
OUTPUT_MD=""
OFFLINE_SMOKE="false"

usage() {
  cat <<'EOF'
Usage: scripts/fleet-health-report.sh [OPTIONS]

Options:
  --repo-root <dir>       Repository root containing registry.yaml (default: parent of scripts/)
  --project <id|all>      Target pair ID from registry.yaml or 'all' (default: all)
  --output-json <path>    Write deterministic JSON Fleet Scorecard to <path>
  --output-md <path>      Write deterministic Markdown Fleet Scorecard to <path>
  --offline-smoke         Zero-network deterministic mode for CI/local testing
  -h, --help              Show this help text and exit
EOF
}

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
    --output-json)
      OUTPUT_JSON="$2"
      shift 2
      ;;
    --output-json=*)
      OUTPUT_JSON="${1#*=}"
      shift
      ;;
    --output-md)
      OUTPUT_MD="$2"
      shift 2
      ;;
    --output-md=*)
      OUTPUT_MD="${1#*=}"
      shift
      ;;
    --offline-smoke)
      OFFLINE_SMOKE="true"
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

REPO_ROOT="$(cd "${REPO_ROOT}" && pwd)"

python3 - "${REPO_ROOT}" "${PROJECT}" "${OFFLINE_SMOKE}" "${OUTPUT_JSON}" "${OUTPUT_MD}" <<'PY'
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

repo_root = pathlib.Path(sys.argv[1])
requested_project = sys.argv[2]
offline_smoke = sys.argv[3].lower() == "true"
output_json = sys.argv[4]
output_md = sys.argv[5]

WORKFLOWS = [
    "ci.yml",
    "arcade-agent-analysis.yml",
    "redteam-doctrine.yml",
    "maintainer-loop.yml",
]

registry_path = repo_root / "registry.yaml"
if not registry_path.is_file():
    print(f"ERROR: registry.yaml not found at {registry_path}", file=sys.stderr)
    sys.exit(1)

raw_yaml = registry_path.read_text(encoding="utf-8")


def load_yaml_stdlib(text: str):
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

    lines = []
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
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
        lines.append((len(cleaned) - len(cleaned.lstrip(" ")), cleaned.lstrip(" ")))

    def parse_block(idx: int):
        if idx >= len(lines):
            return None, idx
        indent, content = lines[idx]
        if content.startswith("- "):
            arr = []
            while idx < len(lines):
                cur_ind, cur = lines[idx]
                if cur_ind != indent or not cur.startswith("- "):
                    break
                rest = cur[2:].strip()
                if ":" in rest and not (rest.startswith('"') or rest.startswith("'")):
                    k, v = rest.split(":", 1)
                    obj = {}
                    v = v.strip()
                    if v == "":
                        nested, idx = parse_block(idx + 1)
                        obj[k.strip()] = nested
                    else:
                        obj[k.strip()] = parse_scalar(v)
                        idx += 1
                    while idx < len(lines) and lines[idx][0] > cur_ind:
                        _, sub = lines[idx]
                        if sub.startswith("- "):
                            break
                        sk, sv = sub.split(":", 1)
                        sv = sv.strip()
                        if sv == "":
                            nested, idx = parse_block(idx + 1)
                            obj[sk.strip()] = nested
                        else:
                            obj[sk.strip()] = parse_scalar(sv)
                            idx += 1
                    arr.append(obj)
                else:
                    arr.append(parse_scalar(rest))
                    idx += 1
            return arr, idx
        obj = {}
        while idx < len(lines):
            cur_ind, cur = lines[idx]
            if cur_ind != indent or cur.startswith("- "):
                break
            k, v = cur.split(":", 1)
            v = v.strip()
            if v == "":
                if idx + 1 < len(lines) and lines[idx + 1][0] > cur_ind:
                    nested, idx = parse_block(idx + 1)
                    obj[k.strip()] = nested
                elif idx + 1 < len(lines) and lines[idx + 1][0] == cur_ind and lines[idx + 1][1].startswith("- "):
                    nested, idx = parse_block(idx + 1)
                    obj[k.strip()] = nested
                else:
                    obj[k.strip()] = None
                    idx += 1
            else:
                obj[k.strip()] = parse_scalar(v)
                idx += 1
        return obj, idx

    parsed, _ = parse_block(0)
    return parsed


try:
    import yaml  # type: ignore

    registry = yaml.safe_load(raw_yaml)
except ImportError:
    registry = load_yaml_stdlib(raw_yaml)

all_pairs = sorted(registry.get("pairs", []), key=lambda p: p["id"])
valid_ids = [p["id"] for p in all_pairs]

if requested_project == "all":
    selected_pairs = all_pairs
elif requested_project in valid_ids:
    selected_pairs = [p for p in all_pairs if p["id"] == requested_project]
else:
    print(
        f"ERROR: Unknown project '{requested_project}'. Valid values: all, {', '.join(valid_ids)}",
        file=sys.stderr,
    )
    sys.exit(2)

gh_bin = shutil.which("gh")
gh_token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN") or ""


def gh_get_json(endpoint: str):
    """Strictly read-only GET against GitHub REST API. Returns (data, status_label)."""
    if offline_smoke:
        return None, "offline"
    clean = endpoint.lstrip("/")
    if gh_bin and gh_token:
        try:
            proc = subprocess.run(
                [gh_bin, "api", "-X", "GET", clean],
                capture_output=True,
                text=True,
                timeout=20,
                check=False,
            )
            if proc.returncode == 0 and proc.stdout.strip():
                return json.loads(proc.stdout), "ok"
            err = (proc.stderr or "").lower()
            if "404" in err or "not found" in err:
                return None, "not-found"
            return None, "unavailable"
        except (subprocess.SubprocessError, json.JSONDecodeError):
            return None, "unavailable"

    url = f"https://api.github.com/{clean}"
    req = urllib.request.Request(url, method="GET")
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("User-Agent", "oss-maintainer-agent-fleet-scorecard")
    if gh_token:
        req.add_header("Authorization", f"Bearer {gh_token}")
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            body = resp.read().decode("utf-8")
            return json.loads(body), "ok"
    except urllib.error.HTTPError as exc:
        if exc.code == 404:
            return None, "not-found"
        return None, "unavailable"
    except (urllib.error.URLError, json.JSONDecodeError, TimeoutError):
        return None, "unavailable"


def fetch_latest_workflow(repo: str, workflow_file: str):
    if offline_smoke:
        return {"status": "offline", "conclusion": "offline", "run_id": None, "head_sha": None}
    data, state = gh_get_json(f"repos/{repo}/actions/workflows/{workflow_file}/runs?per_page=1")
    if state != "ok" or not isinstance(data, dict):
        return {"status": state, "conclusion": state, "run_id": None, "head_sha": None}
    runs = data.get("workflow_runs") or []
    if not runs:
        return {"status": "no-runs", "conclusion": "no-runs", "run_id": None, "head_sha": None}
    latest = runs[0]
    run_status = latest.get("status") or "unknown"
    conclusion = latest.get("conclusion") or run_status
    head_sha = (latest.get("head_sha") or "")[:7] or None
    return {
        "status": run_status,
        "conclusion": conclusion,
        "run_id": latest.get("id"),
        "head_sha": head_sha,
    }


def fetch_pair_row(pair: dict):
    pid = pair["id"]
    upstream_repo = pair["upstream_repo"]
    upstream_branch = pair.get("upstream_default_branch", "main")
    fork_repo = pair["fork_repo"]
    fork_branch = pair.get("fork_default_branch", "main")
    maintainer_repo = pair.get("maintainer_repo") or "AIKitLLC/oss-maintainer-agent"
    upstream_owner = upstream_repo.split("/", 1)[0]

    workflows = {wf: fetch_latest_workflow(maintainer_repo, wf) for wf in WORKFLOWS}

    if offline_smoke:
        sync_lag = {"ahead_by": None, "behind_by": None, "status": "offline"}
        fork_head_sha = None
        open_fork_prs = None
    else:
        cmp_ref = urllib.parse.quote(f"{upstream_owner}:{upstream_branch}...{fork_branch}", safe=":")
        cmp_data, cmp_state = gh_get_json(f"repos/{fork_repo}/compare/{cmp_ref}")
        if cmp_state == "ok" and isinstance(cmp_data, dict):
            sync_lag = {
                "ahead_by": cmp_data.get("ahead_by"),
                "behind_by": cmp_data.get("behind_by"),
                "status": "ok",
            }
        else:
            sync_lag = {"ahead_by": None, "behind_by": None, "status": cmp_state}

        head_data, head_state = gh_get_json(f"repos/{fork_repo}/commits/{urllib.parse.quote(fork_branch)}")
        if head_state == "ok" and isinstance(head_data, dict) and head_data.get("sha"):
            fork_head_sha = head_data["sha"][:7]
        else:
            fork_head_sha = None

        pulls_data, pulls_state = gh_get_json(f"repos/{fork_repo}/pulls?state=open&per_page=100")
        if pulls_state == "ok" and isinstance(pulls_data, list):
            open_fork_prs = len(pulls_data)
        else:
            open_fork_prs = None

    return {
        "pair_id": pid,
        "language": pair["language"],
        "upstream_repo": upstream_repo,
        "fork_repo": fork_repo,
        "fork_default_branch": fork_branch,
        "fork_head_sha": fork_head_sha,
        "maintainer_repo": maintainer_repo,
        "open_fork_prs": open_fork_prs,
        "sync_lag": sync_lag,
        "workflows": workflows,
    }


rows = [fetch_pair_row(p) for p in selected_pairs]

report = {
    "schema_version": "1.0",
    "mode": "offline-smoke" if offline_smoke else "live-read-only",
    "project_filter": requested_project,
    "pair_count": len(rows),
    "tracked_workflows": WORKFLOWS,
    "pairs": rows,
}

json_text = json.dumps(report, indent=2, sort_keys=True) + "\n"


def fmt_val(v):
    return "—" if v is None else str(v)


md_lines = [
    "# 7-Repo OSS Maintainer Fleet Scorecard",
    "",
    f"- **Mode**: `{report['mode']}`",
    f"- **Pairs evaluated**: `{report['pair_count']}` (`{requested_project}`)",
    "- **Upstream access**: read-only GET only (zero mutations, zero secrets)",
    "",
    "| Pair | Maintainer Repo | Fork `main` SHA | `M-SYNC-LAG` (`ahead`/`behind`) | Open Fork PRs | `ci.yml` | `arcade-agent-analysis.yml` | `redteam-doctrine.yml` | `maintainer-loop.yml` |",
    "| --- | --- | --- | --- | ---: | --- | --- | --- | --- |",
]

for r in rows:
    lag = r["sync_lag"]
    lag_str = f"`+{lag['ahead_by']}/-{lag['behind_by']}`" if lag["status"] == "ok" else f"`{lag['status']}`"
    sha_str = f"`{r['fork_head_sha']}`" if r["fork_head_sha"] else "—"
    wf = r["workflows"]
    md_lines.append(
        f"| `{r['pair_id']}` | `{r['maintainer_repo']}` | {sha_str} | {lag_str} | "
        f"{fmt_val(r['open_fork_prs'])} | "
        f"`{wf['ci.yml']['conclusion']}` | "
        f"`{wf['arcade-agent-analysis.yml']['conclusion']}` | "
        f"`{wf['redteam-doctrine.yml']['conclusion']}` | "
        f"`{wf['maintainer-loop.yml']['conclusion']}` |"
    )

md_text = "\n".join(md_lines) + "\n"

if output_json:
    p_json = pathlib.Path(output_json)
    p_json.parent.mkdir(parents=True, exist_ok=True)
    p_json.write_text(json_text, encoding="utf-8")

if output_md:
    p_md = pathlib.Path(output_md)
    p_md.parent.mkdir(parents=True, exist_ok=True)
    p_md.write_text(md_text, encoding="utf-8")

if not output_md and not output_json:
    sys.stdout.write(md_text)
else:
    print(f"fleet-health-report: mode={report['mode']} pairs={len(rows)} json={output_json or '-'} md={output_md or '-'}")
PY
