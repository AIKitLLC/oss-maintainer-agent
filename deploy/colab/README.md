# Google Colab G4 (RTX PRO 6000 96GB) + NInfer 3.1 Deployment & Replay Eval

This folder provides a reproducible setup for running **Qwen4-35B-A3B + DFlash2** (512K context) on a Google Colab **G4** runtime via [`google-colab-cli`](https://github.com/googlecolab/google-colab-cli) and [`Neroued/ninfer`](https://github.com/Neroued/ninfer), exposed through an encrypted FRP tunnel + Caddy HTTPS Bearer proxy to `oss-maintainer-agent`.

> **Operational Boundary**: Treat Google Colab as **burst / eval / benchmark / fine-tuning compute** (idle-timeout and session resets are expected). Because `FreeLlmProviders.fromEnv()` configures `colab-ninfer` with fast connect/read timeouts (`3s` / `15s`) at the front of `FallbackFreeLlmPort`, any Colab disconnect automatically falls back to Gemini / Vertex / OpenRouter / NVIDIA NIM / Groq with zero downtime. For 24/7 production SLAs, run NInfer on a dedicated GPU host.

## 1. Install `google-colab-cli`

```bash
uv tool install google-colab-cli
# or: pip install google-colab-cli
```

## 2. Provision a G4 Runtime & Start NInfer 3.1

```bash
# Provision a G4 (RTX PRO 6000 96GB) high-memory runtime
colab new -s osm-eval --gpu G4 --high-mem

# Upload NInfer config and FRP client template
colab upload -s osm-eval deploy/colab/ninfer_qwen4_35b_a3b.toml /content/ninfer_qwen4_35b_a3b.toml
colab upload -s osm-eval deploy/colab/frpc.toml.example /content/frpc.toml

# Build NInfer 3.1 and download Qwen4-35B-A3B + DFlash2 draft model inside Colab
colab ssh -s osm-eval -- '
  git clone https://github.com/Neroued/ninfer.git /content/ninfer
  cd /content/ninfer
  cmake --preset rtx5090-release && cmake --build build/rtx5090-release -j
  hf download neroued/Qwen4-35B-A3B-NInfer qwen4_35b_a3b.ninfer --local-dir /content/models
  hf download RadixArk/Qwen4-35B-A3B-Dflash2 --local-dir /content/models/dflash2
'
```

Start `ninfer-serve` bound to `127.0.0.1:18080` using `ninfer_qwen4_35b_a3b.toml`, and start `frpc -c /content/frpc.toml` with `FRP_SERVER_ADDR` and `FRP_AUTH_TOKEN` injected via environment variables (never committed to git).

## 3. Configure Caddy on the VPS

Copy `deploy/colab/Caddyfile.example` to your VPS, set your domain, and inject `OSM_COLAB_LLM_API_KEY` via Caddy's environment. Caddy enforces:
- HTTPS termination
- Static `Authorization: Bearer <token>` on `/v1/*`
- `403` block on `/metrics`

## 4. Wire into `oss-maintainer-agent`

Export the runtime environment variables (never commit secrets):

```bash
export OSM_COLAB_LLM_URL="https://llm.example.com/v1/chat/completions"
export OSM_COLAB_LLM_API_KEY="<your-bearer-token>"
export OSM_COLAB_LLM_MODEL="Qwen4-35B-A3B"   # optional default
```

`FreeLlmProviders.fromEnv()` will automatically place `colab-ninfer` first in the fallback chain (`colab-ninfer > google-gemini-free > google-vertex-ai > openrouter-free > nvidia-nim-free > groq-free`).

## 5. Run the Replay Defect-Detection Eval Before Promoting Prompts/Models

```bash
# Offline self-check (CI-safe, zero network calls)
python3 deploy/colab/eval_maintainer_replay.py --dry-run

# Live evaluation against Colab NInfer (scores recall on golden PR defect cases)
python3 deploy/colab/eval_maintainer_replay.py --min-recall 0.80 --json-out replay_report.json
```

When done with a burst session, tear it down cleanly:

```bash
colab stop -s osm-eval
```

## 6. Use Colab/NInfer for the ARCADE optimizer (Embabel Agent improvement loop)

`ArcadeOptimizerMain` now resolves the same `OSM_COLAB_LLM_*` variables before the Google Free
Gemini chain (`resolveArcadeOptimizerEndpoints` in `ArcadeOptimizerMain.kt`). When
`OSM_COLAB_LLM_URL` and `OSM_COLAB_LLM_API_KEY` are both set, each optimizer turn tries
Colab/NInfer (Qwen4-35B-A3B) first; a connect/read error or HTTP error falls back to the
`--models` Gemini chain. With either variable missing, behaviour is unchanged (Gemini only).

`OSM_COLAB_LLM_TIMEOUT_SEC` is a wall-clock deadline for one Colab call, including the response
body read (30-300 seconds, default 120; the connect timeout is 3 seconds). After the first
Colab error the optimizer disables Colab for the rest of that run (a circuit breaker) and
continues on Gemini, so a dead or half-dead tunnel cannot stall the 45-minute job and the
daily LLM budget is not charged twice on every later turn.

The hourly `arcade-optimizer` workflow reads the optional secrets `OSM_COLAB_LLM_URL` and
`OSM_COLAB_LLM_API_KEY` (plus optional repository variables `OSM_COLAB_LLM_MODEL` and
`OSM_COLAB_LLM_TIMEOUT_SEC`). With no secret it runs exactly as before. For a Colab burst:

```bash
gh secret set OSM_COLAB_LLM_URL -R AIKitLLC/oss-maintainer-agent --body "https://llm.example.com/v1/chat/completions"
gh secret set OSM_COLAB_LLM_API_KEY -R AIKitLLC/oss-maintainer-agent --body "<same bearer token Caddy enforces>"
gh workflow run arcade-optimizer.yml -R AIKitLLC/oss-maintainer-agent
# after the burst: remove the optional Colab secrets to return to Gemini-only
gh secret delete OSM_COLAB_LLM_URL -R AIKitLLC/oss-maintainer-agent
gh secret delete OSM_COLAB_LLM_API_KEY -R AIKitLLC/oss-maintainer-agent
```

Archived optimizer metrics keep the provider that answered (e.g. `colab-ninfer/Qwen4-35B-A3B`
vs `google-gemini-free/gemini-3.5-flash`), so the scorecard can compare both arms.
