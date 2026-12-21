# Copyright 2026 AI Kit LLC.
# Licensed under the Apache License, Version 2.0.
"""Stdlib-only OpenAI-compatible Meta Model API (Muse) client for Python dogfood maintainers."""

from __future__ import annotations

import json
import os
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from typing import Any, Mapping

DEFAULT_META_PROVIDER = "meta-model-api"
DEFAULT_META_BASE_URL = "https://api.meta.ai/v1"
DEFAULT_META_MODEL = "muse-ember-1.1"
DEFAULT_META_MODEL_CHAIN = ("muse-ember-1.1", "muse-ember-1.0")
DEFAULT_META_API_KEY_ENVS = ("META_API_KEY", "MODEL_API_KEY")
DEFAULT_META_MODELS_ENV = "OSM_META_MODELS"
DEFAULT_META_MAX_OUTPUT_TOKENS = 262_144

_LOOPBACK_HOSTS = frozenset({"localhost", "127.0.0.1", "::1"})


class MetaLlmError(RuntimeError):
    """Raised when Meta Model API configuration is invalid or all models in the chain fail."""


def _validate_base_url(raw_url: str) -> str:
    url = raw_url.strip().rstrip("/")
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme == "https" and parsed.hostname:
        return url
    if parsed.scheme == "http" and parsed.hostname in _LOOPBACK_HOSTS:
        return url
    raise MetaLlmError(
        f"Meta Model API base_url must use https:// or loopback http:// (got {raw_url!r})"
    )


def _resolve_api_key(env: Mapping[str, str]) -> tuple[str | None, str | None]:
    for key_name in DEFAULT_META_API_KEY_ENVS:
        val = env.get(key_name, "").strip()
        if val:
            return val, key_name
    return None, None


def _resolve_model_chain(env: Mapping[str, str]) -> tuple[str, ...]:
    raw = env.get(DEFAULT_META_MODELS_ENV, "").strip() or env.get("OSM_META_MODEL", "").strip()
    if not raw:
        return DEFAULT_META_MODEL_CHAIN
    models = tuple(m.strip() for m in raw.split(",") if m.strip())
    return models if models else DEFAULT_META_MODEL_CHAIN


@dataclass(frozen=True)
class MetaLlmConfig:
    """Resolved Meta Model API (Muse) runtime configuration."""

    provider: str = DEFAULT_META_PROVIDER
    base_url: str = DEFAULT_META_BASE_URL
    default_model: str = DEFAULT_META_MODEL
    model_chain: tuple[str, ...] = DEFAULT_META_MODEL_CHAIN
    api_key_envs: tuple[str, ...] = DEFAULT_META_API_KEY_ENVS
    models_env: str = DEFAULT_META_MODELS_ENV
    max_output_tokens: int = DEFAULT_META_MAX_OUTPUT_TOKENS
    omit_json_object_response_format: bool = True
    api_key_configured: bool = False
    api_key_env_used: str | None = None

    def to_summary(self) -> dict[str, Any]:
        """Return a non-secret configuration summary safe for logs and JSON receipts."""
        return {
            "provider": self.provider,
            "base_url": self.base_url,
            "default_model": self.default_model,
            "model_chain": list(self.model_chain),
            "api_key_envs": list(self.api_key_envs),
            "models_env": self.models_env,
            "max_output_tokens": self.max_output_tokens,
            "omit_json_object_response_format": self.omit_json_object_response_format,
            "api_key_configured": self.api_key_configured,
            "api_key_env_used": self.api_key_env_used,
        }


@dataclass(frozen=True)
class MetaCompletionResult:
    """Completion response from the first succeeding model in the Meta Muse chain."""

    model: str
    content: str
    attempts: int


def resolve_meta_llm_config(env: Mapping[str, str] | None = None) -> MetaLlmConfig:
    """Resolve Meta Model API config from `env` (default `os.environ`) without exposing secrets."""
    source = os.environ if env is None else env
    raw_base = source.get("OSM_META_BASE_URL", "").strip() or DEFAULT_META_BASE_URL
    base_url = _validate_base_url(raw_base)
    model_chain = _resolve_model_chain(source)
    api_key, key_env = _resolve_api_key(source)
    return MetaLlmConfig(
        provider=DEFAULT_META_PROVIDER,
        base_url=base_url,
        default_model=model_chain[0],
        model_chain=model_chain,
        api_key_envs=DEFAULT_META_API_KEY_ENVS,
        models_env=DEFAULT_META_MODELS_ENV,
        max_output_tokens=DEFAULT_META_MAX_OUTPUT_TOKENS,
        omit_json_object_response_format=True,
        api_key_configured=api_key is not None,
        api_key_env_used=key_env,
    )


def build_chat_completion_payload(
    *,
    model: str,
    messages: list[dict[str, str]],
    max_output_tokens: int = DEFAULT_META_MAX_OUTPUT_TOKENS,
    temperature: float | None = None,
) -> dict[str, Any]:
    """Build Meta Model API OpenAI-compatible payload (strictly omits `response_format`)."""
    payload: dict[str, Any] = {
        "model": model,
        "messages": messages,
        "max_tokens": int(max_output_tokens),
    }
    if temperature is not None:
        payload["temperature"] = float(temperature)
    return payload


class MetaMuseLlmClient:
    """Zero-dependency Meta Model API (`muse-ember-1.1`) client with model-chain fallback."""

    def __init__(
        self,
        *,
        env: Mapping[str, str] | None = None,
        timeout_sec: float = 60.0,
    ) -> None:
        self._env = dict(os.environ if env is None else env)
        self.config = resolve_meta_llm_config(self._env)
        self.timeout_sec = max(1.0, float(timeout_sec))

    def chat_completion(
        self,
        messages: list[dict[str, str]],
        *,
        temperature: float | None = None,
    ) -> MetaCompletionResult:
        """POST `<base_url>/chat/completions`, falling back across `config.model_chain`."""
        api_key, _ = _resolve_api_key(self._env)
        if not api_key:
            raise MetaLlmError(
                "Missing Meta Model API key; set META_API_KEY or MODEL_API_KEY."
            )

        endpoint = f"{self.config.base_url}/chat/completions"
        errors: list[str] = []
        for idx, model in enumerate(self.config.model_chain, start=1):
            payload = build_chat_completion_payload(
                model=model,
                messages=messages,
                max_output_tokens=self.config.max_output_tokens,
                temperature=temperature,
            )
            body = json.dumps(payload).encode("utf-8")
            req = urllib.request.Request(
                endpoint,
                data=body,
                method="POST",
                headers={
                    "Authorization": f"Bearer {api_key}",
                    "Content-Type": "application/json",
                },
            )
            try:
                with urllib.request.urlopen(req, timeout=self.timeout_sec) as resp:
                    raw = resp.read().decode("utf-8")
                parsed = json.loads(raw)
                choices = parsed.get("choices") or []
                if not choices or not isinstance(choices[0], dict):
                    raise MetaLlmError(f"Empty choices returned by model {model!r}")
                msg = choices[0].get("message") or {}
                content = str(msg.get("content", ""))
                return MetaCompletionResult(model=model, content=content, attempts=idx)
            except urllib.error.HTTPError as exc:
                errors.append(f"{model}: HTTP {exc.code}")
            except (urllib.error.URLError, TimeoutError, json.JSONDecodeError, MetaLlmError) as exc:
                errors.append(f"{model}: {type(exc).__name__}: {exc}")

        raise MetaLlmError("All Meta Muse models failed: " + "; ".join(errors))
