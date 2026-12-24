#!/usr/bin/env bash
# Copyright 2026 AI Kit LLC.
# Licensed under the Apache License, Version 2.0.
# Deterministic, zero-LLM weekly stack freshness checker & checkpoint generator.
# Queries official public endpoints only (Adoptium, Maven Central, GitHub REST API, OpenRouter).
# Rejects pre-release versions (Alpha/Beta/RC/M/EA/SNAPSHOT) from latest_ga drift alerts.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

if [[ -x "/opt/homebrew/bin/python3.13" ]]; then
  PY_BIN="/opt/homebrew/bin/python3.13"
elif [[ -x "/opt/homebrew/bin/python3" ]]; then
  PY_BIN="/opt/homebrew/bin/python3"
else
  PY_BIN="python3"
fi

OUT_JSON="triage-state/latest-checkpoint.json"
OUT_ARCHIVE_DIR=""
OUT_MD=""
PREV_JSON=""
OFFLINE_FIXTURE=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --out-json) OUT_JSON="$2"; shift 2 ;;
    --out-archive-dir) OUT_ARCHIVE_DIR="$2"; shift 2 ;;
    --out-md) OUT_MD="$2"; shift 2 ;;
    --prev) PREV_JSON="$2"; shift 2 ;;
    --offline-fixture) OFFLINE_FIXTURE="$2"; shift 2 ;;
    -h|--help)
      echo "Usage: $0 [--out-json <path>] [--out-archive-dir <dir>] [--out-md <md>] [--prev <path>] [--offline-fixture <json>]"
      exit 0
      ;;
    *)
      echo "ERROR: Unknown argument '$1'" >&2
      exit 2
      ;;
  esac
done

exec "${PY_BIN}" - "${REPO_ROOT}" "${OUT_JSON}" "${OUT_ARCHIVE_DIR}" "${OUT_MD}" "${PREV_JSON}" "${OFFLINE_FIXTURE}" <<'PY'
import base64
import datetime
import json
import os
import pathlib
import re
import sys
import urllib.error
import urllib.request

repo_root, out_json, out_archive_dir, out_md, prev_json, offline_fixture = sys.argv[1:7]
root = pathlib.Path(repo_root)

PRE_RE = re.compile(r"(?i)(?:^|[-._])(alpha|beta|rc|m\d+|ea|snapshot|dev|pre)(?:\d*|$)")
VER_RE = re.compile(r"<version>([^<]+)</version>")
REL_RE = re.compile(r"<release>([^<]+)</release>")
ACTION_RE = re.compile(r"uses:\s*([^\s#@]+)@([0-9a-f]{40})(?:\s*#\s*(\S+))?")
POM_PROP_RE = re.compile(r"<(java\.version|kotlin\.version|spring-boot\.version|embabel-agent\.version)>\s*([^<\s]+)\s*</")
POM_PARENT_VER_RE = re.compile(r"<parent>.*?<version>\s*([^<\s]+)\s*</version>.*?</parent>", re.S)
PROJ_VER_RE = re.compile(r"</parent>\s*.*?<version>\s*([^<\s]+)\s*</version>", re.S)


def is_stable_ga(ver: str) -> bool:
    v = ver.strip()
    if not v or not v[0].isdigit():
        return False
    return PRE_RE.search(v) is None


def parse_ver_key(ver: str):
    parts = [int(x) for x in re.findall(r"\d+", ver)]
    return tuple(parts) if parts else (0,)


def split_ga_and_pre(versions, prefix=None):
    filtered = [v.strip() for v in versions if not prefix or v.strip().startswith(prefix)]
    ga = sorted((v for v in filtered if is_stable_ga(v)), key=parse_ver_key)
    pre = sorted((v for v in filtered if not is_stable_ga(v)), key=parse_ver_key)
    latest_ga = ga[-1] if ga else None
    pre_watch = pre[-1] if (pre and (not latest_ga or parse_ver_key(pre[-1]) > parse_ver_key(latest_ga))) else None
    return latest_ga, pre_watch


def http_get_text(url: str, timeout: int = 15, retries: int = 3) -> str:
    headers = {"User-Agent": "aikit-oss-maintainer-weekly-checkpoint/1.0"}
    token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
    if token and "api.github.com" in url:
        headers["Authorization"] = f"Bearer {token}"
        headers["Accept"] = "application/vnd.github+json"
    last_err = None
    for attempt in range(retries):
        try:
            req = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return resp.read().decode("utf-8", errors="replace")
        except Exception as exc:  # noqa: BLE001
            last_err = exc
    raise RuntimeError(f"GET failed for {url}: {last_err}")


def read_local_pom_info():
    pom_path = root / "pom.xml"
    info = {"java": "21", "kotlin": "", "spring_boot": "", "embabel_agent": ""}
    if not pom_path.is_file():
        return info
    txt = pom_path.read_text(encoding="utf-8", errors="replace")
    parent_m = POM_PARENT_VER_RE.search(txt)
    if parent_m:
        info["spring_boot"] = parent_m.group(1)
    for k, v in POM_PROP_RE.findall(txt):
        if k == "java.version":
            info["java"] = v
        elif k == "kotlin.version":
            info["kotlin"] = v
        elif k == "embabel-agent.version":
            info["embabel_agent"] = v
    return info


def read_pinned_rulite_ref():
    ref_path = root / "scripts/rulite-mcp.ref"
    if ref_path.is_file():
        return ref_path.read_text(encoding="utf-8").strip().splitlines()[0].strip()
    return ""


def scan_actions_drift():
    wf_dir = root / ".github/workflows"
    by_action = {}
    if wf_dir.is_dir():
        for wf in sorted(wf_dir.glob("*.yml")):
            txt = wf.read_text(encoding="utf-8", errors="replace")
            for action, sha, tag in ACTION_RE.findall(txt):
                by_action.setdefault(action, set()).add(f"{sha[:12]}:{tag or 'untagged'}")
    drift = []
    for action, pins in sorted(by_action.items()):
        shas = {p.split(":")[0] for p in pins}
        if len(shas) > 1:
            drift.append({"action": action, "pins": sorted(pins)})
    return drift


def fetch_live_raw():
    def maven_versions(path):
        xml = http_get_text(f"https://repo1.maven.org/maven2/{path}/maven-metadata.xml")
        return VER_RE.findall(xml)

    adoptium = json.loads(http_get_text("https://api.adoptium.net/v3/info/available_releases"))
    latest_jdk = adoptium["most_recent_feature_release"]
    lts_jdk = adoptium["most_recent_lts"]
    ea_jdk = adoptium.get("most_recent_feature_version")
    jdk_tag = ""
    try:
        assets = json.loads(http_get_text(
            f"https://api.adoptium.net/v3/assets/latest/{latest_jdk}/hotspot?architecture=x64&image_type=jdk&os=linux"
        ))
        if assets:
            jdk_tag = assets[0].get("release_name", "")
    except Exception:  # noqa: BLE001
        pass

    rul_head = json.loads(http_get_text("https://api.github.com/repos/AIKitLLC/rul-sqlite/commits/main"))
    fork_pom_b64 = json.loads(http_get_text("https://api.github.com/repos/AIKitLLC/embabel-agent/contents/pom.xml"))["content"]
    up_pom_b64 = json.loads(http_get_text("https://api.github.com/repos/embabel/embabel-agent/contents/pom.xml"))["content"]
    fork_pom = base64.b64decode(fork_pom_b64).decode("utf-8", errors="replace")
    up_pom = base64.b64decode(up_pom_b64).decode("utf-8", errors="replace")

    or_models = json.loads(http_get_text("https://openrouter.ai/api/v1/models"))["data"]
    free_tools = [
        m["id"] for m in or_models
        if (m.get("id", "").endswith(":free") or m.get("id") == "openrouter/free")
        and not m.get("id", "").startswith("~")
        and "tools" in (m.get("supported_parameters") or [])
    ]

    return {
        "adoptium": {
            "latest_ga": latest_jdk,
            "lts": lts_jdk,
            "ea_watch": ea_jdk if ea_jdk and ea_jdk > latest_jdk else None,
            "release_tag": jdk_tag,
        },
        "maven": {
            "kotlin": maven_versions("org/jetbrains/kotlin/kotlin-compiler"),
            "spring_boot": maven_versions("org/springframework/boot/spring-boot-starter-parent"),
            "jackson3": maven_versions("tools/jackson/core/jackson-databind"),
            "maven_surefire": maven_versions("org/apache/maven/plugins/maven-surefire-plugin"),
            "maven_compiler": maven_versions("org/apache/maven/plugins/maven-compiler-plugin"),
            "postgresql_jdbc": maven_versions("org/postgresql/postgresql"),
            "spotbugs_maven_plugin": maven_versions("com/github/spotbugs/spotbugs-maven-plugin"),
            "sb_contrib": maven_versions("com/mebigfatguy/sb-contrib/sb-contrib"),
        },
        "rulite": {
            "latest_sha": rul_head["sha"],
            "latest_date": rul_head["commit"]["committer"]["date"],
            "label": rul_head["commit"]["message"].splitlines()[0][:100],
        },
        "embabel": {
            "fork_version": (PROJ_VER_RE.search(fork_pom).group(1) if PROJ_VER_RE.search(fork_pom) else ""),
            "fork_build_parent": (POM_PARENT_VER_RE.search(fork_pom).group(1) if POM_PARENT_VER_RE.search(fork_pom) else ""),
            "upstream_version": (PROJ_VER_RE.search(up_pom).group(1) if PROJ_VER_RE.search(up_pom) else ""),
            "upstream_build_parent": (POM_PARENT_VER_RE.search(up_pom).group(1) if POM_PARENT_VER_RE.search(up_pom) else ""),
        },
        "openrouter_free_tools": {
            "count": len(free_tools),
            "sample_ids": free_tools[:8],
        },
    }


def build_checkpoint(raw, prev_cp):
    now = datetime.datetime.now(datetime.timezone.utc)
    iso_year, iso_week, _ = now.isocalendar()
    checkpoint_id = raw.get("checkpoint_id") or f"{iso_year}-W{iso_week:02d}"
    local_pom = read_local_pom_info()
    current_rulite = read_pinned_rulite_ref()
    actions_drift = scan_actions_drift()

    kt_ga, kt_pre = split_ga_and_pre(raw["maven"]["kotlin"])
    sb_ga, sb_pre = split_ga_and_pre(raw["maven"]["spring_boot"])
    sb_branch_prefix = ".".join(local_pom["spring_boot"].split(".")[:2]) + "." if local_pom["spring_boot"] else ""
    sb_patch, _ = split_ga_and_pre(raw["maven"]["spring_boot"], prefix=sb_branch_prefix) if sb_branch_prefix else (None, None)
    j3_ga, j3_pre = split_ga_and_pre(raw["maven"]["jackson3"])
    sf_ga, sf_pre = split_ga_and_pre(raw["maven"]["maven_surefire"])
    mc3_ga, _ = split_ga_and_pre(raw["maven"]["maven_compiler"], prefix="3.")
    _, mc_pre = split_ga_and_pre(raw["maven"]["maven_compiler"])
    pg_ga, _ = split_ga_and_pre(raw["maven"]["postgresql_jdbc"])
    spot_ga, _ = split_ga_and_pre(raw["maven"]["spotbugs_maven_plugin"])
    sbc_ga, _ = split_ga_and_pre(raw["maven"]["sb_contrib"])

    adopt = raw["adoptium"]
    ci_jdk27_verified = False
    ci_yml = root / ".github/workflows/ci.yml"
    if ci_yml.is_file() and f"java-version: '{adopt['latest_ga']}'" in ci_yml.read_text(encoding="utf-8", errors="replace"):
        ci_jdk27_verified = True

    components = {
        "jdk_latest_ga": {
            "current": int(local_pom["java"]) if local_pom["java"].isdigit() else None,
            "ci_verified": adopt["latest_ga"] if ci_jdk27_verified else None,
            "latest_ga": adopt["latest_ga"],
            "lts": adopt["lts"],
            "ea_watch": adopt.get("ea_watch"),
            "release_tag": adopt.get("release_tag", ""),
            "source": "adoptium-api",
        },
        "kotlin": {"current": local_pom["kotlin"], "latest_ga": kt_ga, "pre_watch": kt_pre, "source": "maven-central"},
        "spring_boot": {
            "current": local_pom["spring_boot"],
            "latest_ga": sb_ga,
            "branch_patch": sb_patch,
            "pre_watch": sb_pre,
            "source": "maven-central",
        },
        "jackson3": {"current": "bom", "latest_ga": j3_ga, "pre_watch": j3_pre, "source": "maven-central"},
        "maven_surefire": {"current": "bom", "latest_ga": sf_ga, "pre_watch": sf_pre, "source": "maven-central"},
        "maven_compiler_3x": {"current": "bom", "latest_ga": mc3_ga, "pre_watch": mc_pre, "source": "maven-central"},
        "postgresql_jdbc": {"current": "bom", "latest_ga": pg_ga, "source": "maven-central"},
        "spotbugs_maven_plugin": {"current": "target-repo", "latest_ga": spot_ga, "source": "maven-central"},
        "sb_contrib": {"current": "target-repo", "latest_ga": sbc_ga, "source": "maven-central"},
        "rulite_mcp": {
            "current_sha": current_rulite,
            "latest_sha": raw["rulite"]["latest_sha"],
            "latest_date": raw["rulite"]["latest_date"],
            "label": raw["rulite"]["label"],
            "source": "github-api",
        },
        "embabel_agent_upstream": {
            "fork_version": raw["embabel"]["fork_version"],
            "fork_build_parent": raw["embabel"]["fork_build_parent"],
            "upstream_version": raw["embabel"]["upstream_version"],
            "upstream_build_parent": raw["embabel"]["upstream_build_parent"],
            "source": "github-api",
        },
        "openrouter_free_tools": {
            "count": raw["openrouter_free_tools"]["count"],
            "sample_ids": raw["openrouter_free_tools"]["sample_ids"],
            "source": "openrouter-api",
        },
    }

    drift_items = []
    if components["jdk_latest_ga"]["current"] and components["jdk_latest_ga"]["current"] < adopt["latest_ga"]:
        drift_items.append({
            "component": "jdk_latest_ga",
            "key": f"jdk_latest_ga:{adopt['latest_ga']}",
            "current": str(components["jdk_latest_ga"]["current"]),
            "latest": str(adopt["latest_ga"]),
            "severity": "info" if ci_jdk27_verified else "high",
        })
    for comp_name in ("kotlin", "spring_boot"):
        cur = components[comp_name]["current"]
        lat = components[comp_name]["latest_ga"]
        if cur and lat and cur != lat:
            drift_items.append({
                "component": comp_name,
                "key": f"{comp_name}:{lat}",
                "current": cur,
                "latest": lat,
                "severity": "medium",
            })
    if current_rulite and raw["rulite"]["latest_sha"] and current_rulite != raw["rulite"]["latest_sha"]:
        drift_items.append({
            "component": "rulite_mcp",
            "key": f"rulite_mcp:{raw['rulite']['latest_sha'][:12]}",
            "current": current_rulite[:12],
            "latest": raw["rulite"]["latest_sha"][:12],
            "severity": "low",
        })
    if raw["embabel"]["fork_version"] and raw["embabel"]["upstream_version"] and raw["embabel"]["fork_version"] != raw["embabel"]["upstream_version"]:
        drift_items.append({
            "component": "embabel_agent_upstream",
            "key": f"embabel_agent_upstream:{raw['embabel']['upstream_version']}",
            "current": raw["embabel"]["fork_version"],
            "latest": raw["embabel"]["upstream_version"],
            "severity": "medium",
        })

    prev_components = (prev_cp or {}).get("components", {})
    changed_since_prev = []
    for key in ("jdk_latest_ga", "kotlin", "spring_boot", "jackson3", "maven_surefire", "maven_compiler_3x", "postgresql_jdbc"):
        prev_val = (prev_components.get(key) or {}).get("latest_ga")
        curr_val = components[key].get("latest_ga")
        if prev_cp and prev_val != curr_val:
            changed_since_prev.append({"component": key, "prev": prev_val, "latest": curr_val})
    if prev_cp:
        prev_rul = (prev_components.get("rulite_mcp") or {}).get("latest_sha")
        curr_rul = components["rulite_mcp"]["latest_sha"]
        if prev_rul != curr_rul:
            changed_since_prev.append({"component": "rulite_mcp", "prev": (prev_rul or "")[:12], "latest": curr_rul[:12]})
        prev_emb = (prev_components.get("embabel_agent_upstream") or {}).get("upstream_version")
        curr_emb = components["embabel_agent_upstream"]["upstream_version"]
        if prev_emb != curr_emb:
            changed_since_prev.append({"component": "embabel_agent_upstream", "prev": prev_emb, "latest": curr_emb})

    return {
        "schema_version": "1.0",
        "checkpoint_id": checkpoint_id,
        "checked_at_utc": raw.get("checked_at_utc") or now.strftime("%Y-%m-%dT%H:%M:%SZ"),
        "prev_checkpoint_id": (prev_cp or {}).get("checkpoint_id"),
        "components": components,
        "drift_items": drift_items,
        "changed_since_prev": changed_since_prev,
        "actions_drift": actions_drift,
    }


def render_md(cp):
    c = cp["components"]
    lines = [
        f"### Weekly Latest Stack Checkpoint — `{cp['checkpoint_id']}`",
        f"- **Checked at:** `{cp['checked_at_utc']}` · **Previous:** `{cp['prev_checkpoint_id'] or 'none'}`",
        f"- **Changed since previous:** `{len(cp['changed_since_prev'])}` · **Drift items:** `{len(cp['drift_items'])}` · **Actions pin drift:** `{len(cp['actions_drift'])}`",
        "",
        "| Component | Current | Latest GA | Pre-release Watch |",
        "|---|---|---|---|",
        f"| `jdk_latest_ga` | `{c['jdk_latest_ga']['current']}` (CI: `{c['jdk_latest_ga']['ci_verified']}`) | **`{c['jdk_latest_ga']['latest_ga']}`** (`{c['jdk_latest_ga']['release_tag']}`, LTS=`{c['jdk_latest_ga']['lts']}`) | `{c['jdk_latest_ga']['ea_watch'] or '-'}` |",
        f"| `kotlin` | `{c['kotlin']['current']}` | **`{c['kotlin']['latest_ga']}`** | `{c['kotlin']['pre_watch'] or '-'}` |",
        f"| `spring_boot` | `{c['spring_boot']['current']}` | **`{c['spring_boot']['latest_ga']}`** (branch: `{c['spring_boot']['branch_patch'] or '-'}`) | `{c['spring_boot']['pre_watch'] or '-'}` |",
        f"| `jackson3` | `{c['jackson3']['current']}` | **`{c['jackson3']['latest_ga']}`** | `{c['jackson3']['pre_watch'] or '-'}` |",
        f"| `maven_surefire` | `{c['maven_surefire']['current']}` | **`{c['maven_surefire']['latest_ga']}`** | `{c['maven_surefire']['pre_watch'] or '-'}` |",
        f"| `maven_compiler_3x` | `{c['maven_compiler_3x']['current']}` | **`{c['maven_compiler_3x']['latest_ga']}`** | `{c['maven_compiler_3x']['pre_watch'] or '-'}` |",
        f"| `postgresql_jdbc` | `{c['postgresql_jdbc']['current']}` | **`{c['postgresql_jdbc']['latest_ga']}`** | `-` |",
        f"| `rulite_mcp` | `{c['rulite_mcp']['current_sha'][:12]}` | **`{c['rulite_mcp']['latest_sha'][:12]}`** | `-` |",
        f"| `embabel_agent` | `{c['embabel_agent_upstream']['fork_version']}` | **`{c['embabel_agent_upstream']['upstream_version']}`** (parent `{c['embabel_agent_upstream']['upstream_build_parent']}`) | `-` |",
        f"| `openrouter_free_tools` | live auto | **`{c['openrouter_free_tools']['count']}`** tool-capable models | `-` |",
    ]
    if cp["changed_since_prev"]:
        lines += ["", "**New GA changes since previous checkpoint:**"]
        for ch in cp["changed_since_prev"]:
            lines.append(f"- `{ch['component']}`: `{ch['prev']}` -> **`{ch['latest']}`**")
    if cp["actions_drift"]:
        lines += ["", "**GitHub Actions SHA drift detected:**"]
        for d in cp["actions_drift"]:
            lines.append(f"- `{d['action']}`: {', '.join(f'`{p}`' for p in d['pins'])}")
    return "\n".join(lines) + "\n"


prev_cp = None
if prev_json and pathlib.Path(prev_json).is_file():
    prev_cp = json.loads(pathlib.Path(prev_json).read_text(encoding="utf-8"))

raw = json.loads(pathlib.Path(offline_fixture).read_text(encoding="utf-8")) if offline_fixture else fetch_live_raw()
cp = build_checkpoint(raw, prev_cp)

out_path = pathlib.Path(out_json)
out_path.parent.mkdir(parents=True, exist_ok=True)
out_path.write_text(json.dumps(cp, indent=2, sort_keys=False) + "\n", encoding="utf-8")

if out_archive_dir:
    arch = pathlib.Path(out_archive_dir)
    arch.mkdir(parents=True, exist_ok=True)
    (arch / f"{cp['checkpoint_id']}.json").write_text(json.dumps(cp, indent=2, sort_keys=False) + "\n", encoding="utf-8")

if out_md:
    md_path = pathlib.Path(out_md)
    md_path.parent.mkdir(parents=True, exist_ok=True)
    md_path.write_text(render_md(cp), encoding="utf-8")

print(
    f"Checkpoint {cp['checkpoint_id']}: "
    f"jdk={cp['components']['jdk_latest_ga']['latest_ga']} "
    f"kotlin={cp['components']['kotlin']['latest_ga']} "
    f"boot={cp['components']['spring_boot']['latest_ga']} "
    f"rulite={cp['components']['rulite_mcp']['latest_sha'][:8]} "
    f"drift={len(cp['drift_items'])} "
    f"changed={len(cp['changed_since_prev'])} "
    f"actions_drift={len(cp['actions_drift'])}"
)
PY
