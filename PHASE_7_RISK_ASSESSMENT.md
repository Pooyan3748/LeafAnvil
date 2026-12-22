# PHASE_7_RISK_ASSESSMENT.md

**Phase:** 7 — Final risk assessment and go/no-go recommendation (testing only)
**Baseline:** V-001 fix `9f71d32`, section-origin fix `ad59c6b` (branch `fix/nether-roundtrip-minsectiony`; `main` at `55dbf57`)
**Plugin JAR:** `LeafAnvil-0.3.0.jar`, SHA-256 `5b597089c7678e149f02527787c5be0eeaebbeeafec4f89b8ccb68eea00ff75f` — verified before every run
**Date:** 2026-12-22

Evidence: `PHASE_7_HEIGHTMAPS_VALIDATION.md`, `PHASE_7_PERFORMANCE_BENCHMARK.md`,
`PHASE_7_CRASH_DURABILITY.md`, `PHASE_7_TEST_OUTPUT_AND_SKIPPED.md`, plus Phases 4–6.

No source file changed in Phase 7 (`git status`: 0 tracked modifications). Nothing deployed; no
production world, production database, or ZedMC server was accessed or converted.

---

## 1. Recommendation

**NO-GO for a production conversion today. GO for a limited, backup-protected pilot when you choose to
authorise one.**

The technical blockers from Phase 6 are now closed:

- The 68,017 empty `Heightmaps` difference is **resolved as safe**: every affected chunk is a
  proto-chunk with no heightmap data to lose, Folia regenerates the heightmaps on load in all three
  dimensions, and the regenerated values match the MCA baseline exactly (9/9) — including between
  two MCA-only runs of a non-deterministic generator.
- A **realistic workload** (natural autosave cadence: one save per 60 s, block edits, mob spawns,
  three dimensions, 24 chunks) shows **no performance regression** attributable to LeafAnvil. No
  speed-up is claimed: the run-to-run range (0.78–3.52 ms region tick average) is wider than any
  difference between the arms, and TPS was 20.00 in every run. Storage is **~3.2× smaller**.
- **Crash recovery under hard process termination** is clean on the fully-converted world: 0 lost
  acknowledged writes across 3 kills (~32k saves in flight), 0 bad archives / 0 unreadable / 0 SEC-DED
  repairs across 196,410 chunks in all 3 dimensions and 3 storage kinds, and a clean restart.

What still stands in the way of an unrestricted GO — these are **not** defects, they are the
decision boundary you set for Phase 7:

1. **Power-loss durability is not claimed.** All crash tests are process kills (SIGKILL-equivalent).
   With default settings LeafAnvil does not force on `flush()` (only `-Dleafanvil.fsync=true` does);
   a real power cut can lose writes still in the OS page cache. No test in this phase can change that.
2. **The benchmark is low-power by construction.** 4 MCA / 3 LCA 180-second runs, ±1 ms noise,
   no real players, no disk I/O byte counters (unavailable on this host). Enough to rule out a large
   regression; not enough to certify MSPT parity within ±1 ms at scale.
3. **The heightmap population was validated analytically and by a 9-chunk sample**, not by loading
   all 68,017 in-game.
4. **Partial POI and nether/end coverage** in the live tests (the full-world compare in Phase 6 did
   cover them logically; live crash/hashmap exercise is thinnest there).
5. **No real-player load, no network filesystem**, single workstation.

## 2. Risk register (updated for Phase 7)

| ID | Risk | Severity | Likelihood | Status / evidence |
|---|---|---|---|---|
| R-1 | V-001 silent data loss on closed/evicted archive | Critical (was) | — | **FIXED `9f71d32`**; Phase 4/5/6 regression tests; Phase 7 crash runs confirm 0 lost acks |
| R-5 | `.lca` section origin hard-coded | High (was) | — | **FIXED `ad59c6b`**; phase 6 full-world compare + live yPos span check |
| R-7 | Dropped empty `Heightmaps` on conversion | was Medium | — | **RESOLVED as safe** (Phase 7 heightmaps report): proto-chunks only, regenerated identically by Folia 9/9, vanilla read path computes missing heightmaps |
| R-8 | Performance regression under realistic load | was Medium | — | **No difference detected**: 7 runs all overlap, TPS 20.00, 0 overload warnings; underpowered to claim parity (§1.2) |
| R-9 | Lost writes on JVM crash (process termination) | High | — | **Tested clean**: 3 hard kills, 0/32k+ acked writes lost, 0 repairs, restart OK |
| R-10 | Lost writes on **hardware power loss** | High | Unknown | **Not tested, not claimed.** Default no-fsync on `flush()`; `-Dleafanvil.fsync=true` enables force on flush; transcode path does `force(true)` + `ATOMIC_MOVE` + dir fsync |
| R-11 | Torn-sector corruption | Medium | Unknown | MITIGATED-by-design (SEC-DED per-slab, footer canary, slab-scan reconstruction); Phase 4 fault injection only; not observed on real hardware |
| R-12 | `oshi` metrics unavailable on this host | Low (ops) | N/A | Diagnostic only; not a plugin defect |
| R-13 | `Unsafe::objectFieldOffset` deprecated on JDK 25 | Low (future) | — | Works on 25.0.2, warning only; JDK-removal risk later |
| R-14 | No real-client / player-load evidence | Medium (evidence gap) | — | Stated limitation; requires a real client test before wide production use |
| R-15 | Benchmark underpowered for ±1 ms | Low (evidence gap) | — | Stated limitation; does not block pilot |
| R-16 | Live test coverage thin in POI / nether+end | Low | — | Phase 6 full logical compare covers all; Phase 7 crash set includes them with 0 failures |

## 3. What is now proven (evidence matrix)

| Claim | Where proven |
|---|---|
| MCA→LCA→MCA logical identity on 186,475 chunks except empty Heightmaps | Phase 6 §2 |
| Empty Heightmaps dropped are proto-chunks only, no data lost | Phase 7 Heightmaps §2 |
| Folia regenerates heightmaps on load identically in all 3 dims (9/9) | Phase 7 Heightmaps §3 |
| No terrain/lighting regression attributable to format (MCA-vs-MCA control) | Phase 7 Heightmaps §3.3–3.4 |
| No measurable perf difference on realistic cadence (saves every 60 s) | Phase 7 Benchmark §2–3 |
| Storage ~3.2× smaller | Phase 7 Benchmark §2.5 |
| 0 lost acked writes on hard kill, all dims/kinds, with & without fsync | Phase 7 Crash §2 |
| World restarts cleanly after crashes; archives intact | Phase 7 Crash §2.1 |
| Source unchanged, production untouched, hashes verified | All phase reports |

## 4. Conditions I would attach to a pilot (if you authorise one)

- Full backup of the production world **before** conversion, verified restorable (the source manifest
  SHA-256 unchanged check used on the copy).
- Run conversion with a copy first; verify with `SemanticRoundTrip`-style compare; only then place
  `.lca` in service.
- Keep the `.mca` backups (`backup-migrated-legacy-files: true` is the default; my Phase 7 test copies
  had backups disabled only to take clean storage measurements).
- Run with `-Dleafanvil.fsync=true` (and default `fsync.onClose=true`) if power-loss durability is
  required; accept the latency cost; confirm on a staging server.
- Watch TPS/region tick and the log for the first days; have the rollback path (restore backups)
  documented and tested.

## 5. Verdict

**No unresolved defect in the tested scope. NO-GO for immediate unrestricted production
conversion; GO for a backed-up, fsync-enabled pilot when you decide.** The remaining gaps are
evidence gaps (power loss, ±1 ms precision, real players), not failures.

**End of Phase 7.** Per instruction, stopping here and waiting for approval before any further
phase, source change, or deployment.
