# LLM Strategy (DeepSeek Flash API `deepseek-flash` Default + Free Fallbacks)

Date: 2026-12-20.

## 1. Why an LLM is needed at CP2

Measured on the 50 most recent open issues of `embabel/embabel-agent` on 2026-12-05:

- **32 / 50 (64%)** have **zero labels**.
- Only **5 / 50 (10%)** match `UpstreamTriageRules.LABEL_ALLOWLIST` (`bug`, `good first issue`, `help wanted`, `documentation`, `test`).
- Without semantic classification, 90% of real upstream issues (including clear bugs like `NoSuchMethodError` or swallowed exceptions) fall to `WorkKind.OTHER`.

Because `oss-maintainer-agent` only processes **public Apache-2.0 issues and public code** (never private customer data, never secrets, and `Redactor` strips token-like strings before prompts or logs), the **DeepSeek Flash API (`deepseek-flash`)** serves as the unified primary default across triage, review, optimizer, and all 7 polyglot dogfooding maintainers, with permanent free-tier providers as ordered fallbacks.

## 2. Primary Default: DeepSeek Flash API (`deepseek-flash`)

- **Endpoint**: `https://api.deepseek.com/v1/chat/completions` (OpenAI-compatible; override via `OSM_DEEPSEEK_BASE_URL`).
- **Credentials**: `DEEPSEEK_API_KEY`.
- **Model chain**: `deepseek-flash` default (`OSM_DEEPSEEK_MODELS` comma-separated chain, e.g. `deepseek-flash`).
- **Wire contract**: Sends `max_tokens: 262144` (256K safe output cap; the DeepSeek endpoint accepts up to 393,216) and **strictly omits `response_format: json_object`** to avoid DeepSeek's U+0020 whitespace rewrite on non-JSON prompts; all callers rely on the prompt's raw-JSON contract.
- **SSOT**: Declared in [`registry.yaml`](../registry.yaml) (`llm_provider`) and all 7 `maintainers/<project>/maintainer.yaml` configs; wired into Kotlin (`FreeLlmProviders.DEFAULT_ORDER` / `LlmProviderEndpoint.DeepSeekApi`), JVM (`DeepSeekFlashLlmClient.java`), TypeScript (`deepseek-flash-client.ts`), and Python (`deepseek_llm.py`).
- When `DEEPSEEK_API_KEY` is unset, `FallbackFreeLlmPort` proceeds cleanly to the free-tier fallbacks below (or pure deterministic $0 rules when no keys are configured).

## 3. Google Cloud Free Strategy ($0 fallback, Vertex AI credits ready)

> **Important Google Cloud billing policy note (effective 2026-11-16):**
> New Google Cloud $300 Welcome Free Trial credits created or upgraded on or after 2026-11-16 **cannot** be used for Vertex AI / Gemini API usage. Always verify billing linkage before assuming welcome credits cover LLM calls.

### Path A ($0 guaranteed): Google Gemini API Free Tier

- Endpoint: `https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent`
- Credentials: `GOOGLE_API_KEY` (or `GEMINI_API_KEY`) sent in the `x-goog-api-key` HTTP header (never in query strings).
- **Hard $0 guarantee:** create the API key on a GCP project with **no Cloud Billing account linked** and only `generativelanguage.googleapis.com` enabled. Google enforces free-tier limits (~10–15 RPM, ~250k TPM, ~250–500 RPD depending on model) with zero risk of charges.
- Recommended free-tier models: `gemini-3.5-flash-lite` (default for triage), `gemma-4-31b-it` (open-weight fallback), `gemini-3.8-flash` (heavier fix-plan reasoning).

### Path B (When valid GCP credits or Vertex AI Express Mode are active): Vertex AI

- Endpoint: `https://{location}-aiplatform.googleapis.com/v1/projects/{projectId}/locations/{location}/publishers/google/models/{model}:generateContent` (or `https://aiplatform.googleapis.com/v1/...` for `location=global`).
- Credentials: `GOOGLE_PROJECT_ID`, `GOOGLE_LOCATION` (default `us-central1`), and `GOOGLE_VERTEX_ACCESS_TOKEN` (Bearer token from ADC / Workload Identity).
- Zero code changes needed to switch between providers; control provider priority via `OSM_LLM_PROVIDERS`.

### $0/month Scheduled Execution on Google Cloud

- **Cloud Run Jobs (Always Free):** 180,000 vCPU-seconds + 360,000 GiB-seconds/month. A daily 2-minute triage run on 1 vCPU uses ~3,600 vCPU-seconds/month (**~2%** of the monthly free allowance).
- **Cloud Scheduler (Always Free):** 3 free jobs/month; 1 daily cron job triggers the triage run.
- With the `repo#number@updatedAt` local/mounted cache (`--cache=...`), daily incremental triage consumes **~1–5 LLM requests/day** (< 2% of Gemini Free Tier RPD).

## 4. Multi-Provider Fallback Matrix

All providers below are wired into `FreeLlmProviders.fromEnv(...)` behind `GuardedLlmPort` (`OutboundGate(OutboundKind.LLM)` + `DailyBudgetGuard`). If a provider hits HTTP 429 or fails transiently, `FallbackFreeLlmPort` moves to the next configured provider; if none succeed or no keys are set, triage falls back cleanly to deterministic $0 rules.

| Priority | Provider (`OSM_LLM_PROVIDERS`) | Env Vars | Default Model | Quota / Cost Notes | Contract / Enforcement |
|---:|---|---|---|---|---|
| 1 | `deepseek` (DeepSeek Flash API) | `DEEPSEEK_API_KEY`, optional `OSM_DEEPSEEK_MODELS`, `OSM_DEEPSEEK_BASE_URL` | `deepseek-flash` | Primary unified default across all 7 polyglot maintainers (Primary unified default: `DeepSeek-V4.1-Flash-1214`, 1M context, max_tokens `1..393216`, safe cap `262144`) | `max_tokens: 262144`, **omits `response_format: json_object`** |
| 2 | `gemini` (Google AI Studio) | `GOOGLE_API_KEY` or `GEMINI_API_KEY`, optional `OSM_GEMINI_MODEL` | `gemini-3.5-flash-lite` | Permanent free tier, no card; ~10–15 RPM, ~250k TPM, ~250–500 RPD per unbilled project | Use unbilled GCP project |
| 3 | `vertex` (Google Cloud Vertex AI) | `GOOGLE_PROJECT_ID`, `GOOGLE_LOCATION`, `GOOGLE_VERTEX_ACCESS_TOKEN`, optional `OSM_VERTEX_MODEL` | `gemini-3.5-flash-lite` | Uses existing eligible GCP credits / Vertex AI Express Mode (90-day trial) | Hard `DailyBudgetGuard` cap |
| 4 | `openrouter` (OpenRouter Free) | `OPENROUTER_API_KEY`, optional `OSM_OPENROUTER_MODEL` | `openrouter/free` | Permanent free tier: 20 RPM, 50 RPD (< $10 lifetime top-up) or 1,000 RPD (>= $10 lifetime top-up) | **Code rejects any model not equal to `openrouter/free` or ending in `:free`** |
| 5 | `nvidia` (NVIDIA NIM) | `NVIDIA_API_KEY`, optional `OSM_NVIDIA_MODEL` | `meta/llama-3.3-70b-instruct` | Free developer account (no card), 1,000 free inference credits, ~40 RPM | OpenAI-compatible `integrate.api.nvidia.com/v1` |
| 6 | `groq` (Groq Free) | `GROQ_API_KEY`, optional `OSM_GROQ_MODEL` | `llama-3.3-70b-versatile` | Permanent free tier (no card): ~30 RPM, ~1,000 RPD, strict TPM (~8k–12k TPM) | Good for short JSON triage prompts |

*(Note: Cerebras currently offers a 30-day $5 promo requiring a payment method rather than a permanent free tier, so it is intentionally omitted from default free fallbacks.)*

## 4. Safety & Prompt-Injection Invariants

1. **Zero tools on `FreeLlmPort`:** `LlmCompletionRequest` carries only text prompts (`systemPrompt`, `userPrompt`); no tool declarations exist.
2. **Untrusted data isolation (`docs/DESIGN.md §5.5`):** Issue titles (capped at 300 chars) and bodies (capped at 4,000 chars) are redacted via `Redactor` and enclosed in `<untrusted_github_issue_data>` tags.
3. **Deterministic guardrails stay authoritative:**
   - `SKIP_LABELS` (`vulnerability`, `design`, `waiting-for-triage`) and all PRs are never sent to the LLM.
   - Issues already matching `LABEL_ALLOWLIST` skip the LLM ($0).
   - Deterministic `injectionSuspected` detection still runs on every issue, demotes ×0.5, and flags `HUMAN REVIEW REQUIRED`.
4. **Shared rate cap + daily ceiling:** Every LLM call passes `OutboundGate(OutboundKind.LLM)` (shared 20/min cap, hard max 30/min, kill-switch checked first) AND `DailyBudgetGuard` (default 50 calls/UTC day, hard max 300).
5. **Secret redaction:** `Redactor` strips GitHub tokens, `Authorization` headers, `x-goog-api-key`, `?key=` query params, `AIza...`, `nvapi-...`, `sk-or-v1-...`, `gsk_...`, and `sk-...`.
