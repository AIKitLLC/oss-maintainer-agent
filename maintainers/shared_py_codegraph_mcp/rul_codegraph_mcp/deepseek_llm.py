# Copyright 2026 AI Kit LLC.
# Licensed under the Apache License, Version 2.0.
"""Stdlib-only OpenAI-compatible DeepSeek Flash API client for Python dogfood maintainers."""

from __future__ import annotations

import json
import os
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from typing import Any, Mapping

DEFAULT_DEEPSEEK_PROVIDER = "deepseek"
DEFAULT_DEEPSEEK_BASE_URL = "https://api.deepseek.com/v1"
DEFAULT_DEEPSEEK_MODEL = "deepseek-flash"
DEFAULT_DEEPSEEK_MODEL_CHAIN = ("deepseek-flash",)
DEFAULT_DEEPSEEK_API_KEY_ENVS = ("DEEPSEEK_API_KEY",)
DEFAULT_DEEPSEEK_MODELS_ENV = "OSM_DEEPSEEK_MODELS"
DEFAULT_DEEPSEEK_MAX_OUTPUT_TOKENS = 262_144

_LOOPBACK_HOSTS = frozenset({"localhost", "127.0.0.1", "::1"})


class DeepSeekLlmError(RuntimeError):
    """Raised when DeepSeek Flash API configuration is invalid or all models in the chain fail."""


def _validate_base_url(raw_url: str) -> str:
    url = raw_url.strip().rstrip("/")
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme == "https" and parsed.hostname:
        return url
    if parsed.scheme == "http" and parsed.hostname in _LOOPBACK_HOSTS:
        return url
    raise DeepSeekLlmError(
        f"DeepSeek Flash API base_url must use https:// or loopback http:// (got {raw_url!r})"
    )


def _resolve_api_key(env: Mapping[str, str]) -> tuple[str | None, str | None]:
    for key_name in DEFAULT_DEEPSEEK_API_KEY_ENVS:
        val = env.get(key_name, "").strip()
        if val:
            return val, key_name
    return None, None


def _resolve_model_chain(env: Mapping[str, str]) -> tuple[str, ...]:
    raw = env.get(DEFAULT_DEEPSEEK_MODELS_ENV, "").strip() or env.get("OSM_DEEPSEEK_MODEL", "").strip()
    if not raw:
        return DEFAULT_DEEPSEEK_MODEL_CHAIN
    models = tuple(m.strip() for m in raw.split(",") if m.strip())
    return models if models else DEFAULT_DEEPSEEK_MODEL_CHAIN


@dataclass(frozen=True)
class DeepSeekLlmConfig:
    """Resolved DeepSeek Flash API runtime configuration."""

    provider: str = DEFAULT_DEEPSEEK_PROVIDER
    base_url: str = DEFAULT_DEEPSEEK_BASE_URL
    default_model: str = DEFAULT_DEEPSEEK_MODEL
    model_chain: tuple[str, ...] = DEFAULT_DEEPSEEK_MODEL_CHAIN
    api_key_envs: tuple[str, ...] = DEFAULT_DEEPSEEK_API_KEY_ENVS
    models_env: str = DEFAULT_DEEPSEEK_MODELS_ENV
    max_output_tokens: int = DEFAULT_DEEPSEEK_MAX_OUTPUT_TOKENS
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
class DeepSeekCompletionResult:
    """Completion response from the first succeeding model in the DeepSeek Flash chain."""

    model: str
    content: str
    attempts: int


def resolve_deepseek_llm_config(env: Mapping[str, str] | None = None) -> DeepSeekLlmConfig:
    """Resolve DeepSeek Flash API config from `env` (default `os.environ`) without exposing secrets."""
    source = os.environ if env is None else env
    raw_base = source.get("OSM_DEEPSEEK_BASE_URL", "").strip() or DEFAULT_DEEPSEEK_BASE_URL
    base_url = _validate_base_url(raw_base)
    model_chain = _resolve_model_chain(source)
    api_key, key_env = _resolve_api_key(source)
    return DeepSeekLlmConfig(
        provider=DEFAULT_DEEPSEEK_PROVIDER,
        base_url=base_url,
        default_model=model_chain[0],
        model_chain=model_chain,
        api_key_envs=DEFAULT_DEEPSEEK_API_KEY_ENVS,
        models_env=DEFAULT_DEEPSEEK_MODELS_ENV,
        max_output_tokens=DEFAULT_DEEPSEEK_MAX_OUTPUT_TOKENS,
        omit_json_object_response_format=True,
        api_key_configured=api_key is not None,
        api_key_env_used=key_env,
    )


def build_chat_completion_payload(
    *,
    model: str,
    messages: list[dict[str, str]],
    max_output_tokens: int = DEFAULT_DEEPSEEK_MAX_OUTPUT_TOKENS,
    temperature: float | None = None,
) -> dict[str, Any]:
    """Build DeepSeek Flash API OpenAI-compatible payload (strictly omits `response_format`)."""
    payload: dict[str, Any] = {
        "model": model,
        "messages": messages,
        "max_tokens": int(max_output_tokens),
    }
    if temperature is not None:
        payload["temperature"] = float(temperature)
    return payload


class DeepSeekFlashLlmClient:
    """Zero-dependency DeepSeek Flash API (`deepseek-flash`) client with model-chain fallback."""

    def __init__(
        self,
        *,
        env: Mapping[str, str] | None = None,
        timeout_sec: float = 60.0,
    ) -> None:
        self._env = dict(os.environ if env is None else env)
        self.config = resolve_deepseek_llm_config(self._env)
        self.timeout_sec = max(1.0, float(timeout_sec))

    def chat_completion(
        self,
        messages: list[dict[str, str]],
        *,
        temperature: float | None = None,
    ) -> DeepSeekCompletionResult:
        """POST `<base_url>/chat/completions`, falling back across `config.model_chain`."""
        api_key, _ = _resolve_api_key(self._env)
        if not api_key:
            raise DeepSeekLlmError(
                "Missing DeepSeek Flash API key; set DEEPSEEK_API_KEY."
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
                    raise DeepSeekLlmError(f"Empty choices returned by model {model!r}")
                msg = choices[0].get("message") or {}
                content = str(msg.get("content", ""))
                return DeepSeekCompletionResult(model=model, content=content, attempts=idx)
            except urllib.error.HTTPError as exc:
                errors.append(f"{model}: HTTP {exc.code}")
            except (urllib.error.URLError, TimeoutError, json.JSONDecodeError, DeepSeekLlmError) as exc:
                errors.append(f"{model}: {type(exc).__name__}: {exc}")

        raise DeepSeekLlmError("All DeepSeek Flash models failed: " + "; ".join(errors))
