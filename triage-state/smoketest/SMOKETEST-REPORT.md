# 20-Repo OSS Smoke-Test Scorecard (`oss-agent-frameworks-20`)

- **Mode:** `live-read-only` (`read-only`, zero forks/PRs/issues created)
- **Codegraph Engine:** `rulite-mcp 0.2.0+7e9bfc6a`
- **Summary:** `20/20` ingested OK · `17` `READY_FOR_DOGFOOD` · `2` `MONOREPO_SCOPED` · `1` `NEEDS_TUNING` · `0` errors · Avg Readiness: **`97.5`**

| # | ID | Repo | Lang | Stars | Files | Nodes | Edges | Ingest (ms) | ARCADE (ms) | Explore (ms) | SCCs (Max%) | Score | Tier |
| ---: | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | ---: | --- |
| 1 | `langgraph` | `langchain-ai/langgraph` | `python` | 46,609 | 490 | 10,120 | 27,320 | 185.2 | 12.2 | 1.3 | 5 (0.1%) | **79.0** | `NEEDS_TUNING` |
| 2 | `crewai` | `crewAIInc/crewAI` | `python` | 62,105 | 1,641 | 27,587 | 70,324 | 914.5 | 26.7 | 3.3 | 19 (0.0%) | **100.0** | `READY_FOR_DOGFOOD` |
| 3 | `mcp-python-sdk` | `modelcontextprotocol/python-sdk` | `python` | 25,214 | 1,042 | 12,486 | 32,323 | 188.3 | 11.9 | 4.3 | 3 (0.0%) | **100.0** | `READY_FOR_DOGFOOD` |
| 4 | `pydantic-ai` | `pydantic/pydantic-ai` | `python` | 21,855 | 3,403 | 110,186 | 350,103 | 2972.6 | 196.7 | 17.5 | 65 (0.1%) | **95.0** | `READY_FOR_DOGFOOD` |
| 5 | `openai-agents-py` | `openai/openai-agents-python` | `python` | 31,461 | 1,094 | 27,017 | 83,261 | 514.3 | 29.3 | 4.7 | 22 (0.0%) | **100.0** | `READY_FOR_DOGFOOD` |
| 6 | `adk-python` | `google/adk-python` | `python` | 22,771 | 2,230 | 40,807 | 107,015 | 776.5 | 43.2 | 5.7 | 23 (0.0%) | **94.0** | `READY_FOR_DOGFOOD` |
| 7 | `smolagents` | `huggingface/smolagents` | `python` | 30,936 | 74 | 1,801 | 3,510 | 24.1 | 2.2 | 0.4 | 3 (1.6%) | **93.5** | `READY_FOR_DOGFOOD` |
| 8 | `mastra` | `mastra-ai/mastra` (`packages/core`) | `ts` | 30,325 | 3,305 | 28,043 | 80,947 | 419.1 | 32.9 | 4.6 | 25 (0.5%) | **99.8** | `MONOREPO_SCOPED` |
| 9 | `vercel-ai` | `vercel/ai` (`packages/ai`) | `ts` | 28,678 | 698 | 3,016 | 7,818 | 34.3 | 4.3 | 0.6 | 8 (0.2%) | **99.9** | `MONOREPO_SCOPED` |
| 10 | `mcp-ts-sdk` | `modelcontextprotocol/typescript-sdk` | `ts` | 13,960 | 913 | 6,902 | 18,414 | 78.2 | 6.9 | 1.9 | 6 (0.1%) | **100.0** | `READY_FOR_DOGFOOD` |
| 11 | `openai-agents-js` | `openai/openai-agents-js` | `ts` | 4,143 | 1,193 | 11,039 | 33,525 | 96.2 | 11.4 | 2.8 | 14 (0.1%) | **100.0** | `READY_FOR_DOGFOOD` |
| 12 | `cline` | `cline/cline` | `ts` | 72,279 | 3,638 | 27,559 | 80,705 | 293.1 | 26.7 | 3.6 | 28 (0.0%) | **100.0** | `READY_FOR_DOGFOOD` |
| 13 | `agul` | `AIKitLLC/Adaptive-Generative-UI-Library-AGUL` | `ts` | 0 | 317 | 1,579 | 3,918 | 13.4 | 2.0 | 0.3 | 5 (0.2%) | **99.9** | `READY_FOR_DOGFOOD` |
| 14 | `langchain4j` | `langchain4j/langchain4j` | `jvm` | 13,539 | 4,468 | 57,933 | 170,429 | 4545.0 | 74.3 | 7.7 | 41 (0.0%) | **95.0** | `READY_FOR_DOGFOOD` |
| 15 | `koog` | `JetBrains/koog` | `jvm` | 4,696 | 1,824 | 13,705 | 34,768 | 530.9 | 17.2 | 2.9 | 9 (0.0%) | **100.0** | `READY_FOR_DOGFOOD` |
| 16 | `mcp-java-sdk` | `modelcontextprotocol/java-sdk` | `jvm` | 3,782 | 395 | 5,587 | 16,105 | 143.1 | 6.6 | 1.5 | 1 (0.0%) | **94.0** | `READY_FOR_DOGFOOD` |
| 17 | `quarkus-langchain4j` | `quarkiverse/quarkus-langchain4j` | `jvm` | 325 | 3,010 | 25,032 | 47,367 | 1048.5 | 28.1 | 3.2 | 8 (0.0%) | **100.0** | `READY_FOR_DOGFOOD` |
| 18 | `rig` | `0xPlaygrounds/rig` | `rust` | 9,515 | 2,956 | 47,174 | 148,639 | 1273.2 | 44.5 | 5.3 | 36 (0.1%) | **100.0** | `READY_FOR_DOGFOOD` |
| 19 | `rul-sqlite` | `AIKitLLC/rul-sqlite` | `rust` | 2 | 200 | 2,897 | 8,948 | 43.2 | 3.3 | 0.9 | 0 (0.0%) | **100.0** | `READY_FOR_DOGFOOD` |
| 20 | `mcp-rust-sdk` | `modelcontextprotocol/rust-sdk` | `rust` | 4,265 | 258 | 5,625 | 14,061 | 84.0 | 5.4 | 1.5 | 1 (0.1%) | **100.0** | `READY_FOR_DOGFOOD` |
