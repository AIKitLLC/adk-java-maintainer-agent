<!--
  AI-assisted draft disclosure: state explicitly if an agent prepared or assisted this PR.
  Every claim must map to verifiable evidence (test name, artifact field, or commit SHA).
-->

## 1. Seven Mandatory Axes

| Axis | Summary & Verifiable Evidence |
| --- | --- |
| **WHY** | |
| **SKY** | |
| **Goals** | |
| **Rules** | |
| **Gates** | |
| **Arch** | |
| **Sec** | |

## 2. Vital, Extended & Custom Gates (Before → After → Delta)

| Gate | Canonical ID | Before | After | Delta | Passed? | Evidence |
| --- | --- | --- | --- | --- | --- | --- |
| 1. Build & Test | `GATE-BUILD-TEST` | | | | [ ] | |
| 2. Lint & Format | `GATE-LINT-FORMAT` | | | | [ ] | |
| 3. Arcade 2-Level | `GATE-ARCADE-L1-L2` | | | | [ ] | |
| 4. ArcadeAttest | `GATE-ARCADE-ATTEST` | | | | [ ] | `decision-record.json` |
| 5. Redteam Doctrine | `GATE-REDTEAM-DOCTRINE` | | | | [ ] | `0 / 0 / 0 / 0` |
| 6a. Persistence Symmetry | `GATE-DEFECT-PERSISTENCE-SYMMETRY` | | | | [ ] | |
| 6b. Multi-Pass / N+1 Guard | `GATE-DEFECT-MULTIPASS-GUARD` | | | | [ ] | |
| 6c. Exception Contract | `GATE-DEFECT-EXCEPTION-CONTRACT` | | | | [ ] | |
| 6d. Observability / Trajectory | `GATE-DEFECT-OBSERVABILITY-TRAJECTORY` | | | | [ ] | |
| 7. `rul-codegraph` MCP | `GATE-RUL-CODEGRAPH` | | | | [ ] | `benchmarks/codegraph-receipt.json` |
| 8. Dogfood Self-Host | `GATE-DOGFOOD-SELFHOST` | | | | [ ] | `maintainer.yaml` |
| 9. Self-Rebuild & Re-Run | `GATE-SELF-REBUILD-RERUN` | | | | [ ] | `runtime-manifest.json` |
| Ext. Public API Compat | `GATE-PUBLIC-API-COMPAT` | | | | [ ] | |
| Ext. Supply-Chain Hygiene | `GATE-SUPPLYCHAIN-HYGIENE` | | | | [ ] | |
| Custom. Session/Event Symmetry | `GATE-CUSTOM-ADK-SESSION-EVENT-SYMMETRY` | | | | [ ] | `AdkJavaDogfoodMaintainerTest` |
| Custom. Apache-2.0 License Header | `GATE-CUSTOM-ADK-LICENSE-HEADER` | | | | [ ] | `AdkJavaDogfoodMaintainerTest` |

## 3. 20-Vital Scorecard (Before → After → Delta)

Run locally / in CI: `java -cp target/classes net.aikit.adkmaintainer.VitalsSimulationRunner --baseline triage-state/vitals-baseline.json --min-cache-rate=95.0 --enforce-ratchet`.

| Vital | Metric | Level / Axis | Before | After | Delta |
| --- | --- | --- | ---: | ---: | ---: |
| `V01` | BalancedArchitectureScore | `L1` / `ARCH` | | | |
| `V02` | Acyclic Dependency Ratio | `L1` / `ARCH` | | | |
| `V03` | Smell Reduction Rate | `L1` / `ARCH` | | | |
| `V04` | Codegraph MCP Coverage | `L1` / `ARCH` | | | |
| `V05` | LLM Prompt Cache Hit Rate (≥95%) | `L2` / `SKY` | | | |
| `V06` | Task Completion Rate | `L2` / `GOALS` | | | |
| `V07` | Turn Efficiency Score | `L2` / `GOALS` | | | |
| `V08` | Compile First-Pass Rate | `L2` / `GOALS` | | | |
| `V09` | Primary LLM Hit Rate (`deepseek-flash`) | `L2` / `SKY` | | | |
| `V10` | CI Pass Rate | `L3` / `GATES` | | | |
| `V11` | CI Cancel Stability | `L3` / `GATES` | | | |
| `V12` | CI Cache Hit Rate (≥95%) | `L3` / `RULES` | | | |
| `V13` | CI Speed Index | `L3` / `GATES` | | | |
| `V14` | Diff Budget Compliance | `L3` / `RULES` | | | |
| `V15` | Sync Freshness (`M-SYNC-LAG`) | `L4` / `WHY` | | | |
| `V16` | PR Merge Velocity | `L4` / `WHY` | | | |
| `V17` | Redteam Doctrine Pass Rate | `L4` / `SEC` | | | |
| `V18` | Defect Invariant Coverage | `L4` / `SEC` | | | |
| `V19` | Self-Rebuild Dogfood Health | `L4` / `WHY` | | | |
| `V20` | Cross-Framework Learning Density | `L4` / `WHY` | | | |
| **ALL** | **Composite Weighted Score / Ratchet** | `100%` | | | **`PASS` / `FAIL`** |

## 4. Merge & Upstream Governance Checklist

- [ ] Target is `AIKitLLC/adk-java` or self-repo `AIKitLLC/adk-java-maintainer-agent` (never upstream `google/adk-java`).
- [ ] Fork auto-merge only on `auto/arcade-*` or `auto/fix-*` with 12/12 Vital + 2/2 Extended + 2/2 Custom gates passing.
- [ ] Zero automated upstream writes; `tuannx` approves any upstream action.
- [ ] `maintainer-loop.yml` remains `workflow_dispatch` only (zero cron).
- [ ] Zero secrets or unmapped claims; AI-assisted work disclosed.

