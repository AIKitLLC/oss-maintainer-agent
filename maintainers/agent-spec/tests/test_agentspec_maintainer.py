# Copyright 2026 AI Kit LLC.
# Licensed under the Apache License, Version 2.0.
"""Tests for the `agent-spec` self-dogfooding maintainer (unittest & pytest compatible)."""

from __future__ import annotations

import os
import sys
import tempfile
import unittest
from pathlib import Path

MAINTAINER_ROOT = Path(__file__).resolve().parents[1]
SHARED_ROOT = MAINTAINER_ROOT.parent / "shared_py_codegraph_mcp"
for p in (str(SHARED_ROOT), str(MAINTAINER_ROOT)):
    if p not in sys.path:
        sys.path.insert(0, p)

from agentspec_maintainer.gates import (
    GATE_PY_TS_PARITY,
    GATE_SECURITY_BANDIT,
    GATE_SERDE,
    check_py_ts_schema_parity,
    check_security_bandit,
    check_serde_roundtrip,
)
from agentspec_maintainer.spec import (
    REQUIRED_TOOL_NAMES,
    build_maintainer_agent_spec,
    validate_agent_spec_document,
)


class TestAgentSpecMaintainer(unittest.TestCase):
    def test_maintainer_agent_spec_contract_and_serde(self) -> None:
        doc = build_maintainer_agent_spec(generation=2)
        self.assertEqual(doc["component_type"], "Agent")
        self.assertEqual(doc["llm_config"]["name"], "meta-muse-ember-1.1")
        self.assertEqual(doc["llm_config"]["model_id"], "muse-ember-1.1")
        self.assertEqual(doc["llm_config"]["url"], "https://api.meta.ai/v1")
        self.assertEqual(validate_agent_spec_document(doc), [])
        tool_names = [t["name"] for t in doc["tools"]]
        for req in REQUIRED_TOOL_NAMES:
            self.assertIn(req, tool_names)

        res = check_serde_roundtrip(generation=2)
        self.assertEqual(res["id"], GATE_SERDE)
        self.assertTrue(res["passed"], res["detail"])

    def test_py_ts_schema_parity_offline_and_with_fork_tree(self) -> None:
        offline = check_py_ts_schema_parity(None)
        self.assertEqual(offline["id"], GATE_PY_TS_PARITY)
        self.assertTrue(offline["passed"], offline["detail"])

        with tempfile.TemporaryDirectory() as td:
            froot = Path(td)
            py_dir = froot / "pyagentspec" / "src"
            ts_dir = froot / "tsagentspec" / "src"
            py_dir.mkdir(parents=True)
            ts_dir.mkdir(parents=True)
            (py_dir / "agent.py").write_text(
                "class Agent:\n    name: str\n    description: str\n", encoding="utf-8"
            )
            (ts_dir / "agent.ts").write_text(
                "export interface Agent {\n  name: string;\n  description: string;\n}\n",
                encoding="utf-8",
            )
            ok = check_py_ts_schema_parity(froot)
            self.assertTrue(ok["passed"], ok["detail"])

            (ts_dir / "agent.ts").write_text(
                "export interface Agent {\n  name: string;\n}\n", encoding="utf-8"
            )
            bad = check_py_ts_schema_parity(froot)
            self.assertFalse(bad["passed"])

    def test_security_bandit_gate_passes_self_and_blocks_unsafe_code(self) -> None:
        mcp_bin = os.path.expanduser("~/.local/bin/rulite-mcp")
        res = check_security_bandit(
            MAINTAINER_ROOT,
            mcp_bin=mcp_bin if Path(mcp_bin).is_file() else None,
        )
        self.assertEqual(res["id"], GATE_SECURITY_BANDIT)
        self.assertTrue(res["passed"], res["detail"])

        with tempfile.TemporaryDirectory() as td:
            bad_dir = Path(td)
            (bad_dir / "unsafe.py").write_text(
                "import subprocess\n"
                "def boom(x):\n"
                "    subprocess.run(x, shell=True)\n"
                "    return eval(x)\n",
                encoding="utf-8",
            )
            bad = check_security_bandit(bad_dir)
            self.assertFalse(bad["passed"])
            self.assertGreaterEqual(bad["after"], 2)


if __name__ == "__main__":
    unittest.main()
