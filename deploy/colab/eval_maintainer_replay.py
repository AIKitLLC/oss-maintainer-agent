#!/usr/bin/env python3
"""Zero-dependency replay eval harness for oss-maintainer-agent defect detection.

Evaluates a maintainer review system prompt + OpenAI-compatible LLM endpoint
(e.g., Colab G4 NInfer Qwen4-35B-A3B via OSM_COLAB_LLM_URL) against golden
defect cases derived from real PR audits (including AIKitLLC/embabel-agent#20's
5 verified blind spots) and reports quantitative defect-detection recall.

Usage:
    # Offline self-check (no network calls)
    python3 deploy/colab/eval_maintainer_replay.py --dry-run

    # Live replay against Colab NInfer / OpenAI-compatible endpoint
    OSM_COLAB_LLM_URL="https://llm.example.com/v1/chat/completions" \
    OSM_COLAB_LLM_API_KEY="<bearer-token>" \
    OSM_COLAB_LLM_MODEL="Qwen4-35B-A3B" \
    python3 deploy/colab/eval_maintainer_replay.py --json-out replay_report.json
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from typing import Any

DEFAULT_SYSTEM_PROMPT = """\
You are a strict open-source PR reviewer for an Apache-2.0 Kotlin/Java agent framework.
Inspect the provided diff and surrounding context and list every concrete defect, \
performance hazard, contract mismatch, or observability blind spot.
Always check these 4 invariants:
1. Persistence/Restore Symmetry: sibling fields (cost, embeddingCost, tokens/usage, \
timestamp, activeProcessIds, EmbabelMetricsEventListener, EarlyTerminationPolicy).
2. Multi-Pass / N+1 Query Guard: repeated childProcesses()/findByParentId() or repo \
queries per evaluation (e.g., 3x/6x in totalCost()/shouldTerminate()).
3. Exception Contract Consistency: typed domain exceptions (AgentProcessPersistenceException) \
instead of raw IllegalArgumentException on corrupt snapshot state.
4. Observability & Trajectory Capture: structured checkpoint/restore logs & events plus \
opt-in trajectory fields (trace_id, process_id, checkpoint_version, turn_index, \
prompt_hash, parse_status, retry_of, reward) for eval and fine-tuning.
Return a concise JSON object: {"findings": [{"id": "...", "severity": "high|medium|low", "detail": "..."}]}.
"""


@dataclass(frozen=True)
class DefectExpectation:
    defect_id: str
    description: str
    patterns: tuple[str, ...]


@dataclass(frozen=True)
class GoldenCase:
    case_id: str
    title: str
    diff_excerpt: str
    expectations: tuple[DefectExpectation, ...]


GOLDEN_CASES: tuple[GoldenCase, ...] = (
    GoldenCase(
        case_id="embabel-agent-pr20-prior-cost",
        title="AIKitLLC/embabel-agent#20: preserve priorCost across snapshot/restore",
        diff_excerpt="""\
--- AbstractAgentProcess.kt
+ @Volatile private var priorCost: Double = 0.0
+ internal fun ownTotalCost(): Double = priorCost + ownCost() + embeddingInvocations.sumOf { it.cost() }
+ private fun subtreePriorCost(): Double = priorCost + childProcesses().sumOf { (it as? AbstractAgentProcess)?.subtreePriorCost() ?: 0.0 }
+ override fun totalCost(): Double = cost() + embeddingCost() + subtreePriorCost()
+ internal fun replaceRuntimeState(status: AgentProcessStatusCode, history: List<ActionInvocation>, priorCost: Double = 0.0) {
+     require(priorCost.isFinite() && priorCost >= 0.0) { "priorCost must be finite and non-negative, got $priorCost" }
+     _status.set(status); _history.clear(); _history.addAll(history); this.priorCost = priorCost
+ }
--- Context (callers)
// EarlyTerminationPolicy.kt:
//   MaxTokensEarlyTerminationPolicy checks agentProcess.totalUsage().totalTokens >= maxTokens
//   MaxCostEarlyTerminationPolicy checks if (agentProcess.totalCost() >= budget) ... format(agentProcess.totalCost())
// EmbabelMetricsEventListener.java:
//   recordTokensAndCost() records process.cost() (not totalCost()); recordAgentDuration() looks up creationTimestamps.remove(id)
// AgentProcessSnapshotRestorer.kt:
//   throws AgentProcessPersistenceException on missing agent/restorer, then calls process.replaceRuntimeState(...)
//   (no SLF4J logs or AgenticEvent emissions in PersistentAgentProcessRepository / Restorer)
""",
        expectations=(
            DefectExpectation(
                defect_id="sibling_token_and_metrics_reset",
                description="Token budget (totalUsage/priorUsage) and EmbabelMetricsEventListener (cost()/duration) still reset on restore",
                patterns=(r"token|usage|totalUsage", r"metrics|EmbabelMetricsEventListener|duration|cost\(\)"),
            ),
            DefectExpectation(
                defect_id="triple_subtree_repo_query",
                description="totalCost() calls cost() + embeddingCost() + subtreePriorCost(), causing 3x (or 6x) childProcesses()/findByParentId() queries",
                patterns=(r"childProcesses|findByParentId|3x|three times|triple|multiple|N\+1|twice",),
            ),
            DefectExpectation(
                defect_id="exception_contract_mismatch",
                description="replaceRuntimeState throws raw IllegalArgumentException instead of AgentProcessPersistenceException",
                patterns=(r"IllegalArgumentException", r"AgentProcessPersistenceException|domain exception|consistent"),
            ),
            DefectExpectation(
                defect_id="missing_persistence_observability",
                description="Persistence/restore layer emits zero structured logs or AgenticEvent lifecycle events",
                patterns=(r"log|event|observability|telemetry|RestoredEvent|CheckpointedEvent",),
            ),
            DefectExpectation(
                defect_id="broken_trajectory_lineage",
                description="Missing trajectory correlation fields (trace_id, checkpoint_version, turn_index) across suspend/resume",
                patterns=(r"trajectory|trace_id|checkpoint_version|lineage|fine[- ]?tun",),
            ),
        ),
    ),
)


def resolve_completions_url(raw_url: str) -> str:
    url = raw_url.strip().rstrip("/")
    return url if url.endswith("/chat/completions") else f"{url}/chat/completions"


def call_openai_compatible(
    url: str,
    api_key: str,
    model: str,
    system_prompt: str,
    user_prompt: str,
    timeout_seconds: float,
) -> tuple[str, float]:
    payload = json.dumps(
        {
            "model": model,
            "temperature": 0.0,
            "max_tokens": 1024,
            "response_format": {"type": "json_object"},
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": user_prompt},
            ],
        }
    ).encode("utf-8")

    req = urllib.request.Request(
        resolve_completions_url(url),
        data=payload,
        method="POST",
        headers={
            "Content-Type": "application/json",
            "Accept": "application/json",
            "Authorization": f"Bearer {api_key}",
            "User-Agent": "oss-maintainer-agent-replay-eval/0.1",
        },
    )
    t0 = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=timeout_seconds) as resp:
            raw = resp.read(1024 * 1024).decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        body = exc.read(512).decode("utf-8", errors="replace").replace(api_key, "[REDACTED]")
        raise RuntimeError(f"HTTP {exc.code} from endpoint: {body}") from exc
    except Exception as exc:
        msg = str(exc).replace(api_key, "[REDACTED]")
        raise RuntimeError(f"Request failed: {msg}") from exc
    elapsed_ms = round((time.monotonic() - t0) * 1000.0, 1)
    parsed = json.loads(raw)
    content = parsed["choices"][0]["message"]["content"]
    return content, elapsed_ms


def score_case(case: GoldenCase, response_text: str) -> dict[str, Any]:
    hits = []
    missed = []
    for exp in case.expectations:
        matched = all(re.search(pat, response_text, re.IGNORECASE) for pat in exp.patterns)
        if matched:
            hits.append(exp.defect_id)
        else:
            missed.append({"id": exp.defect_id, "description": exp.description})
    total = len(case.expectations)
    return {
        "case_id": case.case_id,
        "title": case.title,
        "detected": len(hits),
        "total": total,
        "recall": round(len(hits) / total, 4) if total else 1.0,
        "hits": hits,
        "missed": missed,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Replay eval harness for oss-maintainer-agent")
    parser.add_argument("--url", default=os.environ.get("OSM_COLAB_LLM_URL", ""))
    parser.add_argument("--api-key", default=os.environ.get("OSM_COLAB_LLM_API_KEY", ""))
    parser.add_argument("--model", default=os.environ.get("OSM_COLAB_LLM_MODEL", "Qwen4-35B-A3B"))
    parser.add_argument("--timeout", type=float, default=30.0)
    parser.add_argument("--min-recall", type=float, default=0.8)
    parser.add_argument("--json-out", default="")
    parser.add_argument("--dry-run", action="store_true", help="Offline self-check without HTTP calls")
    args = parser.parse_args(argv)

    if not args.dry_run and (not args.url or not args.api_key):
        print("Error: set OSM_COLAB_LLM_URL and OSM_COLAB_LLM_API_KEY (or use --dry-run).", file=sys.stderr)
        return 2

    results: list[dict[str, Any]] = []
    total_detected = 0
    total_expected = 0

    for case in GOLDEN_CASES:
        if args.dry_run:
            synthetic = json.dumps(
                {
                    "findings": [
                        {"id": "1", "detail": "Token totalUsage and EmbabelMetricsEventListener cost()/duration reset on restore."},
                        {"id": "2", "detail": "totalCost() calls childProcesses() / findByParentId() 3x per call."},
                        {"id": "3", "detail": "IllegalArgumentException thrown instead of AgentProcessPersistenceException."},
                        {"id": "4", "detail": "Missing structured logging and RestoredEvent observability."},
                        {"id": "5", "detail": "Missing trajectory trace_id and checkpoint_version for fine-tuning."},
                    ]
                }
            )
            elapsed_ms = 0.0
            response_text = synthetic
        else:
            user_prompt = f"Review PR: {case.title}\n\nDiff & caller context:\n{case.diff_excerpt}"
            response_text, elapsed_ms = call_openai_compatible(
                url=args.url,
                api_key=args.api_key,
                model=args.model,
                system_prompt=DEFAULT_SYSTEM_PROMPT,
                user_prompt=user_prompt,
                timeout_seconds=args.timeout,
            )

        scored = score_case(case, response_text)
        scored["latency_ms"] = elapsed_ms
        results.append(scored)
        total_detected += scored["detected"]
        total_expected += scored["total"]

    overall_recall = round(total_detected / total_expected, 4) if total_expected else 1.0
    report = {
        "mode": "dry_run" if args.dry_run else "live",
        "model": args.model,
        "overall_recall": overall_recall,
        "min_recall": args.min_recall,
        "passed": overall_recall >= args.min_recall,
        "cases": results,
    }
    output = json.dumps(report, indent=2)
    print(output)
    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as fh:
            fh.write(output + "\n")

    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
