# Copyright 2026 AI Kit LLC.
# Licensed under the Apache License, Version 2.0.
"""Unit and protocol tests for `rul_codegraph_mcp`."""

from __future__ import annotations

import json
import os
import stat
import sys
import tempfile
import unittest
from pathlib import Path

PKG_ROOT = Path(__file__).resolve().parents[1]
if str(PKG_ROOT) not in sys.path:
    sys.path.insert(0, str(PKG_ROOT))

from rul_codegraph_mcp.ast_graph import analyze_python_tree, detect_runtime_cycles
from rul_codegraph_mcp.client import (
    RuliteMcpClient,
    run_codegraph_session,
    scrub_environment,
)
from rul_codegraph_mcp.self_rebuild import run_rebuild_and_rerun


def _write_fake_mcp_server(target: Path) -> Path:
    script = """#!/usr/bin/env python3
import json
import os
import sys

if "--version" in sys.argv:
    print("rulite-mcp 0.2.0+fake0000")
    sys.exit(0)

for k in list(os.environ):
    if any(tok in k.upper() for tok in ("TOKEN", "SECRET", "PASSWORD", "API_KEY")):
        sys.stderr.write(f"LEAKED:{k}\\n")
        sys.exit(2)

for line in sys.stdin:
    line = line.strip()
    if not line:
        continue
    msg = json.loads(line)
    if msg.get("method") == "notifications/initialized":
        continue
    rid = msg.get("id")
    method = msg.get("method")
    if method == "initialize":
        resp = {"jsonrpc": "2.0", "id": rid, "result": {"protocolVersion": "2024-11-05"}}
    elif method == "tools/call":
        params = msg["params"]
        name = params["name"]
        args = params.get("arguments", {})
        if name == "rulite.search":
            sc = {"tools": [{"op": "graph_ingest"}]}
        elif name == "rulite.execute":
            op = args.get("op")
            if op == "describe":
                sc = {"ops": ["doc_ingest", "doc_search", "sql_query", "graph_ingest"]}
            elif op == "doc_ingest":
                sc = {"handle": "doc_h1", "docs": len(args["arguments"]["docs"])}
            elif op == "doc_search":
                sc = {"hits": [{"id": "py:a", "score": 1.0}]}
            elif op == "sql_query":
                sc = {"rows": [[1]]}
            elif op == "graph_ingest":
                sc = {"handle": "g_h1", "nodes": 4, "edges": 2}
            elif op == "graph_blast_radius":
                sc = {"node_count": 2, "seeds": [{"id": 1, "name": "a", "path": "a.py"}]}
            elif op == "graph_lookup":
                sc = {"nodes": [{"id": 1, "name": "a", "path": "a.py"}]}
            else:
                sc = {"ok": True}
        else:
            sc = {}
        resp = {"jsonrpc": "2.0", "id": rid, "result": {"structuredContent": sc}}
    else:
        resp = {"jsonrpc": "2.0", "id": rid, "result": {}}
    sys.stdout.write(json.dumps(resp) + "\\n")
    sys.stdout.flush()
"""
    target.write_text(script, encoding="utf-8")
    target.chmod(target.stat().st_mode | stat.S_IXUSR)
    return target


class TestAstGraph(unittest.TestCase):
    def test_distinguishes_type_checking_from_runtime_cycles(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            pkg = root / "pkg"
            pkg.mkdir()
            (pkg / "__init__.py").write_text("", encoding="utf-8")
            (pkg / "alpha.py").write_text(
                "from typing import TYPE_CHECKING\n"
                "from pkg import beta\n"
                "if TYPE_CHECKING:\n"
                "    from pkg import gamma\n"
                "class Alpha:\n"
                "    pass\n",
                encoding="utf-8",
            )
            (pkg / "beta.py").write_text(
                "from typing import TYPE_CHECKING\n"
                "if TYPE_CHECKING:\n"
                "    from pkg import alpha\n"
                "def run_beta():\n"
                "    return 1\n",
                encoding="utf-8",
            )
            (pkg / "gamma.py").write_text(
                "from pkg import alpha\n",
                encoding="utf-8",
            )
            graph = analyze_python_tree(root)
            self.assertEqual(graph.runtime_cycles(), [])
            self.assertIn(("pkg.alpha", "pkg.beta"), graph.runtime_edges)
            self.assertIn(("pkg.alpha", "pkg.gamma"), graph.type_checking_edges)
            self.assertIn(("pkg.beta", "pkg.alpha"), graph.type_checking_edges)

    def test_detects_real_runtime_cycle(self) -> None:
        cycles = detect_runtime_cycles([("a", "b"), ("b", "c"), ("c", "a"), ("d", "e")])
        self.assertEqual(cycles, [["a", "b", "c"]])


class TestClientAndRebuild(unittest.TestCase):
    def test_scrub_environment_removes_secrets(self) -> None:
        cleaned = scrub_environment(
            {
                "PATH": "/usr/bin",
                "GITHUB_TOKEN": "ghp_secret",
                "OPENAI_API_KEY": "sk-secret",
                "DB_PASSWORD": "pw",
                "APP_SECRET": "shh",
                "HOME": "/home/test",
            }
        )
        self.assertEqual(set(cleaned.keys()), {"PATH", "HOME"})

    def test_client_jsonrpc_and_receipt(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            fake_bin = _write_fake_mcp_server(root / "rulite-mcp")
            src = root / "src"
            src.mkdir()
            (src / "mod_a.py").write_text("class ModA:\n    pass\n", encoding="utf-8")
            (src / "mod_b.py").write_text(
                "import mod_a\ndef helper():\n    return 2\n", encoding="utf-8"
            )
            receipt_path = root / "codegraph-receipt.json"

            prev_tok = os.environ.get("FAKE_SECRET_TOKEN")
            os.environ["FAKE_SECRET_TOKEN"] = "do-not-leak"
            try:
                receipt = run_codegraph_session(
                    project="demo-py",
                    source_root=src,
                    binary_path=fake_bin,
                    seed_queries=["ModA"],
                    lookup_symbols=["mod_a"],
                    receipt_out=receipt_path,
                )
            finally:
                if prev_tok is None:
                    os.environ.pop("FAKE_SECRET_TOKEN", None)
                else:
                    os.environ["FAKE_SECRET_TOKEN"] = prev_tok

            self.assertTrue(receipt["passed"])
            self.assertEqual(receipt["ingest_mode"], "native-python-graph")
            self.assertEqual(receipt["language"], "python")
            self.assertGreaterEqual(receipt["codegraph_calls"], 2)
            allowed = {
                "schema_version",
                "project",
                "language",
                "mcp_binary_version",
                "ingested_nodes",
                "ingested_edges",
                "codegraph_calls",
                "blast_radius_calls",
                "lookup_calls",
                "max_affected_nodes",
                "hub_fanout_delta",
                "passed",
                "timestamp",
                "ingest_mode",
                "notes",
            }
            self.assertTrue(set(receipt.keys()).issubset(allowed))
            self.assertTrue(receipt_path.is_file())
            loaded = json.loads(receipt_path.read_text(encoding="utf-8"))
            self.assertEqual(loaded["project"], "demo-py")

            with RuliteMcpClient(fake_bin) as client:
                self.assertTrue(client.is_alive())
                self.assertIn("ops", client.describe())
            self.assertFalse(client.is_alive())

    def test_self_rebuild_generation_and_rollback(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            src = root / "pkg"
            src.mkdir()
            (src / "mod.py").write_text("V = 1\n", encoding="utf-8")
            manifest = root / "runtime-manifest.json"

            r1 = run_rebuild_and_rerun(
                project="demo",
                runtime_name="demo-rt",
                manifest_path=manifest,
                fork_dir=None,
                watched_paths=["."],
                fallback_source_root=src,
                build_fn=None,
                rerun_fn=lambda gen: (True, f"gen {gen} green"),
            )
            self.assertTrue(r1.rebuilt)
            self.assertEqual(r1.generation_before, 0)
            self.assertEqual(r1.generation_after, 1)
            self.assertEqual(r1.status, "ready")

            (src / "mod.py").write_text("V = 2\n", encoding="utf-8")
            r2 = run_rebuild_and_rerun(
                project="demo",
                runtime_name="demo-rt",
                manifest_path=manifest,
                fork_dir=None,
                watched_paths=["."],
                fallback_source_root=src,
                build_fn=None,
                rerun_fn=lambda gen: (False, f"gen {gen} failed gate"),
                rollback_on_gate_failure=True,
            )
            self.assertTrue(r2.rolled_back)
            self.assertEqual(r2.status, "rolled-back")
            self.assertEqual(r2.generation_after, 1)


if __name__ == "__main__":
    unittest.main()
