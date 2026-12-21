#!/usr/bin/env bash
# Copyright 2026 AI Kit LLC. Apache-2.0.
# Zero-tunnel, ToS-compliant ephemeral Google Colab GPU batch runner for the
# Embabel ARCADE optimizer + custom RUL Inference Kit LLM.
#
# Architecture:
# - ZERO tunnels / proxies / public ports (100% Colab ToS compliant).
# - Runs custom LLM server strictly on 127.0.0.1:18080 inside the Colab VM.
# - Runs ArcadeOptimizerMain inside Colab; only outbound HTTPS calls to GitHub.
# - Uses `colab run --gpu T4` (ephemeral VM automatically terminated on exit).
# - Coordinates with parallel GitHub Actions lanes via the `arcade-claim` Issue layer.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

RUL_KIT_DIR="${RUL_INFERENCE_KIT_DIR:-}"
TARGET_REPO="${OSM_TARGET_REPO:-AIKitLLC/embabel-agent}"
COLAB_GPU="${COLAB_GPU:-T4}"
COLAB_AUTH="${COLAB_AUTH:-adc}"
MAX_TURNS="${OSM_OPTIMIZE_MAX_TURNS:-20}"
MAX_TASKS="${OSM_OPTIMIZE_MAX_TASKS:-1}"
MODEL_ID="${OSM_RUL_INFERENCE_MODEL:-Qwen/Qwen2.5-Coder-3B-Instruct}"
MAX_INPUT_TOKENS="${RUL_MAX_INPUT_TOKENS:-6144}"
MAX_NEW_TOKENS="${RUL_MAX_NEW_TOKENS:-1536}"
OPEN_PR="${OSM_OPTIMIZE_OPEN_PR:-true}"
DRY_RUN="${DRY_RUN:-0}"

for cmd in colab gh git; do
  if ! command -v "${cmd}" >/dev/null 2>&1; then
    echo "ERROR: required command '${cmd}' not found on PATH" >&2
    exit 1
  fi
done

CLAIMED_IDS="$(bash "${SCRIPT_DIR}/arcade-claim.sh" list || true)"
echo "[colab-batch] Active arcade-claim task IDs: ${CLAIMED_IDS:-<none>}"

if [[ "${DRY_RUN}" == "1" ]]; then
  echo "[colab-batch] DRY_RUN=1 verified: colab CLI ok, issue-claim layer ok, zero tunnel configured."
  exit 0
fi

SESSION="rul-batch-$(date -u +%Y%m%d%H%M)"
TMP_DIR="$(mktemp -d /tmp/osm-colab-batch.XXXXXX)"
cleanup() {
  rm -rf "${TMP_DIR}"
  colab --auth="${COLAB_AUTH}" stop -s "${SESSION}" </dev/null >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "[colab-batch] Provisioning ephemeral Colab GPU (${COLAB_GPU}) session '${SESSION}'..."
colab --auth="${COLAB_AUTH}" new -s "${SESSION}" --gpu "${COLAB_GPU}" </dev/null

if [[ -n "${RUL_KIT_DIR}" && -d "${RUL_KIT_DIR}/.git" ]]; then
  echo "[colab-batch] Archiving local rul-inference-kit (${RUL_KIT_DIR})..."
  git -C "${RUL_KIT_DIR}" archive --format=tar.gz -o "${TMP_DIR}/rul-kit.tar.gz" HEAD
  colab --auth="${COLAB_AUTH}" upload -s "${SESSION}" "${TMP_DIR}/rul-kit.tar.gz" /content/rul-kit.tar.gz </dev/null
fi

GH_TOKEN_VAL="${OSM_GITHUB_FORK_PR_TOKEN:-$(gh auth token 2>/dev/null || true)}"
if [[ -z "${GH_TOKEN_VAL}" && "${OPEN_PR}" == "true" ]]; then
  echo "ERROR: No GitHub token available (run 'gh auth login' or set OSM_GITHUB_FORK_PR_TOKEN)." >&2
  exit 1
fi

cat > "${TMP_DIR}/run_in_colab.py" <<'PY'
import os, secrets, subprocess, sys, threading, time, urllib.request

def run(cmd, cwd=None, env=None):
    print(f"[colab-vm] $ {cmd}", flush=True)
    p = subprocess.Popen(
        cmd,
        shell=True,
        cwd=cwd,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )
    assert p.stdout is not None
    for line in p.stdout:
        print(line, end="", flush=True)
    rc = p.wait()
    if rc != 0:
        raise SystemExit(rc)

env = os.environ.copy()
local_key = "rul_local_" + secrets.token_urlsafe(24)
env["RUL_API_KEY"] = local_key
env["OSM_COLAB_LLM_URL"] = "http://127.0.0.1:18080/v1/chat/completions"
env["OSM_COLAB_LLM_API_KEY"] = local_key
env["OSM_COLAB_LLM_MODEL"] = env.get("RUL_MODEL_ID", "Qwen/Qwen2.5-Coder-3B-Instruct")
env["OSM_COLAB_LLM_TIMEOUT_SEC"] = "240"

# 1. Install JDK 21 + Maven + Python deps (local only, ZERO tunnels)
run("apt-get -qq update && apt-get -qq install -y openjdk-21-jdk-headless maven >/dev/null", env=env)
run("pip install -q --upgrade fastapi uvicorn accelerate transformers huggingface_hub uv", env=env)

# 2. Optional: build & install rul_mlx_adapter if archive was uploaded
if os.path.exists("/content/rul-kit.tar.gz"):
    cargo_bin = os.path.expanduser("~/.cargo/bin")
    if not os.path.exists(os.path.join(cargo_bin, "rustc")):
        run("curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y --profile minimal", env=env)
    env["PATH"] = f"{cargo_bin}:{env.get('PATH', '')}"
    run("pip install -q maturin patchelf", env=env)
    os.makedirs("/content/rul-inference-kit", exist_ok=True)
    run("tar -xzf /content/rul-kit.tar.gz -C /content/rul-inference-kit", env=env)
    run("rm -rf /tmp/wheels && maturin build --release --interpreter python3 -o /tmp/wheels && pip install -q --no-deps --force-reinstall /tmp/wheels/rul_mlx_adapter-*.whl",
        cwd="/content/rul-inference-kit/crates/adapter-mlx", env=env)

# 3. Start localhost-only OpenAI server (127.0.0.1:18080 — zero public ports)
server_code = r'''
import gc, os, threading, time, traceback, uuid
os.environ.setdefault("PYTORCH_CUDA_ALLOC_CONF", "expandable_segments:True")
import torch, uvicorn
from fastapi import FastAPI, Header, HTTPException, Request
from transformers import AutoModelForCausalLM, AutoTokenizer

API_KEY = os.environ["RUL_API_KEY"]
MODEL_ID = os.environ["OSM_COLAB_LLM_MODEL"]
MAX_INPUT_TOKENS = int(os.environ.get("RUL_MAX_INPUT_TOKENS", "6144"))
MAX_NEW_TOKENS = int(os.environ.get("RUL_MAX_NEW_TOKENS", "1536"))
has_cuda = torch.cuda.is_available()
dtype = torch.bfloat16 if (has_cuda and torch.cuda.is_bf16_supported()) else (torch.float16 if has_cuda else torch.float32)
tok = AutoTokenizer.from_pretrained(MODEL_ID)
mod = AutoModelForCausalLM.from_pretrained(MODEL_ID, torch_dtype=dtype, device_map="auto" if has_cuda else None)
mod.eval()
lock = threading.Lock()
app = FastAPI()

def _flatten_content(c):
    if isinstance(c, str):
        return c
    if isinstance(c, list):
        out = []
        for item in c:
            if isinstance(item, dict) and "text" in item:
                out.append(str(item["text"]))
            else:
                out.append(str(item))
        return "\n".join(out)
    return "" if c is None else str(c)

@app.get("/health")
def health():
    return {"status": "ok", "model": MODEL_ID}

@app.post("/v1/chat/completions")
async def chat(request: Request, authorization: str | None = Header(default=None)):
    if authorization != f"Bearer {API_KEY}":
        raise HTTPException(status_code=401, detail="Unauthorized")
    try:
        req = await request.json()
        raw_msgs = req.get("messages") or []
        msgs = [{"role": str(m.get("role", "user")), "content": _flatten_content(m.get("content"))} for m in raw_msgs]
        prompt = tok.apply_chat_template(msgs, tokenize=False, add_generation_prompt=True)
        resp_fmt = req.get("response_format")
        prime_json = isinstance(resp_fmt, dict) and resp_fmt.get("type") == "json_object"
        if prime_json:
            prompt = prompt + "{"
        with lock:
            inp = None
            out = None
            try:
                full_ids = tok.encode(prompt, add_special_tokens=False)
                if len(full_ids) > MAX_INPUT_TOKENS:
                    sep_ids = tok.encode("\n...[earlier history omitted]...\n", add_special_tokens=False)
                    head_len = min(2048, MAX_INPUT_TOKENS // 3)
                    tail_len = max(1, MAX_INPUT_TOKENS - head_len - len(sep_ids))
                    kept_ids = full_ids[:head_len] + sep_ids + full_ids[-tail_len:]
                else:
                    kept_ids = full_ids
                input_ids = torch.tensor([kept_ids], dtype=torch.long)
                attention_mask = torch.ones_like(input_ids)
                inp = {"input_ids": input_ids, "attention_mask": attention_mask}
                if has_cuda:
                    inp = {k: v.to(mod.device) for k, v in inp.items()}
                pt = int(inp["input_ids"].shape[1])
                temp = float(req.get("temperature") or 0.2)
                max_new = max(64, min(int(req.get("max_tokens") or MAX_NEW_TOKENS), MAX_NEW_TOKENS))
                kw = {"max_new_tokens": max_new, "pad_token_id": tok.eos_token_id}
                if temp > 0.05:
                    kw.update({"do_sample": True, "temperature": temp, "top_p": 0.95})
                else:
                    kw["do_sample"] = False
                with torch.inference_mode():
                    out = mod.generate(**inp, **kw)
                new_ids = out[0][pt:]
                text = tok.decode(new_ids, skip_special_tokens=True)
                if prime_json and not text.lstrip().startswith("{"):
                    text = "{" + text
                completion_tokens = int(new_ids.shape[0])
            finally:
                del inp, out
                if has_cuda:
                    gc.collect()
                    torch.cuda.empty_cache()
        return {
            "id": f"chatcmpl-{uuid.uuid4().hex[:12]}",
            "object": "chat.completion",
            "created": int(time.time()),
            "model": req.get("model") or MODEL_ID,
            "choices": [{"index": 0, "message": {"role": "assistant", "content": text}, "finish_reason": "stop"}],
            "usage": {"prompt_tokens": pt, "completion_tokens": completion_tokens, "total_tokens": pt + completion_tokens},
        }
    except HTTPException:
        raise
    except Exception as exc:
        traceback.print_exc()
        raise HTTPException(status_code=500, detail=f"{type(exc).__name__}: {exc}")

uvicorn.run(app, host="127.0.0.1", port=18080, log_level="warning")
'''
open("/content/local_rul_server.py", "w").write(server_code)
srv_log = open("/content/local_rul_server.log", "w")
srv = subprocess.Popen([sys.executable, "/content/local_rul_server.py"], stdout=srv_log, stderr=subprocess.STDOUT, env=env)

for _ in range(180):
    time.sleep(2)
    try:
        with urllib.request.urlopen("http://127.0.0.1:18080/health", timeout=2) as r:
            if r.status == 200:
                print("[colab-vm] Localhost inference server READY:", r.read().decode(), flush=True)
                break
    except Exception:
        pass
else:
    print(open("/content/local_rul_server.log").read()[-2000:], flush=True)
    raise SystemExit(1)

# 4. Clone oss-maintainer-agent + target fork, build with public Maven Central, run optimizer
run("rm -rf /content/osm /content/target-repo", env=env)
run("git clone --depth 1 -q https://github.com/AIKitLLC/oss-maintainer-agent.git /content/osm", env=env)
run(f"git clone --depth 50 -q https://github.com/{env['OSM_TARGET_REPO']}.git /content/target-repo", env=env)
run("mkdir -p ~/.m2 && cp /content/osm/.mvn/public-maven-settings.xml ~/.m2/settings.xml", env=env)
run("bash /content/osm/scripts/install-fork-embabel.sh", env={
    **env,
    "EMBABEL_FORK_DIR": "/content/target-repo",
    "EMBABEL_FORK_MODULES": "ALL",
})
run("mvn -B -ntp -DskipTests package dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory=target/libs", cwd="/content/osm", env=env)

exclude_arg = f"--exclude-task-ids={env['OSM_EXCLUDE_TASK_IDS']}" if env.get("OSM_EXCLUDE_TASK_IDS") else ""
open_pr_arg = "--open-pr" if env.get("OSM_OPEN_PR", "true").lower() == "true" else ""
try:
    run(
        f"APP_JAR=$(find target -maxdepth 1 -type f -name 'oss-maintainer-agent-*.jar' | head -n 1) && "
        f"java -Xmx2g -cp \"${{APP_JAR}}:target/libs/*\" net.aikit.ossmaintainer.harness.ArcadeOptimizerMain "
        f"--target-dir=/content/target-repo --target-repo={env['OSM_TARGET_REPO']} "
        f"--instructions=instructions/arcade-optimizer/v2.md --max-turns={env['OSM_MAX_TURNS']} "
        f"--max-tasks={env['OSM_MAX_TASKS']} --rulite=off {open_pr_arg} {exclude_arg}",
        cwd="/content/osm",
        env=env,
    )
finally:
    srv.terminate()
    srv_log.flush()
    try:
        tail = open("/content/local_rul_server.log").read()[-2500:].strip()
        if tail:
            print("[colab-vm] local_rul_server.log tail:\n" + tail, flush=True)
    except Exception:
        pass
PY

echo "[colab-batch] Executing zero-tunnel batch inside Colab '${SESSION}'..."
colab --auth="${COLAB_AUTH}" exec --timeout 4800 -s "${SESSION}" \
  --env "RUL_MODEL_ID=${MODEL_ID}" \
  --env "RUL_MAX_INPUT_TOKENS=${MAX_INPUT_TOKENS}" \
  --env "RUL_MAX_NEW_TOKENS=${MAX_NEW_TOKENS}" \
  --env "OSM_TARGET_REPO=${TARGET_REPO}" \
  --env "OSM_MAX_TURNS=${MAX_TURNS}" \
  --env "OSM_MAX_TASKS=${MAX_TASKS}" \
  --env "OSM_OPEN_PR=${OPEN_PR}" \
  --env "OSM_EXCLUDE_TASK_IDS=${CLAIMED_IDS}" \
  --env "OSM_GITHUB_FORK_PR_TOKEN=${GH_TOKEN_VAL}" \
  -f "${TMP_DIR}/run_in_colab.py" </dev/null

echo "[colab-batch] Batch complete; trap will automatically stop Colab VM '${SESSION}'."
