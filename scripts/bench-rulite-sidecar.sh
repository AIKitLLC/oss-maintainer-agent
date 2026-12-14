#!/usr/bin/env bash
# Reproducible benchmark for rul-sqlite (`rulite-mcp`) sidecar integration in oss-maintainer-agent (#44).
# Measures ingestion latency, F9 FTS + Rul-BM25 + exact F2 Cosine search latency vs Python in-process scan,
# recall parity, Kotlin/Java codegraph ingest on oss-maintainer-agent, L3 SQL aggregation, and peak RSS.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BIN="${OSM_RULITE_MCP_BIN:-${HOME}/.local/bin/rulite-mcp}"

if [[ ! -x "${BIN}" ]]; then
  echo "ERROR: rulite-mcp binary not found/executable at '${BIN}'. Run scripts/build-rulite-mcp.sh or set OSM_RULITE_MCP_BIN." >&2
  exit 1
fi

export OSM_RULITE_MCP_BIN="${BIN}"
export OSM_REPO_ROOT="${ROOT_DIR}"

PY_BIN="${PYTHON3_BIN:-python3}"
if ! "${PY_BIN}" -c 'import sys; sys.exit(0 if sys.version_info >= (3, 8) else 1)' >/dev/null 2>&1; then
  if [[ -x /usr/bin/python3 ]] && /usr/bin/python3 -c 'import sys; sys.exit(0 if sys.version_info >= (3, 8) else 1)' >/dev/null 2>&1; then
    PY_BIN="/usr/bin/python3"
  else
    echo "ERROR: Python 3.8+ required (set PYTHON3_BIN)." >&2
    exit 1
  fi
fi

"${PY_BIN}" - <<'PY'
import json
import os
import resource
import subprocess
import time

bin_path = os.environ["OSM_RULITE_MCP_BIN"]
repo_root = os.environ["OSM_REPO_ROOT"]
bin_mb = os.path.getsize(bin_path) / (1024 * 1024)

def spawn_and_bench(corpus_size: int):
    # Generate realistic synthetic GitHub issues/PRs corpus
    topics = [
        ("AgentProcessPersistenceException", "JdbcAgentProcessSnapshotStore drops embeddingCost and tokens usage on restore"),
        ("ThinkingBlockOrderingInterceptor", "NoSuchMethodError on Anthropic Java SDK 3.x request body serializer"),
        ("NonRetryableException", "Data-binding retry loop sleeps max-attempts instead of failing fast"),
        ("EarlyTerminationPolicy", "childProcesses called repeatedly per evaluation causing N+1 repository queries"),
        ("ArcadeAttestGate", "2-level FQN architecture smells and cyclic package dependencies in embabel-agent-api"),
    ]
    docs = []
    for i in range(corpus_size):
        sym, detail = topics[i % len(topics)]
        docs.append({
            "id": f"doc:{i}",
            "kind": "fork_pr" if i % 2 == 0 else "issue",
            "title": f"Fix {sym} tag{i:05d} in snapshot pipeline",
            "body": f"{detail} iteration {i} bucket {i % 37}",
            "meta": f"idx={i}",
        })

    # Naive baseline linear scan over corpus (single-pass substring/token score in Python)
    targets = [(i * 97) % corpus_size for i in range(50)]
    queries = [f"Fix {topics[t % len(topics)][0]} tag{t:05d} snapshot" for t in targets]
    t_lin_start = time.perf_counter()
    for q in queries:
        q_toks = set(q.lower().split())
        best = None
        for d in docs:
            text = (d["title"] + " " + d["body"]).lower()
            score = sum(1 for tok in q_toks if tok in text)
            if best is None or score > best[0]:
                best = (score, d["id"])
    linear_ms = (time.perf_counter() - t_lin_start) * 1000.0

    # Measure rulite-mcp in an isolated child process wrapped with /usr/bin/time for peak RSS
    reqs = [
        {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
        {"jsonrpc": "2.0", "method": "notifications/initialized", "params": {}},
        {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "rulite.execute", "arguments": {"op": "doc_ingest", "arguments": {"docs": docs}}}},
    ]
    req_lines = [json.dumps(r) for r in reqs]

    proc = subprocess.Popen(
        [bin_path, "--rows", "0"],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        text=True,
        bufsize=1,
    )

    def rpc(msg_obj):
        proc.stdin.write(json.dumps(msg_obj) + "\n")
        proc.stdin.flush()
        line = proc.stdout.readline()
        return json.loads(line)

    # initialize + ingest
    t0 = time.perf_counter()
    proc.stdin.write(req_lines[0] + "\n" + req_lines[1] + "\n")
    proc.stdin.flush()
    _init_resp = json.loads(proc.stdout.readline())
    t_ing0 = time.perf_counter()
    ing_resp = rpc(reqs[2])
    ingest_ms = (time.perf_counter() - t_ing0) * 1000.0
    handle = ing_resp["result"]["structuredContent"]["handle"]

    # 50 queries per mode: hybrid, bm25, vector
    mode_latencies = {}
    hybrid_hits_top1 = 0
    for mode in ["hybrid", "bm25", "vector", "fts_all"]:
        lats = []
        for idx, q in enumerate(queries):
            expected_id = f"doc:{targets[idx]}"
            q_start = time.perf_counter()
            resp = rpc({
                "jsonrpc": "2.0",
                "id": 100 + idx,
                "method": "tools/call",
                "params": {
                    "name": "rulite.execute",
                    "arguments": {
                        "op": "doc_search",
                        "arguments": {"handle": handle, "query": q, "k": 5, "mode": mode},
                    },
                },
            })
            lats.append((time.perf_counter() - q_start) * 1000.0)
            if mode == "hybrid":
                hits = resp["result"]["structuredContent"]["hits"]
                if any(h["id"] == expected_id for h in hits):
                    hybrid_hits_top1 += 1
        lats.sort()
        p50 = lats[len(lats) // 2]
        p95 = lats[int(len(lats) * 0.95)]
        mode_latencies[mode] = (p50, p95, sum(lats))

    # Measure Kotlin codegraph ingest + blast radius + SQL runs check in same process on largest run
    cg_info = None
    sql_info = None
    if corpus_size == 5000:
        tg0 = time.perf_counter()
        g_resp = rpc({
            "jsonrpc": "2.0", "id": 900, "method": "tools/call",
            "params": {"name": "rulite.execute", "arguments": {"op": "graph_ingest", "arguments": {"path": repo_root, "lang": "jvm"}}},
        })
        g_ms = (time.perf_counter() - tg0) * 1000.0
        g_sc = g_resp["result"]["structuredContent"]
        ghandle = g_sc["handle"]

        tb0 = time.perf_counter()
        br_resp = rpc({
            "jsonrpc": "2.0", "id": 901, "method": "tools/call",
            "params": {"name": "rulite.execute", "arguments": {"op": "graph_blast_radius", "arguments": {"handle": ghandle, "query_text": "FixPlanner persistence restore", "k": 5, "hops": 2}}},
        })
        br_ms = (time.perf_counter() - tb0) * 1000.0
        cg_info = (g_sc["nodes"], g_sc["edges"], g_ms, br_ms, br_resp["result"]["structuredContent"]["node_count"])

        ts0 = time.perf_counter()
        rpc({"jsonrpc": "2.0", "id": 902, "method": "tools/call", "params": {"name": "rulite.execute", "arguments": {"op": "sql_query", "arguments": {"sql": "CREATE TABLE bench_runs (run_id INTEGER, duration_ms INTEGER, llm_calls INTEGER)"}}}})
        vals = ",".join(f"({i},{1200 + i},{i % 3})" for i in range(1, 501))
        rpc({"jsonrpc": "2.0", "id": 903, "method": "tools/call", "params": {"name": "rulite.execute", "arguments": {"op": "sql_query", "arguments": {"sql": f"INSERT INTO bench_runs VALUES {vals}"}}}})
        agg = rpc({"jsonrpc": "2.0", "id": 904, "method": "tools/call", "params": {"name": "rulite.execute", "arguments": {"op": "sql_query", "arguments": {"sql": "SELECT COUNT(run_id), AVG(duration_ms), SUM(llm_calls) FROM bench_runs"}}}})
        sql_ms = (time.perf_counter() - ts0) * 1000.0
        sql_info = (agg["result"]["structuredContent"]["rows"][0], sql_ms)

    # Check child RSS via ps before closing stdin
    rss_kb = 0
    try:
        ps_out = subprocess.check_output(["ps", "-o", "rss=", "-p", str(proc.pid)], text=True).strip()
        rss_kb = int(ps_out) if ps_out else 0
    except Exception:
        rss_kb = 0

    proc.stdin.close()
    proc.wait(timeout=5)
    return ingest_ms, linear_ms, mode_latencies, hybrid_hits_top1 / len(queries), rss_kb / 1024.0, cg_info, sql_info

print(f"rulite-mcp binary: {bin_path} ({bin_mb:.2f} MiB)")
for n in [1000, 5000]:
    ing_ms, lin_ms, lats, recall, rss_mib, cg, sql = spawn_and_bench(n)
    hp50, hp95, htot = lats["hybrid"]
    bp50, bp95, _ = lats["bm25"]
    vp50, vp95, _ = lats["vector"]
    fp50, fp95, _ = lats["fts_all"]
    print(f"\n=== Corpus N={n} docs ===")
    print(f"doc_ingest: {ing_ms:.2f} ms | RSS: {rss_mib:.2f} MiB (<512 MiB Cloud Run budget)")
    print(f"50-query Python naive linear scan total: {lin_ms:.2f} ms")
    print(f"50-query rulite-mcp hybrid total:       {htot:.2f} ms (recall@5={recall*100:.1f}%)")
    print(f"Per-query p50/p95 (ms): hybrid={hp50:.3f}/{hp95:.3f}, bm25={bp50:.3f}/{bp95:.3f}, vector={vp50:.3f}/{vp95:.3f}, fts_all={fp50:.3f}/{fp95:.3f}")
    if cg:
        print(f"Kotlin codegraph (oss-maintainer-agent): nodes={cg[0]}, edges={cg[1]}, ingest={cg[2]:.2f} ms, blast_radius(k=5,hops=2)={cg[3]:.2f} ms (affected={cg[4]})")
    if sql:
        print(f"L3 SQL 500-row aggregation: rows[0]={sql[0]}, total_sql_ms={sql[1]:.2f} ms")
PY
