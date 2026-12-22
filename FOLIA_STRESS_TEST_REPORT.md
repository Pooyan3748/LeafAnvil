# FOLIA_STRESS_TEST_REPORT.md — Phase 4

**Repository:** LeafCraftDev/LeafAnvil @ `9f71d32`  
**Plugin JAR SHA-256:** `5b5e9169bb8c6dabb50b312eb025188ef0edb7781efc1e69dc9751ae01e80595`  
**Server:** Folia 26.3 build 31, Java 25.0.2, Windows 11 Pro, `-Xmx4G`  
**Test date:** 2026-12-21  
**Environment:** isolated `.folia-ref/server`; freshly generated world only; no production data.

---

## 1. Test Design

Harness `stress` mode (`.folia-ref/harness`), run by `.folia-ref/tests/run_stress.sh`:

- **64 regions** (`rx,rz` from -2..5, 8×8 regions), 2 ticketed chunks per region → 128 active chunks
  spread across 64 distinct regions.
- Continuous per-tick block mutations in every region (region-thread scheduled).
- `World.save(false)` on each region's owning thread every 32 rounds (per region).
- `unloadChunkRequest` every 255 rounds per region to force reload churn (plugin ticket keeps the
  chunk reloadable).
- 3 server runs with **2 hard-kill restarts** in between (restart-during-load exercised).
- Metrics sampled every 10 s from `plugins/TestHarness/metrics.txt`: server 1/5/15-min TPS
  (`Bukkit.getTPS()`), JVM heap used, total `.lca` region bytes on disk, uptime.

### Exact command

```
bash .folia-ref/tests/run_stress.sh
# internally: java -Dlca.test.mode=stress -Xmx4G -jar folia-26.3-31.jar --nogui  (3× with 2 hard kills)
```

---

## 2. Results

### 2.1 Throughput / TPS / heap / disk (sampled)

| elapsed (s) | run | mods (cumulative in JVM) | saves | TPS (1m/5m/15m) | heap MB | region bytes on disk |
|---|---|---|---|---|---|---|
| 30 | run1 | 576 | 0 | 19.60/19.60/19.60 | 3192 | 141 576 |
| 51 | run1 | 1856 | 0 | 19.79 | 2876 | 141 576 |
| 61 | run1 | 2496 | 64 | 19.81 | 2911 | 16 600 320 |
| 81 | run1 | 3776 | 64 | 19.98/19.86 | 2962 | 16 600 320 |
| 91 | run1 | 4416 | 128 | 19.98/19.88 | 3149 | 18 389 504 |
| 101 | run2 (post-restart) | 0 | 0 | 17.36 | 1779 | 18 389 504 |
| 121 | run2 | 1344 | 0 | 19.66 | 1835 | 18 389 504 |
| 152 | run2 | 3264 | 64 | 19.85 | 1613 | 19 508 736 |
| 182 | run2 | 5184 | 128 | 20.00/19.90 | 1477 | 19 520 768 |
| 192 | run3 (post-restart) | 0 | 0 | 16.16 | 1999 | 19 520 768 |
| 222 | run3 | 1920 | 0 | 19.62 | 1698 | 19 520 768 |
| 232 | run3 | 2560 | 64 | 19.71 | 2419 | 20 020 480 |

- **TPS**: steady **~19.6–20.0** during active load; dips to **16.2–17.4** for the first sample
  after each restart (world re-load/warm-up), recovering within ~10 s.
- **Heap**: 1.4–3.2 GB used against a 4 GB cap; no `OutOfMemoryError`.
- **Disk**: region bytes grew 141 KB → 20 MB across the run (write amplification from the test's
  repeated saves is expected for this synthetic load).
- **mods**: ~640 mutations per 10 s across 64 regions (≈64 mods/s) sustained.
- **saves**: 64 saves per 32-round window (per-region saves), i.e. the save path was continuously
  exercised.

### 2.2 Errors / stability

| Run | watchdog "not responded" | ERROR lines | LeafAnvil ERROR lines | "Can't keep up"/Overloaded |
|---|---|---|---|---|
| run1 | 0 | 1 (oshi registry) | 0 | 0 |
| run2 | 0 | 1 (oshi registry) | 0 | 0 |
| run3 | 0 | 1 (oshi registry) | 0 | 0 |

No Folia region watchdog stalls, no overload warnings, no LeafAnvil-attributed exceptions.

### 2.3 Post-stress integrity

`LcaVerify` over the stressed overworld region dir after the final hard kill:

```
SUMMARY files=64 badHeader=0 filesNeedingHeal=0 chunks=3309 chunksUnreadable=0
LcaVerifyExit=0
```

64 `.lca` region files, 3309 chunks, **0 bad headers, 0 needing SEC-DED/pointer healing, 0
unreadable chunks**, after 3 server runs and 2 hard-kill restarts. 155 `.lca` files total across the
dimension dirs (region + entities + nether/end); overworld size ~21 MB.

---

## 3. Failure / Retry Observations

- No "failed or retried operation" warnings from LeafAnvil were logged. The V-001 redirect/pinning
  path (storage-mediated pinning, eviction respecting active pins) was exercised by the continuous
  saves + reload churn and produced no errors.
- No LCA corruption or recovery warnings during the stress run; post-run healing found nothing to
  repair.

---

## 4. Limitations

- Single-machine, single-JVM test on local SSD; no network filesystem, no power loss.
- Synthetic block mutations (setType) rather than a real player session; no real chunk generation
  churn at the render/simulation boundary beyond the ticketed chunks.
- `World.save(true)` (fsync flush) is not usable from a region thread on Folia 26.3 without stalling
  the region tick (`MoonriseRegionFileIO.flush`), so the harness uses `save(false)`; disk fsync
  behavior is covered by the unit-level fsync tests and the crash tests, not by this stress loop.
- Metrics are sampled at 10 s resolution; brief spikes between samples may be missed.
- CPU% was not separately instrumented (TPS and heap were); disk I/O is reported as the aggregate
  region-byte growth, not per-second throughput.

---

**End of FOLIA_STRESS_TEST_REPORT**