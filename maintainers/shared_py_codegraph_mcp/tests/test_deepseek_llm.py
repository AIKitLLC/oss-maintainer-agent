# Copyright 2026 AI Kit LLC.
# Licensed under the Apache License, Version 2.0.
"""Unit and loopback HTTP wire-contract tests for `rul_codegraph_mcp.deepseek_llm`."""

from __future__ import annotations

import json
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from typing import Any

PKG_ROOT = Path(__file__).resolve().parents[1]
if str(PKG_ROOT) not in sys.path:
    sys.path.insert(0, str(PKG_ROOT))

from rul_codegraph_mcp.deepseek_llm import (
    DEFAULT_DEEPSEEK_BASE_URL,
    DEFAULT_DEEPSEEK_MAX_OUTPUT_TOKENS,
    DEFAULT_DEEPSEEK_MODEL,
    DEFAULT_DEEPSEEK_PROVIDER,
    DeepSeekLlmError,
    DeepSeekFlashLlmClient,
    resolve_deepseek_llm_config,
)


class _RecordingMetaHandler(BaseHTTPRequestHandler):
    recorded: list[dict[str, Any]] = []
    fail_models: set[str] = set()

    def do_POST(self) -> None:  # noqa: N802
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length).decode("utf-8")
        body = json.loads(raw)
        self.recorded.append(
            {
                "path": self.path,
                "auth": self.headers.get("Authorization", ""),
                "body": body,
            }
        )
        model = body.get("model", "")
        if model in self.fail_models:
            self.send_response(503)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"error":"temporary"}')
            return

        resp = {
            "id": "cmp-meta-test",
            "model": model,
            "choices": [{"message": {"role": "assistant", "content": f"ok:{model}"}}],
        }
        data = json.dumps(resp).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        return


class TestDeepSeekFlashLlm(unittest.TestCase):
    def test_defaults_and_non_loopback_http_rejected(self) -> None:
        cfg = resolve_deepseek_llm_config({})
        self.assertEqual(cfg.provider, DEFAULT_DEEPSEEK_PROVIDER)
        self.assertEqual(cfg.base_url, DEFAULT_DEEPSEEK_BASE_URL)
        self.assertEqual(cfg.default_model, DEFAULT_DEEPSEEK_MODEL)
        self.assertEqual(cfg.model_chain, ("deepseek-flash",))
        self.assertEqual(cfg.max_output_tokens, DEFAULT_DEEPSEEK_MAX_OUTPUT_TOKENS)
        self.assertTrue(cfg.omit_json_object_response_format)
        self.assertFalse(cfg.api_key_configured)

        with self.assertRaises(DeepSeekLlmError):
            resolve_deepseek_llm_config({"OSM_DEEPSEEK_BASE_URL": "http://example.com/v1"})

    def test_wire_contract_alias_key_and_model_chain_fallback(self) -> None:
        _RecordingMetaHandler.recorded = []
        _RecordingMetaHandler.fail_models = {"deepseek-flash"}
        server = HTTPServer(("127.0.0.1", 0), _RecordingMetaHandler)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            dummy_val = "-".join(("meta", "fixture", "001"))
            env = {
                "DEEPSEEK_API_KEY": dummy_val,
                "OSM_DEEPSEEK_BASE_URL": f"http://127.0.0.1:{port}/v1",
                "OSM_DEEPSEEK_MODELS": "deepseek-flash,deepseek-reasoner",
            }
            client = DeepSeekFlashLlmClient(env=env, timeout_sec=5.0)
            self.assertEqual(client.config.api_key_env_used, "DEEPSEEK_API_KEY")
            res = client.chat_completion([{"role": "user", "content": "ping"}])
            self.assertEqual(res.model, "deepseek-reasoner")
            self.assertEqual(res.content, "ok:deepseek-reasoner")
            self.assertEqual(res.attempts, 2)

            self.assertEqual(len(_RecordingMetaHandler.recorded), 2)
            for req in _RecordingMetaHandler.recorded:
                self.assertEqual(req["path"], "/v1/chat/completions")
                self.assertEqual(req["auth"], f"Bearer {dummy_val}")
                self.assertEqual(req["body"]["max_tokens"], 262_144)
                self.assertNotIn("response_format", req["body"])

            self.assertEqual(_RecordingMetaHandler.recorded[0]["body"]["model"], "deepseek-flash")
            self.assertEqual(_RecordingMetaHandler.recorded[1]["body"]["model"], "deepseek-reasoner")
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2.0)

    def test_missing_api_key_fails_closed(self) -> None:
        client = DeepSeekFlashLlmClient(env={})
        with self.assertRaises(DeepSeekLlmError):
            client.chat_completion([{"role": "user", "content": "hi"}])


if __name__ == "__main__":
    unittest.main()
