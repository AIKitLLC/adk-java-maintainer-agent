# ADK Java Maintainer Agent

Standalone Java 21 self-dogfooding OSS maintainer agent for **`AIKitLLC/adk-java`** (upstream **`google/adk-java`** is strictly **read-only**; `upstream_automation: false`, approver: `tuannx`).

Built for full governance parity with `AIKitLLC/oss-maintainer-agent` using Google ADK Java idioms (`LlmAgent`, `InMemoryRunner`, `FunctionTool`, `BaseSessionService`, `AdkEvent`, `AdkSession`) with zero external runtime dependencies beyond JDK 21 (avoiding classpath conflicts when `-Pdogfood-fork` binds `com.google.adk:google-adk`).

## Architecture

| Component | Class | Role |
| --- | --- | --- |
| ADK Runtime Model | `AdkRuntimeModel` | `LlmAgent`, `InMemoryRunner`, `FunctionTool`, `BaseSessionService`, `AdkSession`/`AdkEvent` symmetric JSON serde, reflection bridge to `com.google.adk.*` |
| `rul-codegraph` MCP Client | `AdkCodegraphMcpToolset` | Secret-scrubbed stdio JSON-RPC 2.0 client for `rulite-mcp --rows 0` (`lang: "jvm"`), Turn-1 `rul_graph_blast_radius`, `rul_graph_lookup`, `rul_semantic_search`, `codegraph-receipt.json` |
| Sandboxed Workspace | `CodingWorkspaceTools` + `MetaInfSpiGuard` | All 9 tools (`list_files`, `search_code`, `read_file`, `edit_file`, `create_file`, `delete_file`, `move_file`, `revert_file`, `git_diff_summary`), path jail, Apache-2.0 header check, SPI protection, diff cap (`15f/400L` default, `35f/2000L` max) |
| LLM Provider Chain | `DeepSeekFlashLlmClient` | DeepSeek Flash (`deepseek-flash` on `https://api.deepseek.com/v1`, `DEEPSEEK_API_KEY`, `max_tokens: 262144`, omits `response_format`) with OpenRouter (`OPENROUTER_API_KEY`) and Gemini (`GEMINI_API_KEY`) fallback |
| Optimizer Loop | `AdkCodeOptimizerAgent` | Batched JSON tool loop, mandatory Turn-1 blast radius, module-subtree cooldown, and lesson distillation (`LESSON-*`/`PROB-*`) |
| Gates & Governance | `GateEvaluator` + `ForkPrReviewMergeAgent` | 12 Vital + 2 Extended + 2 Custom ADK gates (`GATE-CUSTOM-ADK-SESSION-EVENT-SYMMETRY`, `GATE-CUSTOM-ADK-LICENSE-HEADER`); fork-only `auto/arcade-*`/`auto/fix-*` auto-merge |
| Inbound MCP Server | `OsmMcpServer` | Stdio JSON-RPC 2.0 server (`2024-11-05`) exposing the 6 `osm.*` tools |
| CLI & Drift Loop | `AdkJavaDogfoodMaintainer` | `gen N → gen N+1` drift detection, rebuild, re-run, and fail-closed rollback (`--selfcheck`, `--detect-drift`, `--codegraph-scan`, `--rebuild-and-rerun`, `--mcp-stdio`) |

## Quick Start

```bash
# Run full standalone build and tests (JDK 21)
mvn -B -ntp -T 1C verify

# Link local AIKitLLC/adk-java fork JARs for dogfooding
ADK_JAVA_FORK_DIR=/path/to/AIKitLLC/adk-java bash scripts/install-fork-adk-java.sh
mvn -B -ntp -Pdogfood-fork test

# Build rul-codegraph MCP sidecar (optional for live codegraph tests)
bash scripts/build-rulite-mcp.sh

# Run selfcheck or inbound stdio MCP server
java -cp target/classes net.aikit.adkmaintainer.AdkJavaDogfoodMaintainer --selfcheck
java -cp target/classes net.aikit.adkmaintainer.AdkJavaDogfoodMaintainer --mcp-stdio
```

## Orphan State Branch

Runtime state (`metrics.jsonl`, `lessons.json`, `xref-index.json`, `runtime-manifest.json`) is stored on the dedicated orphan branch **`triage-state`**.

## License

Apache License, Version 2.0. See [`LICENSE`](LICENSE).
