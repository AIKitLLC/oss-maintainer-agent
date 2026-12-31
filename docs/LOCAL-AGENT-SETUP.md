# Local Agent Setup: Ollama, Small Models & MCP Tool Calling

> **Scope note:** This page records digested public developer pain points from [Issue #10](https://github.com/AIKitLLC/oss-maintainer-agent/issues/10) and [Issue #43](https://github.com/AIKitLLC/oss-maintainer-agent/issues/43) alongside an official-docs practical setup and diagnostic guide. It does **not** add tool calling to `oss-maintainer-agent`'s own LLM ports, which remain **zero-tool by design** ([`docs/DESIGN.md` §5](DESIGN.md#5-untrusted-input-and-prompt-injection)).
>
> All reports below are paraphrased from public sources (no usernames, no private messages, no personal data). Items marked **unconfirmed** reflect developer reports that have not been independently reproduced or confirmed by vendor staff.

## Digested Developer Pain Points

Source: [AIKitLLC/oss-maintainer-agent#10](https://github.com/AIKitLLC/oss-maintainer-agent/issues/10) (4 aggregated public reports) and [AIKitLLC/oss-maintainer-agent#43](https://github.com/AIKitLLC/oss-maintainer-agent/issues/43).

1. **Small local models + MCP tool calling** *(unconfirmed)*: Developers report unreliable tool calling when pairing small Gemma or Qwen models on constrained VRAM (e.g., 8 GB GPU) with an MCP server and coding-agent clients such as Claude Code.
2. **Tool-call replies returned as plain text** *(unconfirmed)*: In public report [ollama/ollama#18346](https://github.com/ollama/ollama/issues/18346), a direct weather-tool call returned a structured tool block while a Claude Code example returned ordinary text instead (reported on Ollama `0.33.3` with `qwen3-coder`). Because the examples varied client, prompt, and tool schema together, the root cause remains **unconfirmed**.
3. **Launching Claude Desktop or Claude Code via Ollama** *(unconfirmed)*: Developers report launch failures related to login or model selection when routing Claude Desktop or Claude Code through Ollama.
4. **Claude API / Tool Search & Managed Agents edge cases** *(unconfirmed)*:
   - Tool Search indexing reportedly appearing to include calibration data across 734 turns (*unconfirmed*).
   - Managed Agents sessions list reportedly omitting `next_page` on HTTP `200`, making pagination termination ambiguous (*unconfirmed*).

## Practical Setup Guide (Official Docs)

1. **Verify model tool-calling support first.**
   Check that the chosen model explicitly advertises tool-calling support before wiring an MCP server, and review the [Ollama tool calling documentation](https://docs.ollama.com/capabilities/tool-calling). Small quantized models frequently degrade on multi-argument or deeply nested schemas (reported pattern; exact per-model behavior **unconfirmed**).
2. **Start with one MCP server and a minimal tool set.**
   Keep the initial tool list small when testing local models. Every exposed tool schema consumes context window tokens and increases formatting failure rates on smaller models (common practice; exact thresholds **unconfirmed**).
3. **Inspect and size context length explicitly.**
   Tool schemas, system prompts, and multi-turn transcripts quickly exceed small default context windows. Follow [Ollama context length guidance](https://docs.ollama.com/context-length) and the [Ollama FAQ](https://docs.ollama.com/faq) to verify the active `num_ctx` loaded in memory.
4. **Follow the official Claude Code + Ollama integration guide.**
   Verify environment variables, model naming, and launch flags against the [Ollama Claude Code integration docs](https://docs.ollama.com/integrations/claude-code) rather than ad-hoc snippets.
5. **Isolate plain-text vs structured tool-call fallbacks.**
   When a reply looks like a tool call but the client receives plain text (as reported in [ollama/ollama#18346](https://github.com/ollama/ollama/issues/18346)), keep the client, prompt, and single tool fixed and vary **only** the tool JSON schema to isolate whether schema complexity triggers plain-text fallback.

## Diagnostic Commands

Capture these outputs before filing an upstream issue or asking for help:

```bash
ollama --version
ollama list
ollama ps
ollama show <model>
```

What to inspect in the output:
- `ollama --version`: confirms the exact Ollama server/CLI version against open [Ollama issues](https://github.com/ollama/ollama/issues).
- `ollama list`: confirms exact model tag and quantization size.
- `ollama ps`: shows currently loaded models, active context size, and GPU/CPU split.
- `ollama show <model>`: displays model capabilities (including `tools`), template, and default parameters.

## Official Documentation & Open-Source References

- [Ollama Tool Calling](https://docs.ollama.com/capabilities/tool-calling)
- [Ollama Context Length](https://docs.ollama.com/context-length)
- [Ollama Claude Code Integration](https://docs.ollama.com/integrations/claude-code)
- [Ollama FAQ](https://docs.ollama.com/faq)
- [ollama/ollama Issue Tracker](https://github.com/ollama/ollama/issues)
- [Model Context Protocol TypeScript SDK](https://github.com/modelcontextprotocol/typescript-sdk)
- [`docs/FREE_LLM.md`](FREE_LLM.md) — Free-tier & zero-tool LLM provider configuration for `oss-maintainer-agent`
- [`docs/DESIGN.md` §5](DESIGN.md#5-untrusted-input-and-prompt-injection) — Untrusted input handling & zero-tool LLM port boundary
