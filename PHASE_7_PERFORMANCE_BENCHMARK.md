# PHASE_7_PERFORMANCE_BENCHMARK.md

**Phase:** 7 — Realistic MCA baseline vs LeafAnvil performance comparison (testing only)
**Baseline:** V-001 fix `9f71d32`, section-origin fix `ad59c6b` (branch `fix/nether-roundtrip-minsectiony`)
**Plugin JAR:** `LeafAnvil-0.3.0.jar`, SHA-256 `5b597089c7678e149f02527787c5be0eeaebbeeafec4f89b8ccb68eea00ff75f` — verified before every run
**Server:** Folia 26.3 build 31, Java 25.0.2, Windows 11 Pro, 20 logical CPUs, 32 GB RAM
**Test date:** 2026-12-22
**World input:** fresh copies of the 1 GB ZedMC world copy (`.folia-ref/p6/pristine`), one `.mca` baseline and one fully-converted `.lca` (`.folia-ref/p7/bench*-mca` / `bench*-lca`)

No source change; nothing deployed; production world not touched. Each run used a fresh world copy so no
run inherited another run's generated chunks.

---

## 1. Method

Harness: `.folia-ref/harness/src/Phase7Harness.java` (`realistic` mode), a test-only Folia plugin.
Per run (180 s, after server start):

- All three dimensions loaded (`overworld`, `the_nether`, `the_end`).
- 8 platforms per dimension (24 chunks total) held by plugin chunk tickets, spread across regions.
- Workload every 20 ticks (1 s): 4 block edits per platform (16,000+ edits per run) from an 8-material
  palette, plus a mob spawn attempt every 3rd round (capped `entityCount < 200`).
- **Saves only on a natural interval**: `World.save(false)` once per 1200 wall-clock ticks (every 60 s),
  from the global region scheduler — the equivalent of the normal autosave cadence, **not**
  save-after-every-edit. 6 saves per 180 s run.
- Identical JVM flags and world copies for all runs (`java -XX:+UseG1GC -Xms2G -Xmx4G`).

Metrics:

- **Region tick time** — `Bukkit.getServer().getAverageTickTime()` sampled from a per-tick task on each
  platform's region. Folia stubs `getTickTimes()` (empty array), and `getAverageTickTime()` returns 0
  outside a region tick; inside a region tick it returns that region's **5-second rolling average tick
  time** in nanoseconds (`MinecraftServer.getAverageTickTimeNanos` → `TickRegionData.getTickReport5s` →
  `timePerTickData().segmentAll().average()`). This is the only server-reported per-region MSPT signal
  available on Folia.
- **Callback period** — spacing between consecutive per-tick region callbacks (should be ~50 ms at 20
  TPS); shows scheduling pressure, not tick work.
- **Save latency** — wall time of each `World.save(false)` call.
- **TPS** — `Bukkit.getServer().getTPS()` (1m/5m/15m values at end).
- **Heap** — `Runtime.totalMemory - freeMemory`.
- **OS CPU% and working set** — sampled once per second from `Get-Process` on the real Folia JVM
  (largest `java.exe`) for one run per arm (the server's own `oshi` counters are broken on this host:
  `HkeyPerformanceDataUtil ... Perflib 009`).
- **Disk I/O bytes** — *not available*: `Win32_Process.ReadTransferCount/WriteTransferCount` returned 0
  on this host for the JVM. Not estimated.

Storage sizes measured with `du -sh` after conversion.

## 2. Results

### 2.1 All runs

| Run | Format | Region tick avg ms | p50 | p95 | p99 | max | save avg ms | heap MB | TPS (1m/5m) |
|---|---|---:|---:|---:|---:|---:|---:|---:|---|
| `mca-baseline`  | MCA | 0.973 | 0.703 | 1.545 | 7.757 | 43.0 | 3.807 | 1196 | 20.00 / 19.95 |
| `mca-baseline2` | MCA | 2.494 | 0.599 | 8.016 | 30.259 | 205.6 | 0.744 | 977 | 20.00 / 19.46 |
| `mca-baseline3` | MCA | 0.921 | 0.587 | 1.911 | 6.104 | 35.9 | 0.954 | 1773 | 20.00 / 19.94 |
| `mca-baseline4` | MCA | 2.246 | 0.630 | 5.963 | 41.545 | 131.6 | 2.378 | 1050 | 20.00 / 19.64 |
| `lca-leafanvil`  | LCA | 3.522 | 0.833 | 10.173 | 37.309 | 620.6 | 2.200 | 1595 | 20.00 / 19.52 |
| `lca-leafanvil2` | LCA | 0.775 | 0.488 | 1.545 | 7.353 | 36.4 | 3.880 | 1285 | 20.00 / 19.94 |
| `lca-leafanvil3` | LCA | 3.409 | 0.538 | 6.892 | 46.458 | 542.5 | 1.800 | 1367 | 20.00 / 19.42 |

### 2.2 Summary statistics (Mann-Whitney not applied; n is tiny)

| Metric | MCA median (min–max), n=4 | LCA median (min–max), n=3 |
|---|---|---|
| Region tick avg ms | 1.609 (0.921–2.494) | 3.409 (0.775–3.522) |
| Region tick p50 ms | 0.615 (0.587–0.703) | 0.538 (0.488–0.833) |
| Region tick p95 ms | 3.937 (1.545–8.016) | 6.892 (1.545–10.173) |
| Region tick p99 ms | 19.008 (6.104–41.545) | 37.309 (7.353–46.458) |
| Save latency avg ms | 1.666 (0.744–3.807) | 2.200 (1.800–3.880) |
| Heap MB (end) | 1123 (977–1773) | 1367 (1285–1595) |
| Callback period p50 ms | 47.86 (47.30–49.72) | 49.64 (47.28–50.00) |
| TPS (1m) | 20.00 in all runs | 20.00 in all runs |

**The two configurations' ranges overlap completely** for every metric (`avg` 0.92–2.49 ms vs
0.78–3.52 ms; `p95` 1.55–8.02 vs 1.55–10.17; `p99` 6.1–41.5 vs 7.4–46.5; `save` 0.74–3.81 vs
1.80–3.88; `heap` 977–1773 vs 1285–1595). Both configurations show the same bimodal pattern — a
"fast" run (avg 0.78–0.97 ms) and a "slow" run (avg 2.2–3.5 ms). **No metric separates MCA from
LCA beyond run-to-run noise.**

### 2.3 Why the bimodality: run-to-run machine variance, not the format

- No server-side indicator distinguishes the runs: **0** `Can't keep up` / `Overloaded` lines in any
  of the 7 run logs; TPS 20.00 in every run's 1-minute sample.
- The slow runs are not correlated with format: the slow MCA run (`mca-baseline2`, 2.494 ms) and the
  slow LCA runs (`lca-leafanvil` 3.522, `lca-leafanvil3` 3.409) sit in different positions of the
  run sequence (A-B-A-B-A-B-A), and one LCA run (`lca-leafanvil2`, 0.775 ms) is the fastest of all 7.
- The "5-second rolling average" metric is sampled 80k+ times but each sample is a smoothed window;
  the per-run difference is dominated by a handful of multi-hundred-ms stall events (max 36–621 ms)
  that appear in both arms.
- The cause of the slow runs was not identified. Startup/load time was similar in every run and no
  server-side warning appeared; the workstation is a general-purpose desktop whose background load
  was not captured during the runs (only the one-per-second CPU sample for `mca-baseline4` and
  `lca-leafanvil3`), so background load is a plausible but unmeasured source. This is why no claim of
  a real difference is made.

### 2.4 OS-level CPU and memory (one sampled run per arm)

| Sample | n | CPU mean | CPU median | CPU p95 | CPU max | Working set mean | Working set max |
|---|---:|---:|---:|---:|---:|---:|---:|
| MCA (`mca-baseline4`) | 158 | 23.9 % | 6.1 % | 70.4 % | 389 % | 2453 MB | 2540 MB |
| LCA (`lca-leafanvil3`) | 164 | 17.8 % | 4.6 % | 42.4 % | 384 % | 2476 MB | 2545 MB |

CPU% is `100 × Δ(process CPU time)/Δwall` on a 20-logical-CPU machine (the JVM can exceed 100 % when
many region threads are busy). Working set is essentially identical (2.45 vs 2.48 GB). With n=1 per
arm and the bimodal noise above, this is consistent with "no detectable difference", not with a claim
that LCA uses less CPU.

Disk I/O byte counters were unavailable on this host (see §1).

### 2.5 Storage (same pristine source, conversion without `.bak`)

| Dimension | MCA region | LCA region | Ratio |
|---|---:|---:|---:|
| overworld | 715 MB | 239 MB | 3.0× |
| the_nether | 56 MB | 21 MB | 2.7× |
| the_end | 155 MB | 28 MB | 5.5× |
| **total** | **926 MB** | **288 MB** | **3.2×** |

(Phase 6 measured a further ~7.4× on the migrated overworld subset; these are whole-directory sizes
after full conversion with backups disabled, so they are directly comparable.)

### 2.6 Save behaviour check

The benchmark's `World.save(false)` calls did write to disk in both arms: after the runs, 84 region
files in the MCA world and 83 region files in the LCA world had fresh mtimes at the end-of-run time.
Both formats therefore performed real saves during the measurement.

## 3. Conclusion

**Performance: no measurable difference between Folia 26.3 MCA baseline and Folia + LeafAnvil under
this realistic workload.** The benchmark cannot resolve a difference: the per-run variance
(0.78–3.52 ms region tick average) is larger than any difference between the median of the two arms,
and the ranges overlap completely. TPS was 20.00 in every run, there were no overload warnings, save
latency was 0.7–3.9 ms in both arms, and OS CPU/memory were indistinguishable.

The storage effect is clear and in LeafAnvil's favour: **~3.2× smaller world on disk** after full
conversion (926 MB → 288 MB).

This is the honest reading of the evidence: **no regression detected, and no speed-up claimed.**

## 4. Limitations and skipped items

- **n = 4 MCA / 3 LCA runs of 180 s each** on a shared workstation; the variance is large enough that
  a small real difference (e.g. ±1 ms MSPT) could not be detected. A tighter comparison would need
  more repetitions on an otherwise-idle machine.
- **CPU% and disk I/O**: `oshi` on this host fails (`Perflib 009`), and `Win32_Process` byte counters
  read 0, so disk I/O bytes are not available; CPU% comes from PowerShell `Get-Process` sampling
  (1 s resolution) for one run per arm only.
- **No real players.** Platforms are held by plugin chunk tickets; no client connects, so no chunk
  streaming, player movement, or entity AI load beyond the harness's simple mob spawns. The workload
  is realistic in edit/save cadence but not a player-driven simulation.
- **Save latency** measures the `World.save(false)` call return time (enqueueing/async save kick-off),
  not the completion time of the background save queue; `save(true)` (fsync) is not usable from a
  region thread on Folia without stalling (Phase 4 finding).
- **No stress scenario** (save-after-every-edit) was run in Phase 7; the Phase 4/6 stress numbers still
  stand for that regime.
- The world is a real server world copy but exercised on this workstation, not the production host.

## 5. Verdict

**Performance benchmark: PASS — no regression attributable to LeafAnvil; storage 3.2× smaller.**
Measurement precision is insufficient to claim a speed difference either way; this is stated as a
limitation, not hidden.
