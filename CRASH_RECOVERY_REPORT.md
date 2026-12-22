# CRASH_RECOVERY_REPORT.md — Phase 4

**Repository:** LeafCraftDev/LeafAnvil  
**Branch:** `fix/v001-archive-use-after-close` (HEAD `9f71d32`)  
**Plugin JAR:** `LeafAnvil-0.3.0.jar` — SHA-256 `5b5e9169bb8c6dabb50b312eb025188ef0edb7781efc1e69dc9751ae01e80595`  
**Server:** PaperMC Folia 26.3 build 31 (`sha256 c6c4db65…a086e`), Java 25.0.2 (Temurin), Windows 11 Pro  
**Test date:** 2026-12-20/21  
**Test-only harness:** `.folia-ref/harness/src/TestHarnessPlugin.java` (Folia plugin; not part of LeafAnvil)  
**Environment:** isolated `.folia-ref/server` — freshly generated worlds only; no production data.

---

## 1. Method

Crash recovery was tested with **abrupt process termination (SIGKILL-equivalent)**, never
graceful shutdown:

1. Start Folia 26.3 build 31 with the fixed LeafAnvil JAR + a test harness plugin on a **fresh**
   generated world (`cutest`).
2. Harness (on the global tick thread) places plugin chunk tickets, waits for chunks to load, then
   continuously modifies blocks in a 2×2-region (64×64 chunk) area and calls `World.save(false)` on
   the owning **region** threads. After each successful save it appends an **acknowledgment** line to
   `plugins/TestHarness/ack.txt`: `world X Y Z minecraft:stone_bricks <epochMs>` for a deterministic
   marker block whose material/coords it wrote.
3. At a chosen stage the orchestrator **hard-kills** the JVM:
   `taskkill`-equivalent via
   `powershell … Get-CimInstance Win32_Process … Stop-Process -Force` (SIGKILL).
4. After the kill, an independent verifier (`LcaVerify`) parses every `.lca` file (superblock /
   version / checksum / pointers / dictionary / SEC-DED healing / per-chunk NBT decode) and an
   `AckVerify` tool checks that **every acknowledged marker block is present on disk**.
5. Folia was then restarted on the crashed world to confirm it loads.

The kill clock starts **after** the harness reports `phase=loaded`, so all reported runs were killed
while the write/save loop was active.

### Exact commands

```
# one crash run (mode = save-loop | write-loop), kill N seconds after writes begin
bash .folia-ref/tests/run_crash_suite.sh save-loop 3  crash2-early
bash .folia-ref/tests/run_crash_suite.sh save-loop 12 crash2-mid
bash .folia-ref/tests/run_crash_suite.sh save-loop 25 crash2-late
bash .folia-ref/tests/run_crash_suite.sh save-loop 8  crash2-r1
bash .folia-ref/tests/run_crash_suite.sh save-loop 8  crash2-r2
bash .folia-ref/tests/run_crash_suite.sh write-loop 10 crash2-write

# independent integrity verification (all .lca files in a region dir)
java -cp <anvil-api;bit-api;tests-out> LcaVerify <world>/region

# acknowledged-write verification
java -cp <...> AckVerify <world dimension dir> <ack-before-kill.txt>

# restart on crashed world
java -Dlca.test.mode=none -Xmx3G -jar folia-26.3-31.jar --nogui
```

---

## 2. Results

### 2.1 Kill during active save loop (write + save continuously)

| Run | Kill after load | mods / saves at kill | LCA integrity | Ack writes present |
|---|---|---|---|---|
| crash2-early | 3 s | 8512 / 8511 | 9 files, badHeader=0, heal=0, chunks=4258, unreadable=0 | **8546 / 8546** |
| crash2-mid | 12 s | 8096 / 8095 | 9 files, badHeader=0, heal=0, chunks=4258, unreadable=0 | **8113 / 8113** |
| crash2-late | 25 s | 9760 / 9759 | 9 files, badHeader=0, heal=0, chunks=4258, unreadable=0 | **9769 / 9769** |
| crash2-r1 | 8 s | 8800 / 8799 | 9 files, badHeader=0, heal=0, chunks=4258, unreadable=0 | **8826 / 8826** |
| crash2-r2 | 8 s | 9992 / 9991 | 9 files, badHeader=0, heal=0, chunks=4258, unreadable=0 | **10009 / 10009** |
| crash-A (earlier) | 30 s | 1344 / 1343 | 9 files, badHeader=0, heal=0, chunks=4300, unreadable=0 | **1372 / 1372** |

**No acknowledged write was lost** in any run. **No `.lca` file failed header validation**; none
required bit-rot healing; every occupied chunk decoded.

### 2.2 Kill while modifying without saving (write-loop, no `save()`)

| Run | mods / saves | Result |
|---|---|---|
| crash2-write | 36608 / 0 | 1 region file (spawn area only), 49 chunks, badHeader=0, unreadable=0, **NO acks** (harness only acks after `save()`) |
| crash2-write2 | 36608 / 0 | same shape |

This is the expected Folia/Minecraft semantics: unsaved in-memory modifications are not on disk
until a save occurs. LeafAnvil did **not** report any of these as persisted (no acks were emitted),
and the pre-existing on-disk state remained valid.

### 2.3 Restart after crash

- Restart on the crash-A world: `Done (5.772s)`, all 3 worlds attached, no corruption/exception.
- Restart on the crash2-late world: `Done (11.542s)`; only unrelated network (`discovery.minecraftservices.com`
  timeout) and `oshi` registry warnings.

---

## 3. What was checked per `.lca` file (LcaVerify)

- Superblock magic / format version / `minSectionY` / `regionX,Z` / checksum (`isChunkGeneratedInFile`
  parses and validates the header).
- `LcaRegionReader.healRegionBitRot` over a copy: SEC-DED pointer healing, slab reverse-scan
  reconstruction, chunk-header SEC-DED healing — reported counts (all 0 in these runs).
- Occupied chunk pointers (all 1024 slots scanned): count + per-chunk NBT decode (`readChunkFromFile`).

Result across all crash runs: **badHeader=0, filesNeedingHeal=0, chunksUnreadable=0**.

---

## 4. Limitations / Untested

- The crash was a hard process kill of a **single JVM** on local SSD; power-loss / OS-level cache
  drop (true torn sector writes) was not simulated (the unit-level SEC-DED/torn-footer tests in
  `LcaFaultInjectionAndEdgeCaseTest` cover the archive-level cases synthetically, and pass).
- "Acknowledged" = the harness called `World.save(false)` after writing a marker; Folia/Moonrise
  schedules the write to its I/O threads and returns, so the ack means "save dispatched", not
  "fsync completed". The absence of a single lost ack across 6 runs (~47,000 acked markers total)
  shows the committed state was recoverable in practice; it is not a proof against an
  fsync-level torn write, which LeafAnvil's SEC-DED/footer recovery is designed to detect/heal.
- No client connections; chunk generation was ticketed but not player-driven.
- The `World.save(true)` variant stalls a region thread in Folia 26.3 (`MoonriseRegionFileIO.flush`
  waits on its own I/O while holding the region tick), so the harness uses `save(false)`; this is a
  Folia API usage constraint of the test harness, not a LeafAnvil behavior.

---

**End of CRASH_RECOVERY_REPORT**