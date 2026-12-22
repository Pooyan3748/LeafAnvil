# PHASE_4_FINAL_REPORT.md — Data Integrity & Crash Recovery Verification

**Repository:** LeafCraftDev/LeafAnvil  
**Branch:** `fix/v001-archive-use-after-close` @ `9f71d324fa8d39253d75d974f0838a0114ad8ece` (main untouched)  
**Plugin JAR:** `LeafAnvil-0.3.0.jar` (paper-only assembly) — SHA-256 `5b5e9169bb8c6dabb50b312eb025188ef0edb7781efc1e69dc9751ae01e80595`  
**Server:** PaperMC Folia 26.3 build 31 (`sha256 c6c4db65d72cad13f3c6b3ebb994298c787db4b71e849ce44153876b349a086e`), Java 25.0.2 (Temurin), Windows 11 Pro  
**Date:** 2026-12-21  
**Scope:** Testing only. No source changes, no plugin metadata changes, no deployment, no production access.

---

## 1. Deliverables

| Report | Status |
|---|---|
| `CRASH_RECOVERY_REPORT.md` | Complete — 6 hard-kill runs at different stages |
| `MCA_LCA_ROUNDTRIP_REPORT.md` | Complete — overworld + nether, 1816 chunks compared |
| `FOLIA_STRESS_TEST_REPORT.md` | Complete — 64 regions, 3 runs, 2 restarts, TPS/heap/disk |
| `FAILURE_INJECTION_REPORT.md` | Complete — 12/12 checks pass |
| `PHASE_4_FINAL_REPORT.md` | This document |

Test harnesses (all under `.folia-ref/`, none part of the LeafAnvil source tree):
`harness/src/TestHarnessPlugin.java` (Folia test plugin), `tests/LcaVerify.java`,
`tests/AckVerify.java`, `tests/RoundTrip.java`, `tests/FailureInjection.java`,
`tests/run_crash_suite.sh`, `tests/run_stress.sh`.

---

## 2. Results Summary

| Area | Result |
|---|---|
| **Crash recovery (hard kill during active saves)** | 6 runs (kills at 3/8/8/12/25/30 s after writes began), ~47,000 acknowledged markers total: **every acknowledged write present** on restart; **0 bad headers, 0 heal-needed, 0 unreadable chunks**; crashed worlds restart cleanly (`Done (5.8s)` / `(11.5s)`) |
| **Crash during write-without-save** | Unsaved modifications correctly not on disk; nothing falsely acknowledged; pre-existing on-disk state valid |
| **MCA→LCA→MCA round-trip, overworld** | 1287 chunks (region + entities) compared: **0 semantic differences**, 0 missing/extra, 0 decode errors; 134 chunks differ only by an all-zero `BlockLight` array normalized to absent (semantically identical); chest+sign block-entity data preserved exactly |
| **MCA→LCA→MCA round-trip, nether** | **Finding:** 529 chunks differ only by `yPos 0 → -4` and archive `minSectionY 0 → -4`; block/entity/biome content identical. Root cause: `LcaRegionWriter.transcodeFromReaderWithVersion` hard-codes `minSectionY = -4` |
| **Long-running Folia stress** | 64 regions, 3 runs, 2 hard-kill restarts: steady **TPS ~19.6–20.0** (post-restart dip 16.2–17.4, recovers), heap 1.4–3.2 GB / 4 GB, disk 141 KB→20 MB, **0 watchdog stalls, 0 LeafAnvil errors**; post-run **0 bad headers / 0 heal / 0 unreadable** over 3309 chunks |
| **Failure injection** | **12/12 pass** — ENOSPC, interrupted write, failed flush/force, failed close, permission denied, failed file creation all surface as explicit `IOException`; no silent success |

---

## 3. Findings

### 3.1 Phase 3 V-001 fix verified in practice
The use-after-close fix (closed-state enforcement, live-archive redirect, eviction pinning) held under
all Phase 4 stress and crash scenarios: no silent data loss, no corruption, no LeafAnvil errors while
evicting/redispatching across 64 regions and repeated restarts.

### 3.2 NEW FINDING (not fixed — testing-only phase): nether/end round-trip `minSectionY`
`LcaRegionWriter.transcodeFromReaderWithVersion` initializes `minSectionY = -4` and only lowers it;
it never derives `minSectionY` from the chunk's `yPos`. For dimensions whose lowest section is above
`-4` (nether and end start at `Y=0`), an MCA→LCA conversion writes an archive header with
`minSectionY = -4` and every chunk's `yPos = -4` instead of `0`.

- **Evidence:** `McaY2` on the intermediate `.mca` shows `yPos=0`; `Sb` on the re-created `.lca`
  shows `minSectionY=-4`; `NbtDiff` shows the only differing NBT key is `/yPos : 0 -> -4`; section Y
  range and all block/entity/biome/light data are identical.
- **Severity (assessment, not measured):** metadata/section-origin inconsistency for nether/end
  after LCA→MCA→LCA. Chunk content is preserved; the risk is section-coordinate/`minSectionY`
  correctness on reload, not chunk data loss.
- **Status:** reported, not fixed (Phase 4 is testing-only; fix would require explicit authorization).

### 3.3 Overworld all-zero `BlockLight` normalization
134 overworld chunks differ only by dropping an all-zero `BlockLight` array (+ `starlight.blocklight_state`).
Verified the dropped arrays were `nonzeroBytes=0`; Minecraft treats absent light as all-zero, so this
is semantically lossless. Not a defect, but noted for byte-level comparison expectations.

### 3.4 Folia 26.3 harness constraints (not LeafAnvil defects)
- `World.save(true)` (fsync flush) from a region thread stalls that region's tick in
  `MoonriseRegionFileIO.flush` on Folia 26.3; the harness uses `save(false)`.
- Console `/stop` NPEs in Folia 26.3 (`Commands.executeCommandInContext`), reproduced without the
  plugin; restarts therefore used hard kill (which is also what the crash tests require).
- `spawnEntity`/`getHighestBlockYAt` and `getChunkAt` sync-load chunks and must not be called on a
  region thread; the harness waits for ticketed chunks to load first.

---

## 4. Evidence Locations

| Artifact | Path |
|---|---|
| Crash test outputs | `.folia-ref/tests/out-crash*` (server.log, state/ack snapshots, lca-verify.txt, ack-verify.txt) |
| Round-trip logs + scratch | `.folia-ref/tests/rt-logs/`, `.folia-ref/tests/rt-scratch-*` |
| Stress samples/logs | `.folia-ref/tests/stress-out/` (samples.txt, server-run{1,2,3}.log, lca-verify.txt) |
| Failure injection | `.folia-ref/tests/fi-results.txt` |
| Harness + tools source | `.folia-ref/harness/src/`, `.folia-ref/tests/*.java`, `.folia-ref/tests/*.sh` |

All under the untracked `.folia-ref/` scratch directory; not committed, not part of the plugin.

---

## 5. Restriction Compliance

| Restriction | Status |
|---|---|
| Never access production worlds/databases | ✅ all worlds freshly generated in `.folia-ref/server` |
| Never convert production worlds | ✅ conversion only on copies under `.folia-ref/tests/rt-scratch-*` |
| Do not deploy to ZedMC | ✅ no deployment |
| Do not modify source code | ✅ `git status` shows no source changes this phase (only untracked scratch) |
| Do not modify plugin metadata | ✅ untouched |
| Do not hide failed/skipped tests | ✅ all results, including the nether finding, reported |
| Do not claim crash safety from graceful shutdown | ✅ all crash tests used hard kill; restarts were also hard-kill-driven |

---

## 6. Untested / Limitations

- No power-loss / kernel-level torn-sector test; no network filesystem.
- No live clients / real player sessions; worldgen limited to ticketed chunks.
- End dimension round-trip not run separately (same nether-class `minSectionY` issue would apply).
- POI storage not exercised (no POI-generating structures in the test chunks).
- `fsync` durability barrier behavior is unit-tested (fault injection) but not observed under a real
  hardware power cut.
- The nether round-trip metadata bug remains unfixed by design (testing-only phase).

---

## 7. Status

Phase 4 verification is complete. The V-001 fix withstood crash, stress, round-trip (overworld), and
failure-injection testing. One **new, separate** finding was identified (nether/end round-trip
`minSectionY`/`yPos` metadata) and is reported but **not fixed**. No source or metadata was changed.
Stopping after Phase 4 pending explicit approval for any further work (including a decision on whether
to authorize a fix for the nether round-trip finding).

---

**End of PHASE_4_FINAL_REPORT**