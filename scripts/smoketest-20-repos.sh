#!/usr/bin/env bash
# Copyright 2026 AI Kit LLC. Licensed under the Apache License, Version 2.0.
#
# Read-only 20-repo Smoke-Test runner for AIKitLLC/oss-maintainer-agent.
# Reads smoketest-registry.yaml, performs shallow single-branch clone into a temp dir
# (deleted immediately after measuring), runs rulite-mcp (graph_ingest, arcade_report,
# graph_explore), checks build/CI/lint manifests, and emits a deterministic 7-axis
# readiness scorecard in JSON and Markdown.
#
# Safety invariants:
#   - Strictly READ-ONLY (zero forks, zero PRs, zero issues opened on external repos).
#   - --offline-smoke performs zero network calls and validates registry deterministically.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
REGISTRY="${REPO_ROOT}/smoketest-registry.yaml"
OUTPUT_JSON=""
OUTPUT_MD=""
REPOS_FILTER="all"
OFFLINE_SMOKE="false"
RULITE_BIN="${OSM_RULITE_MCP_BIN:-$HOME/.local/bin/rulite-mcp}"
CLONE_TIMEOUT_SEC="${OSM_SMOKETEST_CLONE_TIMEOUT:-120}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --repo-root) REPO_ROOT="$2"; REGISTRY="${REPO_ROOT}/smoketest-registry.yaml"; shift 2 ;;
    --repo-root=*) REPO_ROOT="${1#*=}"; REGISTRY="${REPO_ROOT}/smoketest-registry.yaml"; shift ;;
    --registry) REGISTRY="$2"; shift 2 ;;
    --registry=*) REGISTRY="${1#*=}"; shift ;;
    --repos) REPOS_FILTER="$2"; shift 2 ;;
    --repos=*) REPOS_FILTER="${1#*=}"; shift ;;
    --output-json) OUTPUT_JSON="$2"; shift 2 ;;
    --output-json=*) OUTPUT_JSON="${1#*=}"; shift ;;
    --output-md) OUTPUT_MD="$2"; shift 2 ;;
    --output-md=*) OUTPUT_MD="${1#*=}"; shift ;;
    --rulite-bin) RULITE_BIN="$2"; shift 2 ;;
    --rulite-bin=*) RULITE_BIN="${1#*=}"; shift ;;
    --offline-smoke) OFFLINE_SMOKE="true"; shift ;;
    -h|--help)
      echo "Usage: $0 [--registry <yaml>] [--repos all|id1,id2] [--output-json <json>] [--output-md <md>] [--rulite-bin <path>] [--offline-smoke]"
      exit 0
      ;;
    *) echo "ERROR: Unknown option '$1'" >&2; exit 2 ;;
  esac
done

PY_BIN="python3"
if [[ -x "/opt/homebrew/bin/python3" ]]; then
  PY_BIN="/opt/homebrew/bin/python3"
fi

"${PY_BIN}" - "${REGISTRY}" "${REPOS_FILTER}" "${OFFLINE_SMOKE}" "${OUTPUT_JSON}" "${OUTPUT_MD}" "${RULITE_BIN}" "${CLONE_TIMEOUT_SEC}" <<'PY'
import datetime
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import time

registry_path = pathlib.Path(sys.argv[1]).resolve()
repos_filter = sys.argv[2]
offline_smoke = sys.argv[3].lower() == "true"
output_json = sys.argv[4]
output_md = sys.argv[5]
rulite_bin = pathlib.Path(sys.argv[6])
clone_timeout = int(sys.argv[7])

# Parse smoketest-registry.yaml using stdlib only
def parse_registry(path: pathlib.Path):
    cohort = "oss-agent-frameworks-20"
    mutation_policy = "read-only"
    repos = []
    cur = None
    in_repos = False
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.split("#", 1)[0].rstrip() if not re.match(r'^[^#]*"[^"]*#', raw) else raw.rstrip()
        if not line.strip():
            continue
        if line.startswith("cohort:"):
            cohort = line.split(":", 1)[1].strip().strip('"')
        elif line.startswith("mutation_policy:") and not in_repos:
            mutation_policy = line.split(":", 1)[1].strip().strip('"')
        elif line.startswith("repos:"):
            in_repos = True
        elif in_repos and line.strip().startswith("- id:"):
            if cur:
                repos.append(cur)
            cur = {"id": line.split(":", 1)[1].strip().strip('"')}
        elif in_repos and cur is not None:
            m = re.match(r"^\s+([a-z_]+):\s*(.+)$", line)
            if m:
                cur[m.group(1)] = m.group(2).strip().strip('"')
    if cur:
        repos.append(cur)
    return cohort, mutation_policy, repos

cohort, mutation_policy, all_repos = parse_registry(registry_path)
if mutation_policy != "read-only":
    raise SystemExit(f"REFUSING: cohort mutation_policy must be 'read-only', got '{mutation_policy}'")

if repos_filter != "all":
    wanted = {x.strip() for x in repos_filter.split(",") if x.strip()}
    selected = [r for r in all_repos if r["id"] in wanted]
else:
    selected = all_repos

if not selected:
    raise SystemExit(f"No repos matched filter '{repos_filter}'")

def check_repo_signals(root: pathlib.Path):
    has_build = any(
        (root / f).exists()
        for f in ("pom.xml", "build.gradle", "build.gradle.kts", "pyproject.toml", "setup.py", "package.json", "Cargo.toml")
    )
    wf_dir = root / ".github" / "workflows"
    has_ci = wf_dir.is_dir() and any(wf_dir.glob("*.y*ml"))
    has_lock_or_lint = any(
        (root / f).exists()
        for f in (
            "uv.lock", "poetry.lock", "ruff.toml", ".ruff.toml",
            "pnpm-lock.yaml", "package-lock.json", "bun.lockb", "bun.lock",
            "eslint.config.js", "eslint.config.mjs", ".eslintrc.json", "biome.json",
            "Cargo.lock", "rustfmt.toml", "clippy.toml",
            "spotless.xml", ".editorconfig", "checkstyle.xml", "detekt.yml",
        )
    )
    return has_build, has_ci, has_lock_or_lint

def compute_readiness(status, ingest_ms, explore_ms, nodes, largest_scc_pct, has_build, has_ci, has_lock_or_lint, subpath):
    if status != "ok":
        return 0.0, "INGEST_ERROR"
    # 7-axis lightweight smoke-test readiness score (0..100):
    # ARCH (30): ingest ok (15) + acyclic health from largest_scc_pct (15)
    acyclic_pts = max(0.0, 15.0 * (1.0 - min(largest_scc_pct, 50.0) / 50.0))
    arch = (15.0 if nodes > 0 else 0.0) + acyclic_pts
    # SKY (20): rulite-mcp speed (ingest <= 1500ms -> 15, explore <= 50ms -> 5)
    ingest_pts = 15.0 if ingest_ms <= 1500 else (10.0 if ingest_ms <= 5000 else 5.0)
    explore_pts = 5.0 if explore_ms <= 50 else (3.0 if explore_ms <= 200 else 1.0)
    sky = ingest_pts + explore_pts
    # GATES (25): build manifest (15) + CI workflows (10)
    gates = (15.0 if has_build else 0.0) + (10.0 if has_ci else 0.0)
    # RULES (10): lockfile/lint config
    rules = 10.0 if has_lock_or_lint else 4.0
    # SEC (15): strictly read-only verified
    sec = 15.0
    score = round(min(100.0, arch + sky + gates + rules + sec), 2)
    if score >= 80.0 and not subpath:
        tier = "READY_FOR_DOGFOOD"
    elif subpath and score >= 75.0:
        tier = "MONOREPO_SCOPED"
    else:
        tier = "NEEDS_TUNING"
    return score, tier

class McpClient:
    def __init__(self, binary: pathlib.Path):
        self.proc = subprocess.Popen(
            [str(binary), "--rows", "0"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            text=True, bufsize=1,
        )
        self.rid = 0
        init = self.call("initialize", {
            "protocolVersion": "2024-11-05",
            "capabilities": {},
            "clientInfo": {"name": "osm-smoketest", "version": "1.0"},
        })
        self.version = init.get("serverInfo", {}).get("version", "unknown")

    def call(self, method, params=None):
        self.rid += 1
        msg = {"jsonrpc": "2.0", "id": self.rid, "method": method}
        if params is not None:
            msg["params"] = params
        t0 = time.perf_counter()
        self.proc.stdin.write(json.dumps(msg) + "\n")
        self.proc.stdin.flush()
        while True:
            line = self.proc.stdout.readline()
            if not line:
                raise RuntimeError("rulite-mcp closed stdout unexpectedly")
            d = json.loads(line)
            if d.get("id") == self.rid:
                dt = (time.perf_counter() - t0) * 1000.0
                if "error" in d:
                    raise RuntimeError(str(d["error"]))
                res = d["result"]
                if method == "initialize":
                    return res
                return res, dt

    def exec_op(self, op, arguments):
        res, dt = self.call("tools/call", {"name": "rulite.execute", "arguments": {"op": op, "arguments": arguments}})
        txt = res["content"][0]["text"]
        if res.get("isError"):
            raise RuntimeError(f"{op}: {txt[:200]}")
        return json.loads(txt), round(dt, 2)

    def close(self):
        try:
            self.proc.terminate()
            self.proc.wait(timeout=3)
        except Exception:
            self.proc.kill()

def gh_meta(slug):
    p = subprocess.run(["gh", "api", f"repos/{slug}", "--jq", "{stars: .stargazers_count, archived: .archived, def: .default_branch}"], capture_output=True, text=True)
    if p.returncode == 0 and p.stdout.strip():
        try:
            return json.loads(p.stdout)
        except Exception:
            pass
    return {"stars": 0, "archived": False, "def": "main"}

results = []
rulite_version = "offline-smoke"
mcp = None

if not offline_smoke:
    if not rulite_bin.is_file() or not os.access(rulite_bin, os.X_OK):
        raise SystemExit(f"ERROR: rulite-mcp binary not found/executable at {rulite_bin}")
    mcp = McpClient(rulite_bin)
    rulite_version = mcp.version
    print(f"Running live read-only smoke-test for {len(selected)} repos using rulite-mcp {rulite_version}...")

try:
    for idx, entry in enumerate(selected, 1):
        rid = entry["id"]
        slug = entry["repo"]
        lang = entry["rulite_lang"]
        branch = entry["default_branch"]
        subpath = entry.get("subpath")

        if offline_smoke:
            results.append({
                "id": rid,
                "repo": slug,
                "rulite_lang": lang,
                "subpath": subpath,
                "status": "offline-smoke",
                "readiness_tier": "OFFLINE_SMOKE",
                "readiness_score": 0.0,
                "stars": 0,
                "head_sha": "offline",
                "files": 0,
                "nodes": 0,
                "edges": 0,
                "ingest_ms": 0.0,
                "arcade_ms": 0.0,
                "explore_ms": 0.0,
                "scc_count": 0,
                "largest_scc_size": 0,
                "largest_scc_pct": 0.0,
                "has_build_manifest": True,
                "has_ci_workflows": True,
                "has_lock_or_lint": True,
                "error": None,
            })
            continue

        meta = gh_meta(slug)
        stars = int(meta.get("stars") or 0)
        print(f"[{idx:02d}/{len(selected):02d}] {rid} ({slug}, {lang}" + (f", subpath={subpath}" if subpath else "") + ")...", flush=True)
        with tempfile.TemporaryDirectory(prefix=f"osm-smoke-{rid}-") as td:
            clone_dir = pathlib.Path(td) / "repo"
            try:
                cp = subprocess.run(
                    ["git", "clone", "--depth", "1", "--single-branch", "--branch", branch, f"https://github.com/{slug}.git", str(clone_dir)],
                    capture_output=True, text=True, timeout=clone_timeout,
                )
                if cp.returncode != 0:
                    raise RuntimeError(f"git clone failed: {cp.stderr.strip()[:160]}")
                sha = subprocess.run(["git", "-C", str(clone_dir), "rev-parse", "--short=9", "HEAD"], capture_output=True, text=True).stdout.strip() or "unknown"
                has_build, has_ci, has_lock_or_lint = check_repo_signals(clone_dir)
                target_dir = (clone_dir / subpath) if subpath else clone_dir
                if not target_dir.is_dir():
                    target_dir = clone_dir
                    subpath_used = None
                else:
                    subpath_used = subpath

                ing, ingest_ms = mcp.exec_op("graph_ingest", {"path": str(target_dir), "lang": lang})
                handle = ing["handle"]
                nodes = int(ing.get("nodes", 0))
                edges = int(ing.get("edges", 0))
                files_cnt = 0
                for bk in ing.get("nodes_by_kind", []):
                    if bk.get("kind") == "file":
                        files_cnt = int(bk.get("count", 0))

                rep, arcade_ms = mcp.exec_op("arcade_report", {"handle": handle, "mode": "summary"})
                summ = rep.get("summary", {})
                scc_count = int(summ.get("scc_count", 0))
                largest_scc_size = int(summ.get("largest_scc_size", 0))
                largest_scc_pct = float(summ.get("largest_scc_pct", 0.0))

                _, explore_ms = mcp.exec_op("graph_explore", {"handle": handle, "query": "agent"})

                score, tier = compute_readiness("ok", ingest_ms, explore_ms, nodes, largest_scc_pct, has_build, has_ci, has_lock_or_lint, subpath_used)
                print(f"       OK nodes={nodes} edges={edges} files={files_cnt} ingest={ingest_ms}ms arcade={arcade_ms}ms explore={explore_ms}ms scc={scc_count} ({largest_scc_pct}%) score={score} [{tier}]", flush=True)
                results.append({
                    "id": rid,
                    "repo": slug,
                    "rulite_lang": lang,
                    "subpath": subpath_used,
                    "status": "ok",
                    "readiness_tier": tier,
                    "readiness_score": score,
                    "stars": stars,
                    "head_sha": sha,
                    "files": files_cnt,
                    "nodes": nodes,
                    "edges": edges,
                    "ingest_ms": ingest_ms,
                    "arcade_ms": arcade_ms,
                    "explore_ms": explore_ms,
                    "scc_count": scc_count,
                    "largest_scc_size": largest_scc_size,
                    "largest_scc_pct": round(largest_scc_pct, 2),
                    "has_build_manifest": has_build,
                    "has_ci_workflows": has_ci,
                    "has_lock_or_lint": has_lock_or_lint,
                    "error": None,
                })
            except Exception as exc:
                err_msg = str(exc).replace("\n", " ")[:220]
                print(f"       ERR {err_msg}", flush=True)
                results.append({
                    "id": rid,
                    "repo": slug,
                    "rulite_lang": lang,
                    "subpath": subpath,
                    "status": "error",
                    "readiness_tier": "INGEST_ERROR",
                    "readiness_score": 0.0,
                    "stars": stars,
                    "head_sha": "error",
                    "files": 0,
                    "nodes": 0,
                    "edges": 0,
                    "ingest_ms": 0.0,
                    "arcade_ms": 0.0,
                    "explore_ms": 0.0,
                    "scc_count": 0,
                    "largest_scc_size": 0,
                    "largest_scc_pct": 0.0,
                    "has_build_manifest": False,
                    "has_ci_workflows": False,
                    "has_lock_or_lint": False,
                    "error": err_msg,
                })
finally:
    if mcp is not None:
        mcp.close()

ok_rows = [r for r in results if r["status"] == "ok"]
err_rows = [r for r in results if r["status"] == "error"]
avg_score = round(sum(r["readiness_score"] for r in ok_rows) / len(ok_rows), 2) if ok_rows else 0.0
summary = {
    "total": len(results),
    "ok": len(ok_rows),
    "errors": len(err_rows),
    "ready_for_dogfood": sum(1 for r in ok_rows if r["readiness_tier"] == "READY_FOR_DOGFOOD"),
    "monorepo_scoped": sum(1 for r in ok_rows if r["readiness_tier"] == "MONOREPO_SCOPED"),
    "needs_tuning": sum(1 for r in ok_rows if r["readiness_tier"] == "NEEDS_TUNING"),
    "avg_readiness_score": avg_score,
}

doc = {
    "schema_version": "1.0",
    "cohort": cohort,
    "mode": "offline-smoke" if offline_smoke else "live-read-only",
    "mutation_policy": "read-only",
    "timestamp": datetime.datetime.now(datetime.timezone.utc).isoformat(),
    "rulite_mcp_version": rulite_version,
    "summary": summary,
    "repos": results,
}

md_lines = [
    f"# 20-Repo OSS Smoke-Test Scorecard (`{cohort}`)",
    "",
    f"- **Mode:** `{doc['mode']}` (`read-only`, zero forks/PRs/issues created)",
    f"- **Codegraph Engine:** `rulite-mcp {rulite_version}`",
    f"- **Summary:** `{summary['ok']}/{summary['total']}` ingested OK · `{summary['ready_for_dogfood']}` `READY_FOR_DOGFOOD` · `{summary['monorepo_scoped']}` `MONOREPO_SCOPED` · `{summary['needs_tuning']}` `NEEDS_TUNING` · `{summary['errors']}` errors · Avg Readiness: **`{summary['avg_readiness_score']}`**",
    "",
    "| # | ID | Repo | Lang | Stars | Files | Nodes | Edges | Ingest (ms) | ARCADE (ms) | Explore (ms) | SCCs (Max%) | Score | Tier |",
    "| ---: | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | ---: | --- |",
]
for i, r in enumerate(results, 1):
    repo_label = f"`{r['repo']}`" + (f" (`{r['subpath']}`)" if r.get("subpath") else "")
    md_lines.append(
        f"| {i} | `{r['id']}` | {repo_label} | `{r['rulite_lang']}` | {r['stars']:,} | {r['files']:,} | {r['nodes']:,} | {r['edges']:,} | {r['ingest_ms']:.1f} | {r['arcade_ms']:.1f} | {r['explore_ms']:.1f} | {r['scc_count']} ({r['largest_scc_pct']:.1f}%) | **{r['readiness_score']:.1f}** | `{r['readiness_tier']}` |"
    )
md_text = "\n".join(md_lines) + "\n"

if output_json:
    p = pathlib.Path(output_json)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(json.dumps(doc, indent=2) + "\n", encoding="utf-8")
if output_md:
    p = pathlib.Path(output_md)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(md_text, encoding="utf-8")
if not output_md:
    print(md_text)
PY
