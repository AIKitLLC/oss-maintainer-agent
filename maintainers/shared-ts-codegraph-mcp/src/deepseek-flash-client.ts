/*
 * Copyright 2026 AI Kit LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

export const DEEPSEEK_PROVIDER_NAME = "deepseek";
export const META_DEFAULT_BASE_URL = "https://api.deepseek.com/v1";
export const DEEPSEEK_DEFAULT_MODEL = "deepseek-flash";
export const DEEPSEEK_DEFAULT_MODEL_CHAIN = ["deepseek-flash"] as const;
export const DEEPSEEK_API_KEY_ENVS = ["DEEPSEEK_API_KEY"] as const;
export const DEEPSEEK_MODELS_ENV = "OSM_DEEPSEEK_MODELS";
export const DEEPSEEK_MAX_OUTPUT_TOKENS = 262_144;

export interface DeepSeekFlashConfig {
  provider: string;
  baseUrl: string;
  defaultModel: string;
  modelChain: string[];
  apiKey: string | null;
  keyEnvSource: "DEEPSEEK_API_KEY" | null;
  maxOutputTokens: number;
  omitJsonObjectResponseFormat: true;
}

export interface DeepSeekFlashReadiness {
  provider: string;
  base_url: string;
  default_model: string;
  model_chain: string[];
  api_key_envs: string[];
  key_configured: boolean;
  key_env_source: "DEEPSEEK_API_KEY" | null;
  max_output_tokens: number;
  omit_json_object_response_format: true;
}

export interface MetaCompletionRequest {
  system: string;
  user: string;
  maxTokens?: number;
  temperature?: number;
}

export interface MetaCompletionResponse {
  model: string;
  text: string;
  status: number;
  attempts: number;
}

export class DeepSeekFlashError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "DeepSeekFlashError";
  }
}

function nonBlank(env: NodeJS.ProcessEnv, name: string): string | null {
  const val = env[name];
  if (typeof val !== "string") return null;
  const trimmed = val.trim();
  return trimmed.length > 0 ? trimmed : null;
}

export function isAllowedMetaBaseUrl(rawUrl: string): boolean {
  let parsed: URL;
  try {
    parsed = new URL(rawUrl);
  } catch {
    return false;
  }
  if (parsed.protocol === "https:") {
    return true;
  }
  if (parsed.protocol === "http:") {
    return (
      parsed.hostname === "127.0.0.1" ||
      parsed.hostname === "localhost" ||
      parsed.hostname === "[::1]" ||
      parsed.hostname === "::1"
    );
  }
  return false;
}

export function resolveDeepSeekFlashConfig(
  env: NodeJS.ProcessEnv = process.env,
  overrides?: { baseUrl?: string; modelChain?: string[]; apiKey?: string },
): DeepSeekFlashConfig {
  const rawBaseUrl = (
    overrides?.baseUrl ??
    nonBlank(env, "OSM_DEEPSEEK_BASE_URL") ??
    META_DEFAULT_BASE_URL
  ).replace(/\/+$/, "");

  if (!isAllowedMetaBaseUrl(rawBaseUrl)) {
    throw new DeepSeekFlashError(
      `Disallowed DeepSeek Flash API base URL '${rawBaseUrl}': must use https:// or loopback http://`,
    );
  }

  let keyEnvSource: DeepSeekFlashConfig["keyEnvSource"] = null;
  let apiKey: string | null = null;
  if (overrides?.apiKey && overrides.apiKey.trim().length > 0) {
    apiKey = overrides.apiKey.trim();
    keyEnvSource = "DEEPSEEK_API_KEY";
  } else {
    const primary = nonBlank(env, "DEEPSEEK_API_KEY");
    const alias = nonBlank(env, "DEEPSEEK_API_KEY");
    if (primary) {
      apiKey = primary;
      keyEnvSource = "DEEPSEEK_API_KEY";
    } else if (alias) {
      apiKey = alias;
      keyEnvSource = "DEEPSEEK_API_KEY";
    }
  }

  const modelsRaw =
    nonBlank(env, DEEPSEEK_MODELS_ENV) ?? nonBlank(env, "OSM_DEEPSEEK_MODEL") ?? "";
  const parsedChain = overrides?.modelChain
    ? overrides.modelChain.map((m) => m.trim()).filter(Boolean)
    : modelsRaw.length > 0
      ? modelsRaw
          .split(",")
          .map((m) => m.trim())
          .filter(Boolean)
      : [...DEEPSEEK_DEFAULT_MODEL_CHAIN];
  const modelChain =
    parsedChain.length > 0 ? parsedChain : [DEEPSEEK_DEFAULT_MODEL];

  return {
    provider: DEEPSEEK_PROVIDER_NAME,
    baseUrl: rawBaseUrl,
    defaultModel: modelChain[0],
    modelChain,
    apiKey,
    keyEnvSource,
    maxOutputTokens: DEEPSEEK_MAX_OUTPUT_TOKENS,
    omitJsonObjectResponseFormat: true,
  };
}

export function summarizeDeepSeekFlashReadiness(
  env: NodeJS.ProcessEnv = process.env,
): DeepSeekFlashReadiness {
  const cfg = resolveDeepSeekFlashConfig(env);
  return {
    provider: cfg.provider,
    base_url: cfg.baseUrl,
    default_model: cfg.defaultModel,
    model_chain: [...cfg.modelChain],
    api_key_envs: [...DEEPSEEK_API_KEY_ENVS],
    key_configured: cfg.apiKey !== null,
    key_env_source: cfg.keyEnvSource,
    max_output_tokens: cfg.maxOutputTokens,
    omit_json_object_response_format: true,
  };
}

/**
 * OpenAI-compatible DeepSeek Flash API client (`deepseek-flash` default on `https://api.deepseek.com/v1`).
 *
 * Wire contract (aligned with `DeepSeekFlashProviderTest.kt`):
 * - `POST <baseUrl>/chat/completions`
 * - `Authorization: Bearer <DEEPSEEK_API_KEY>`
 * - `max_tokens: 262144` (256K ceiling)
 * - Strictly OMITS `response_format` (`json_object` unsupported on Meta Chat Completions)
 */
export class DeepSeekFlashClient {
  private readonly config: DeepSeekFlashConfig;
  private readonly timeoutMs: number;

  constructor(config: DeepSeekFlashConfig, options?: { timeoutMs?: number }) {
    this.config = config;
    this.timeoutMs = Math.max(500, options?.timeoutMs ?? 60_000);
  }

  static fromEnv(
    env: NodeJS.ProcessEnv = process.env,
    overrides?: { baseUrl?: string; modelChain?: string[]; apiKey?: string },
    options?: { timeoutMs?: number },
  ): DeepSeekFlashClient {
    return new DeepSeekFlashClient(resolveDeepSeekFlashConfig(env, overrides), options);
  }

  getReadiness(): DeepSeekFlashReadiness {
    return {
      provider: this.config.provider,
      base_url: this.config.baseUrl,
      default_model: this.config.defaultModel,
      model_chain: [...this.config.modelChain],
      api_key_envs: [...DEEPSEEK_API_KEY_ENVS],
      key_configured: this.config.apiKey !== null,
      key_env_source: this.config.keyEnvSource,
      max_output_tokens: this.config.maxOutputTokens,
      omit_json_object_response_format: true,
    };
  }

  async complete(req: MetaCompletionRequest): Promise<MetaCompletionResponse> {
    if (!this.config.apiKey) {
      throw new DeepSeekFlashError(
        "DeepSeek Flash API key missing (configure DEEPSEEK_API_KEY)",
      );
    }
    const endpoint = `${this.config.baseUrl}/chat/completions`;
    const errors: string[] = [];
    let attempts = 0;

    for (const model of this.config.modelChain) {
      attempts += 1;
      const body: Record<string, unknown> = {
        model,
        messages: [
          { role: "system", content: req.system },
          { role: "user", content: req.user },
        ],
        max_tokens: req.maxTokens ?? this.config.maxOutputTokens,
      };
      if (typeof req.temperature === "number") {
        body.temperature = req.temperature;
      }
      // Deliberately omit `response_format` per DeepSeek Flash API contract.

      try {
        const res = await fetch(endpoint, {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            Authorization: `Bearer ${this.config.apiKey}`,
          },
          body: JSON.stringify(body),
          signal: AbortSignal.timeout(this.timeoutMs),
        });
        if (!res.ok) {
          errors.push(`${model}: HTTP ${res.status}`);
          continue;
        }
        const json = (await res.json()) as {
          choices?: Array<{ message?: { content?: string } }>;
        };
        const content = json.choices?.[0]?.message?.content;
        if (typeof content !== "string") {
          errors.push(`${model}: empty message content`);
          continue;
        }
        return {
          model,
          text: content,
          status: res.status,
          attempts,
        };
      } catch (err) {
        const msg = err instanceof Error ? err.message : String(err);
        errors.push(`${model}: ${msg.slice(0, 120)}`);
      }
    }

    throw new DeepSeekFlashError(
      `DeepSeek Flash API chain exhausted (${this.config.modelChain.join(", ")}): ${errors.join("; ")}`,
    );
  }
}
