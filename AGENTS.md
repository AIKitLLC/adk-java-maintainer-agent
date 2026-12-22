# AGENTS.md

Hard invariants for agents operating inside `AIKitLLC/adk-java-maintainer-agent`.

## Ownership & Upstream Protection

- **Upstream repository:** `google/adk-java` — **100% READ-ONLY**. Never open PRs, file issues, post comments, push branches, or send any mutating API request to upstream.
- **Target fork:** `AIKitLLC/adk-java`.
- **Upstream approver:** `tuannx` (`upstream_automation: false`).
- **Fork internal auto-merge:** permitted **only** on `AIKitLLC/adk-java`, **only** on `auto/arcade-*` or `auto/fix-*` branches, and **only** when **100%** of all 12 Vital Gates + 2 Extended Blocking Gates + 2 blocking Custom Gates pass on the exact head SHA (`ForkPrReviewMergeAgent`).

## 12 Vital + 2 Extended + 2 Custom Gates

- **Vital (12):** `GATE-BUILD-TEST`, `GATE-LINT-FORMAT`, `GATE-ARCADE-L1-L2`, `GATE-ARCADE-ATTEST`, `GATE-REDTEAM-DOCTRINE`, `GATE-DEFECT-PERSISTENCE-SYMMETRY`, `GATE-DEFECT-MULTIPASS-GUARD`, `GATE-DEFECT-EXCEPTION-CONTRACT`, `GATE-DEFECT-OBSERVABILITY-TRAJECTORY`, `GATE-RUL-CODEGRAPH`, `GATE-DOGFOOD-SELFHOST`, `GATE-SELF-REBUILD-RERUN`.
- **Extended Blocking (2):** `GATE-PUBLIC-API-COMPAT`, `GATE-SUPPLYCHAIN-HYGIENE`.
- **Custom ADK Gates (2):** `GATE-CUSTOM-ADK-SESSION-EVENT-SYMMETRY`, `GATE-CUSTOM-ADK-LICENSE-HEADER`.

## Coding & Security Rules

1. **Apache-2.0 headers** on every `.java` source file (aligned with `adk-java` `java.header` / `license-checks.xml`).
2. **META-INF / SPI Guard (`MetaInfSpiGuard`)**: never relocate, rename, or delete classes registered in `META-INF/spring.factories`, `META-INF/spring/*.imports`, or `META-INF/services/*`.
3. **Diff Cap**: default `15` files / `400` lines (`35` files / `2000` lines hard max).
4. **Zero secrets**: scrub credential-like env vars before spawning `rulite-mcp` or subprocesses; never commit tokens or synthetic literal secret prefixes.
5. **LLM wire contract (`DeepSeekFlashLlmClient`)**: primary `https://api.deepseek.com/v1` (`deepseek-flash`, `DEEPSEEK_API_KEY`, `DEEPSEEK_BASE_URL`/`OSM_DEEPSEEK_BASE_URL`, `DEEPSEEK_MODEL`/`OSM_DEEPSEEK_MODEL`, `max_tokens: 262144`, strictly omit `response_format`), with fallback to OpenRouter (`OPENROUTER_API_KEY`) and Gemini (`GEMINI_API_KEY`).
6. **Workflow triggers**: `.github/workflows/maintainer-loop.yml` is manual `workflow_dispatch` **only** (`allow_cron_schedule: false`).
7. **State branch**: operational metrics, lessons, xrefs, and `runtime-manifest.json` live on orphan branch `triage-state`.
8. **PRs**: never leave a PR in Draft; fill `.github/PULL_REQUEST_TEMPLATE.md` with verifiable evidence.
