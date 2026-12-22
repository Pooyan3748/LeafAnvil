# PHASE_7_TEST_OUTPUT_AND_SKIPPED.md

**Phase:** 7 (testing only) — full test output index and skipped-test list
**Plugin JAR:** `LeafAnvil-0.3.0.jar` SHA-256 `5b597089c7678e149f02527787c5be0eeaebbeeafec4f89b8ccb68eea00ff75f` (verified before every run)
**Date:** 2026-12-22

This is the index to every Phase 7 artifact. Nothing is hidden: failed runs and skipped tests are
listed in §3 and §4.

---

## 1. Primary deliverables

| Document | Contents |
|---|---|
| `PHASE_7_HEIGHTMAPS_VALIDATION.md` | Heightmaps validation: 68,017 empty cases characterized, Folia regeneration test |
| `PHASE_7_PERFORMANCE_BENCHMARK.md` | MCA baseline vs LeafAnvil realistic benchmark, 7 runs |
| `PHASE_7_CRASH_DURABILITY.md` | Crash and durability validation, 3 hard kills + restart |
| `PHASE_7_TEST_OUTPUT_AND_SKIPPED.md` | This document — full output index, skipped-test list |
| `PHASE_7_RISK_ASSESSMENT.md` | Final risk assessment and go/no-go recommendation |

## 2. Raw outputs (all under `.folia-ref/p7/`)

### 2.1 Heightmaps

| Path | Contents |
|---|---|
| `empty-heightmaps.csv` | All 68,017 empty-Heightmaps chunks (dim, region, chunk, status) |
| `results/heightmaps-summary.txt` | Population analysis: by dim, status, DataVersion, section count, root key sets |
| `results/heightmaps-compare-full.txt` | `HmCompare` output for 4 pairwise runs (MCA1/MCA2/LCA1/LCA2) |
| `results/heightmaps-after-runs.txt` | `HmAfter` output — post-load status + heightmaps of the 9 sampled chunks |
| `hm-spec.txt` | The 9-chunk spec (3 dims × 3 proto statuses) |
| `heightmaps-analyze.log` | `HeightmapsAnalyze` run log |
| `out-hp-hp-mca/`, `out-hp-hp-mca2/`, `out-hp-hp-lca/`, `out-hp-hp-lca2/` | Folia load runs: `server.log`, `p7-lines.txt`, `meta.txt`, `state.txt`, `server.properties.orig` |
| `world-mca/`, `world-mca2/`, `world-lca/`, `world-lca2/` | The four world copies after the load runs |
| `run_hp.sh` | Heightmap run orchestrator |

### 2.2 Performance benchmark

| Path | Contents |
|---|---|
| `results/benchmark-summary.txt` | All 7 runs + statistics + CPU + storage, one page |
| `out-bench-mca-baseline/` | Run 1 MCA: `result.txt`, `p7-lines.txt`, `server.log`, `state.txt`, `meta.txt` |
| `out-bench-lca-leafanvil/` | Run 1 LCA |
| `out-bench-mca-baseline2/` | Run 2 MCA |
| `out-bench-lca-leafanvil2/` | Run 2 LCA |
| `out-bench-mca-baseline3/` | Run 3 MCA (no usable CPU sample — sampler picked wrong JVM; see §3) |
| `out-bench-lca-leafanvil3/` | Run 3 LCA + `proc.csv` (CPU/RSS samples) |
| `out-bench-mca-baseline4/` | Run 4 MCA + `proc.csv` (CPU/RSS samples) |
| `out-bench-mca1/`, `out-bench-sanity/`, `out-bench-sanity2/` | Early harness-development runs (superseded: `mca1` had the sampler bug, `sanity*` were 40 s smoke runs on a tiny world) — kept for completeness, **not** used in the report |
| `bench2-*`, `bench3-*`, `bench4-*`, `bench5-*` | Fresh world copies used per run pair |
| `sample_proc.ps1` | OS CPU/RSS sampler |
| `run_bench.sh` | Benchmark orchestrator |
| `../harness/src/Phase7Harness.java`, `../harness/Phase7Harness.jar` | Benchmark/heightmap harness source + built jar |

### 2.3 Crash / durability

| Path | Contents |
|---|---|
| `out-crash-c7-early/` | Kill at 25 s: `meta.txt`, `state-before-kill.txt`, `ack-before-kill.txt`, `ack-verify.txt`, `post-crash-integrity.txt`, `server.log` |
| `out-crash-c7-mid/` | Kill at 90 s |
| `out-crash-c7-fsync/` | Kill at 45 s with `-Dleafanvil.fsync=true -Dleafanvil.fsync.onClose=true` |
| `out-crash-c7-restart/` | Restart after the crashes: `meta.txt`, `state-restart.txt`, `ack-after-restart.txt`, `post-restart-integrity.txt`, `server.log` |
| `crash-world/` | The converted `.lca` world the crash tests ran on |
| `run_crash7.sh`, `run_restart7.sh` | Crash / restart orchestrators |

### 2.4 Verification tools (compiled classes under `.folia-ref/tests/out/`)

`HeightmapsAnalyze`, `HmCompare`, `HmAfter`, `LcaScan`, `LcaScan2`, `AckVerifyWorld`,
`SemanticRoundTrip` (Phase 6). Sources in `.folia-ref/tests/` and `/tmp/*.java`.

## 3. Failed / aborted / superseded runs (not hidden)

| Run | What happened | Resolution |
|---|---|---|
| `out-bench-mca1` | First realistic attempt: `tickMs` sampler was callback spacing (wrong metric), `saves=0` (save trigger used `getCurrentTick()` which did not advance on Folia), and the run dirtied the `bench-mca` copy (Folia generated regions at the platform coords) | Rebuilt harness (wall-clock save trigger + `getAverageTickTime()`), recreated fresh world copies (`bench2-*`) for every reported run; `mca1` is **not** used |
| `out-bench-sanity`, `out-bench-sanity2` | 40 s smoke runs after the sampler fixes; sanity2 used MCA (LeafAnvil moved aside) on a tiny 2-platform setup and showed an outlier max | Smoke tests only; superseded by the 180 s 24-platform runs |
| `out-bench-mca-baseline3/proc.csv` | The first OS sampler matched the 10 MB `javapath` launcher stub instead of the real JVM (working set 0.7 MB, write/read 0) | Sampler rewritten to pick the largest `java.exe`; usable samples are in `out-bench-lca-leafanvil3/proc.csv` and `out-bench-mca-baseline4/proc.csv` |
| First `run_bench.sh` invocation | Failed instantly: `cd .folia-ref/p7` from a shell already in `.folia-ref/p7` | Re-run with the correct cwd |
| `out-crash-c7-mid` wait loop | The script's `grep "phase=loaded"` missed the line because the harness overwrites `state.txt` with `mods=…` before the 1 s poll; the wait timed out at 300 s and the kill then fired after the fixed 90 s countdown (`phase_loaded_at` is the timeout time, not the real load time) | The run itself is valid (killed mid-loop: mods=14,976 saves=17,214, 14,992/14,992 acks present, 0 bad). Script fixed for `c7-fsync` (`grep "saves="` + 10 s settle) |
| `out-bench-lca-leafanvil3` / `mca-baseline2` | Slow runs (bimodal variance); cause not identified | Reported as-is with full ranges; no difference claimed |
| `out-crash-*` background task statuses | Some background task wrappers reported exit code 1 (bash `wait` on a killed child, or missing earlier dir) | Checked the artifacts directly; all verification outputs are complete and were read |

## 4. Skipped tests (explicit)

| Test | Why skipped | Impact on conclusions |
|---|---|---|
| Load all 68,017 empty-Heightmaps chunks in Folia | Would require generating/loading the whole world (hours, tens of GB); sample of 9 across 3 dims × 3 proto statuses + full analytical population scan used instead | Sample supports the conclusion; not a full-population in-game proof |
| Real power-loss / torn-sector test | No VM/disk power-cut facility; process kill ≠ power loss | Power-loss safety is **not** claimed (see crash report §4) |
| Real-player benchmark (clients connected, chunk streaming, movement) | No client; plugin chunk tickets + scripted edits used | Workload is realistic in edit/save cadence, not player-driven; stated as a limitation |
| Disk I/O byte-count measurement | `oshi` fails on this host (Perflib 009); `Win32_Process` byte counters read 0 | CPU% and RSS available for one run per arm; disk I/O bytes not available, not estimated |
| Save-after-every-edit stress benchmark in Phase 7 | Explicitly out of the Phase 7 "realistic" scope (Phase 4/6 stress numbers stand) | Realistic benchmark covers natural-interval saves only |
| Higher repetition count (>4 MCA / >3 LCA) | Time budget on the shared workstation; variance already larger than any plausible difference | No speed claim made; ranges given |
| Automated JUnit for Phase 7 harness | Phase 7 is testing-only; harness is a test plugin, not shipped code | Existing JUnit suite unchanged (see §5) |

## 5. Unit test status (unchanged from Phase 5)

The repository test suites were not run again in Phase 7 (no source change); the Phase 5 result
stands: `LcaSectionOriginRoundTripTest` 9/9 pass plus the existing anvil-api suite green at commit
`ad59c6b`. No source file changed in Phase 7 (`git status`: 0 tracked modifications; only new
untracked report/scratch files).
