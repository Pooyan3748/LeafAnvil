# PHASE_2C_VERIFICATION_REPORT.md: Independent Re-Verification of V-001..V-007

**Repository:** LeafCraftDev/LeafAnvil  
**Commit SHA:** 55dbf574340280abb3f901d7baebf7fef7859bfe (`55dbf57`, Merge pull request #18 from LeafCraftDev/0.3.0)  
**Date:** 2026-12-19  
**Environment:** Windows 11, JDK 25.0.2 (Temurin LTS 25.0.2), Gradle 9.8.2 (cached distribution)  
**Folia reference:** PaperMC/Folia `ver/26.3.x` @ `78a3f6279967dbc6dc26f7683e29ab7c35106861` (Folia 26.3 build 31, sha256 `c6c4db65d72cad13f3c6b3ebb994298c787db4b71e849ce44153876b349a086e`)  
**Paper baseline (from Folia gradle.properties `paperRef`):** `017191b1a7876578c3f0ad31c424149a3937e3bb`

---

## 0. Headline Correction to Phase 2B

**Phase 2B classified V-001 as FALSE POSITIVE. That classification was WRONG.**

This re-verification **reproduced** a deterministic, silent data-loss path in the LRU eviction
lifecycle:

- A writer that holds an `LcaLiveArchive` reference (directly via `getOrOpenRegion()`, or indirectly
  through an open `getChunkDataOutputStream()` stream) and is overtaken by LRU eviction of that
  archive **gets a successful return value (`saveChunkCoW` returns `193`, no exception) while the
  chunk is NOT persisted to disk.**
- Root cause: `LcaRegionWriter.LcaLiveArchive.close()` sets `channel = null` (line 3275), and
  `writeChannelRange()` (line 1787-1790) and `persistPointerAndSecDed()` (line 1818-1821) both
  **silently `return`** when `channel == null || !channel.isOpen()`. The archive remains usable as
  an object, its synchronized methods still run, the in-memory buffer/pointer table is updated,
  but no bytes reach the `FileChannel`.
- The `synchronized` methods I cited in Phase 2B DO provide mutual exclusion between threads, but
  they do **not** protect against use-after-close; `synchronized` merely serializes the racing calls
  and the closed state silently swallows the write.

**Reproduction (executed, not hypothetical):**

Test file added: `api/anvil-api/src/test/java/io/github/dailystruggle/anvil/LcaEvictionUseAfterCloseTest.java`

```
LcaEvictionUseAfterCloseTest > Stream held across LRU eviction: does close() persist the chunk? FAILED
LcaEvictionUseAfterCloseTest > Two threads: eviction thread closes archive while writer thread saves into it FAILED
380 tests completed, 2 failed, 3 skipped
```

Exact stdout (unedited from JUnit XML, 3 consecutive runs — identical):

```
[LcaEvictionUseAfterCloseTest] chunk (0,0) exists after stream-close post-eviction: false
[LcaEvictionUseAfterCloseTest] file r.0.0.lca size: 10504
[LcaEvictionUseAfterCloseTest] concurrent writer saveChunkCoW returned: 193, error: null
[LcaEvictionUseAfterCloseTest] chunk (0,0) exists after concurrent eviction+save: false
```

Exact failure assertions:

```
LcaEvictionUseAfterCloseTest.java:118 streamHeldAcrossLruEviction:
  "Chunk written through a stream that was closed after the archive was evicted must not be silently lost ==> expected: <true> but was: <false>"
LcaEvictionUseAfterCloseTest.java:174 concurrentEvictionAndWriterOnSameArchive:
  "Concurrent eviction thread closed the archive while the writer thread saved a chunk; saveChunkCoW returned success but the chunk was silently lost ==> expected: <true> but was: <false>"
```

Run command:

```
GRADLE=/c/Users/pooya/.gradle/wrapper/dists/gradle-9.8.2-bin/8wepis63pzuhrlfaiy04bagwu/gradle-9.8.2/bin/gradle
$GRADLE :anvil-api:test --tests "io.github.dailystruggle.anvil.LcaEvictionUseAfterCloseTest" --console=plain
```

**Scope / reachability caveat:** The reproduction is at the `LcaRegionFileStorage` /
`LcaLiveArchive` API layer (single JVM, deterministic, single and two-thread). It was NOT
reproduced on a live Folia 26.3 server (no live client / region churn test was executed).
Reachability in production depends on whether two different threads can hold an archive
reference for the same region across an eviction (default `maxOpenWriteArchives = 128` per
storage folder; eviction triggers only when more than 128 regions are simultaneously open).
The in-tree production path `RegionFileStorage.write(ChunkPos, CompoundTag)` opens the stream
and closes it within one method call, so the race window is the duration of that write.

---

## 1. Verification Method

- Re-read every cited source file directly at commit `55dbf57` (line numbers in Phase 2B were
  sometimes off by 3-7 lines; corrected below).
- Verified the `synchronized` monitor objects: every `synchronized` method/block on
  `LcaLiveArchive` is `synchronized (this)` on the archive instance; `TrackedChunkColumn` methods
  are `synchronized (this)` on the column instance; `dirtyChunkLru` is guarded by
  `synchronized (dirtyCacheLock)` (checked all 18 references).
- Verified compound operations on `ConcurrentHashMap` usage (not just single calls).
- Verified the atomic guard on `LcaPreEncodingOutputStream` over the whole write lifecycle.
- Downloaded and inspected real Folia 26.3 build 31 (verified SHA-256) and disassembled
  `ServerLevel.class`, `MinecraftServer.class`, `RegionizedServer.class`, `SaveAllCommand.class`
  with `javap -p -c` to establish the actual `WorldSaveEvent` publisher thread.
- Ran the existing `:anvil-api:test` suite (380 tests, 3 skipped, 2 failed = the two new
  reproduction tests) and attempted an isolated Folia 26.3 + LeafAnvil 0.3.0 smoke boot.

---

## 2. V-001 — LRU cache eviction vs archive write/close — **REPRODUCED (data loss)**

### 2.1 Confirmed source facts (commit 55dbf57)

`api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionFileStorage.java`:

- Line 168-171: `regionCache` is `ConcurrentHashMap<Long, LcaLiveArchive>`; `recentRegionKeys` is
  `ConcurrentHashMap.newKeySet()`; `regionEvictionQueue` is `ConcurrentLinkedQueue<Long>`.
- Lines 855-858: cached lookup `regionCache.get(key)` → `recentRegionKeys.add(key)` → return
  `cached` (no lease / pin / refcount).
- Lines 919-947: publish `regionCache.put(key, result)`; eviction loop:
  - 923: `while (regionCache.size() > maxOpenWriteArchives && scans++ < maxScans)`
  - 939: `LcaLiveArchive evicted = regionCache.get(eldestKey);`
  - 942: `closeArchiveQuietlyWithCompaction(evicted);` → 1004-1027 → `closeArchiveWithCompaction`
    → 1018 `archive.compactIfFragmented(...)` (synchronized) → 1024 `archive.closeWithoutForce()`
    (synchronized) / 1022 `archive.close()` (synchronized).
  - 944: `regionCache.remove(eldestKey, evicted);`
- Line 149: `DEFAULT_MAX_OPEN_WRITE_ARCHIVES = DEFAULT_MAX_OPEN_REGIONS` (= 128 default, line 51-52).
- Lines 467-471: `getChunkDataOutputStream(int chunkX, int chunkZ)` → `getOrOpenRegion(..., true)`
  → `archive.getChunkDataOutputStream(rx, rz)` — the returned stream holds the archive reference in
  its anonymous `OutputStream` closure until `close()`.

`api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionWriter.java`:

| Line | Method | Synchronization | Monitor |
|---|---|---|---|
| 3205 | `public synchronized void flush()` | yes | `this` (archive) |
| 3228 | `public synchronized void closeWithoutForce()` | yes | `this` |
| 3255 | `public synchronized void close()` | yes | `this` |
| 3369 | `public synchronized int saveChunkCoW(...)` | yes | `this` |
| 3406 | `public synchronized int commitPreEncodedChunkCoW(...)` | yes | `this` |
| 2967 | `public synchronized int saveChunkNbtBuffer(...)` | yes | `this` |
| 3032 | `public synchronized boolean compactIfFragmented(...)` | yes | `this` |
| 3044 | `public synchronized void compact()` | yes | `this` |
| 2886 | `public DataOutputStream getChunkDataOutputStream(int,int)` | no | local buffer only |
| 1736 | `synchronized void attachOpenChannel(...)` | yes | `this` |
| 1746 | `synchronized void bindBackingFile(...)` | yes | `this` |

Critical non-obvious details (the reason Phase 2B's FALSE POSITIVE was wrong):

- **Line 3271-3277 (`close()` finally block):**
  ```java
  if (channel != null) {
      try { channel.close(); } finally { channel = null; }
  }
  ```
  `channel` is a plain (non-volatile) `FileChannel` field (line 801).
- **Lines 1787-1790 (`writeChannelRange`):**
  ```java
  private void writeChannelRange(long fileOffset, byte[] src, int srcOffset, int length) throws IOException {
      if (channel == null || !channel.isOpen() || length <= 0) {
          return;   // <-- SILENT NO-OP
      }
  ```
- **Lines 1818-1821 (`persistPointerAndSecDed`):**
  ```java
  private synchronized void persistPointerAndSecDed(int chunkIdx) {
      if (channel == null || !channel.isOpen()) {
          return;   // <-- SILENT NO-OP
      }
  ```
- In `headerOnlyChannelMode` (line 802; set for newly bound archives at line 1772 when
  `activeEndSlab == slabPoolBaseSlab`), `writeSlabBytes` (line 5119-5158) and `writeFooterCanary`
  (5191-5211) route all persistence through `writeChannelRangeUnchecked` → `writeChannelRange`.
  With `channel == null`, every disk write is dropped while `commitPreEncodedChunkCoW` returns
  `payload.length` (line 3486).
- `commitPreEncodedChunkCoW` (line 3406) has no check for a closed channel; `isChannelOpen()`
  (line 1710) exists but is not consulted by the write path.
- `dirty` is a `volatile boolean` (line 808) and is mutated in `commitPreEncodedChunkCoW` (3411)
  and `flush` (3219) without common lock ordering with `close`'s `channel = null` write (only the
  `synchronized` methods serialize them — see next paragraph).

### 2.2 Why mutual exclusion did NOT save it

`saveChunkCoW` / `commitPreEncodedChunkCoW` / `close` are all `synchronized` on the same archive
instance, so the two threads do not run those method bodies simultaneously. But:

1. Thread W (writer) enters `commitPreEncodedChunkCoW` while the archive is still open, is
   scheduled out (or writes to channel), and thread E (eviction) runs `close()` first: E sets
   `channel = null` and closes it, then releases the monitor. W then continues in a later call
   (or in the same `saveChunkCoW` after obtaining the monitor): `channel == null` → every
   `writeChannelRange` is a silent no-op → `commitPreEncodedChunkCoW` still returns
   `payload.length` (193 in the test).
2. For the **stream** variant: `getChunkDataOutputStream` returns a stream whose `close()` calls
   `saveChunkNbtBytes` → `saveChunkNbtBuffer` (synchronized) on the *archive object* captured when
   the stream was created — i.e. after eviction, the old (closed) archive object is used. The
   stream's close succeeds; the write is silently lost.
3. Thread E can also replace the cache entry with a *new* archive instance for the same region
   (re-opened later), so the stale writer's writes are not even visible to a subsequent
   `getOrOpenRegion()` for that region.

### 2.3 Why the Phase 2B claim ("all methods synchronized → no race") was wrong

- `synchronized` protects *mutual exclusion*, not *liveness of the resource across object
  lifetime*. The archive object outlives its `FileChannel`; a stale reference is a use-after-close.
- The `ConcurrentHashMap`/`ConcurrentLinkedQueue` operations are individually atomic, but the
  compound sequence `get → close → remove` is not atomic with respect to a concurrent
  `getOrOpenRegion`/stream user. The map-level atomicity is irrelevant to the
  "reference escapes the cache before close" problem.

### 2.4 Classification

**V-001: REPRODUCED** (deterministic tests, 3/3 runs identical; 380-test suite: 2 failed = these
two). Not observed on a live Folia server (no live region-churn test run). Reachability in
production requires the server to hold >128 open region archives in one storage folder
(default `DEFAULT_MAX_OPEN_REGIONS=128`) or an explicit `closeRegion()`/`storage.close()` while a
write is in flight.

---

## 3. V-002 — WorldSaveEvent threading context — **Source-level RESOLVED (assumption refuted)**

### 3.1 Folia 26.3 actual `WorldSaveEvent` publication (disassembled from Folia 26.3 build 31)

`javap -p -c net/minecraft/server/level/ServerLevel.class`:

```
public void saveIncrementally(boolean);
  0: iload_1
  1: ifeq          28
  4: invokestatic  org/bukkit/Bukkit.getPluginManager()
  7: new           org/bukkit/event/world/WorldSaveEvent
 11: aload_0
 12: invokevirtual ServerLevel.getWorld
 15: invokespecial WorldSaveEvent.<init>(World)
 18: invokeinterface PluginManager.callEvent(Event)
 23: aload_0
 24: iconst_0
 25: invokevirtual ServerLevel.saveLevelData(boolean)
 28: return
```

```
public void save(ProgressListener, boolean, boolean, boolean);
  ...
  6: iload_3
  7: ifne          73
 10: new           org/bukkit/event/world/WorldSaveEvent
 15: invokespecial WorldSaveEvent.<init>(World)
 21: invokevirtual WorldSaveEvent.callEvent()
```

So in Folia 26.3 the event is published from exactly two methods: `ServerLevel.save(...)`
(unless `noSave`) and `ServerLevel.saveIncrementally(boolean doFull)` (only if `doFull == true`).

### 3.2 Who calls them, on which thread

`javap -p -c net/minecraft/server/MinecraftServer.class` (`tickServer`, bytecode offset 675):

```
641: aload 16
643: invokevirtual ServerLevel.paperConfig
...
658: aload 16
660: aload  7               // TickRegions.TickRegionData region parameter
662: ifnonnull 674
665: iload  14              // fullSave
667: ifeq   674
670: iconst_1
671: goto   675
674: iconst_0
675: invokevirtual ServerLevel.saveIncrementally(Z)V
```

- `tickServer(startTime, scheduledEnd, targetBuffer, region)` is invoked ONLY from
  `TickRegions$ConcreteRegionTickHandle.tickRegion(...)`:
  `MinecraftServer.getServer().tickServer(..., this.region)` (Folia patch `base.patch`
  line 6197; class is `TickRegions`/`RegionScheduleHandle` region tick handle).
- `ConcreteRegionTickHandle.tickRegion` runs on an EDF **region scheduler thread**
  (`TickRegionScheduler$RegionScheduleHandle.runTick` ← `EDFSchedulerThreadPool$TickThreadRunner`).
- On those region threads `region` is non-null ⇒ the computed argument is `region == null && fullSave`
  = **`false`** ⇒ `WorldSaveEvent` is **not** fired on the Folia periodic autosave path.
- `globalTick(long)` (the global region tick thread) did not call `tickServer` (confirmed by
  searching the disassembly).

`ServerLevel.save(...)` callers in compiled `MinecraftServer`:

- Only `MinecraftServer.saveAllChunks(boolean, boolean, boolean, boolean)` (offset 95) calls
  `ServerLevel.save(null, flush, noSave, close)`.
- `saveAllChunks` is reachable via `saveEverything(...)` — called only from
  `SaveAllCommand` (`save-all` console/server command), and via the shutdown path.
- `/save-all` from console executes in `RegionizedServer.globalTick` →
  `DedicatedServer.handleConsoleInputs` (stack trace captured from the live test boot:
  `RegionizedServer.globalTick(RegionizedServer.java:248)` →
  `RegionizedServer$GlobalTickTickHandle.tickRegion(RegionizedServer.java:186)` →
  `TickRegionScheduler$RegionScheduleHandle.runTick` → `EDFSchedulerThreadPool$TickThreadRunner`)
  ⇒ **the global tick thread**, not a region thread.
- `CraftWorld.save(boolean)` (`paper-server/.../CraftWorld.java:1195-1205`) calls
  `this.world.save(null, flush, false)` from whatever thread invokes Bukkit's `World.save()`
  (no region-thread check in the bytecode).
- Folia shutdown (`RegionShutdownThread.run()` in `base.patch` lines 1250-1317) calls
  `saveRegionChunks` (chunk-holder save, not `ServerLevel.save`), `saveLevelData` directly, and
  `MinecraftServer.saveGlobalData(true)` — i.e. **WorldSaveEvent is not fired on the Folia
  shutdown save path either**.

### 3.3 LeafAnvil handler trace (commit 55dbf57)

- `resource/LeafAnvil/leafanvil-paper/src/main/java/net/leaf/anvil/paper/PaperLeafAnvilPlugin.java`
  lines 515-520: `@EventHandler(priority = MONITOR) onWorldSave(WorldSaveEvent)` →
  `runtime.flushWorld(event.getWorld().getName())` — no scheduler routing, runs on the thread that
  published the event.
- `resource/LeafAnvil/leafanvil-common/src/main/java/net/leaf/anvil/common/LeafAnvilRuntime.java`
  lines 521-530: `flushWorld` → `getSession(worldName)` (ConcurrentHashMap `worldSessions`, line 76,
  452-456) → `session.flush()`.
- `LcaRegionFileStorage.LcaWorldStorageSession.flush()` (lines 1399-1403) → each of
  `voxelStorage/entityStorage/poiStorage.flush()` → `LcaRegionFileStorage.flush()` lines 1094-1107:
  `new ArrayList<>(regionCache.values())` snapshot, then `archive.flush()` per archive
  (`synchronized` at LcaRegionWriter.java:3205; checks `dirty`, writes footer, optional
  `channel.force(false)` only if `-Dleafanvil.fsync=true`, calls
  `LcaRegionReader.invalidateFileCache(backingFile)`).
- Does `flushWorld()` access or modify region-owned (Bukkit/NMS/Moonrise) state outside ownership
  context? **No.** It touches only LeafAnvil's own `LcaRegionFileStorage` per-world session
  (`regionCache`, `LcaLiveArchive` objects) and `LcaRegionReader`'s static `FILE_HEADER_CACHE`
  (`ConcurrentHashMap`, `LcaRegionReader.java:2239-2242`). No NMS `ServerLevel`/`LevelChunk`
  objects are read or written.

### 3.4 Classification

**V-002 revised: the "WorldSaveEvent fires on a region thread on Folia autosave" premise is
REFUTED by Folia 26.3 source/bytecode.** On Folia 26.3:

- Periodic autosave never publishes `WorldSaveEvent` (the `doFull` argument is forced `false` on
  the region tick thread).
- `/save-all` publishes it on the global tick thread; `World.save()` publishes it on the caller's
  thread.
- The LeafAnvil handler runs on the publisher's thread without scheduler routing, but only touches
  LeafAnvil-owned synchronized structures (no region-owned state).
- **No data-loss path was demonstrated.** Residual observation: handler is not routed through
  `GlobalRegionScheduler`/`RegionScheduler`; on the `/save-all` path this is acceptable (global
  tick thread is the global region thread); on a plugin-called `World.save()` from a region thread
  the handler would run on a region thread — still only touching LeafAnvil structures.

**Classification: UNVERIFIED as a data-integrity vulnerability** (no failure demonstrated); the
source-level facts above are CONFIRMED.

---

## 4. V-003 — `LcaInMemoryChunkCoordinator` / `TrackedChunkColumn` — FALSE POSITIVE

Confirmed facts (commit 55dbf57,
`resource/LeafAnvil/leafanvil-common/src/main/java/net/leaf/anvil/common/LcaInMemoryChunkCoordinator.java`):

- Shared maps are concurrent: `activeChunks` (line 108), `pendingChunkLoads` (109),
  `inFlightChunkKeys` (111), `dirtyOverlayChunkKeys` (114), `regionFences` (115),
  `playerSessions` (116), `worldStorageBindings` (218), `agentSectionIndex` (219),
  `flushingDirtyChunks` (223).
- `dirtyChunkLru` is a plain `LinkedHashMap` (lines 221-222) guarded by
  `synchronized (dirtyCacheLock)`: all 18 references at lines 1509, 1534, 1603, 1656, 1668, 1679,
  1688, 1715, 1717, 1731, 1740, 1745, 1749, 2220, 2222, 2224, 2238, 2240 are inside
  `synchronized (dirtyCacheLock)` blocks — verified by reading each site. Exception to check:
  lines 2237-2240 are inside a `synchronized (dirtyCacheLock)` block opened at 2237 — confirmed.
- `TrackedChunkColumn` (class line 456): fields are `volatile`; mutators are `synchronized (this)`:
  `markSectionMutated` (573), `installFlushedColdChunkFrame` (582), `moonriseSynchronizer` (639),
  `setMoonriseSynchronizer` (652), `recordDirtyVoxel` (682), `mutateVoxel` (702);
  `ensureBaselineSecDed64` double-checked with `synchronized (this)` (604).
- `LcaSectionBacking` (`api/anvil-api/.../LcaSectionBacking.java`): mutators are `synchronized`
  (`recordDirtyVoxelSynchronized` 979, `setAndGetPreviousStateIdSynchronized` 1029,
  `applySectionBlockUpdates` 1116, `applyPackedOverlayEntries` 1139, `beginCompactionSnapshot`
  1884; overlay table `put` 3366/3581); shared counters `volatile`/`AtomicInteger`/`AtomicLongArray`.
- `attachChunkColumn` (972-1073) is not synchronized, but its only shared writes are
  `pendingChunkLoads.remove(key)` (1070) and `activeChunks.put(key, column)` (1071) on concurrent
  maps, after the new column is fully constructed. A same-key double attach could last-writer-win,
  but this is called on the chunk-load handler (owning region thread) — not demonstrated to race.

**Classification: FALSE POSITIVE** (for concurrent corruption). Residual minor observation:
`attachChunkColumn` same-key double attach is last-writer-wins; `markChunkUnloaded` vs concurrent
attach ordering not demonstrated.

---

## 5. V-004 — Moonrise/C2ME `LcaPreEncodingOutputStream` close — FALSE POSITIVE

Confirmed facts:

- `resource/LeafAnvil/leafanvil-common/src/main/java/net/leaf/anvil/common/NmsRegionStorageInterceptor.java`
  lines 74-123: `LcaPreEncodingOutputStream` extends `OutputStream`; `closed` is an `AtomicBoolean`
  (line 77); `write()` (94, 100) appends to a **local** `buf`/`count`; `close()` (110-122):
  ```java
  public void close() throws IOException {
      if (!closed.compareAndSet(false, true)) { return; }
      if (count > 0 && !LcaRegionFileStorage.containsDirectCoWCommittedMarker(buf, 0, count)) {
          byte[] preEncodedSlab = handle.storage().encodeChunkNbtForRegionSlab(
                  handle.regionX(), handle.regionZ(), buf, 0, count);
          if (preEncodedSlab != null && preEncodedSlab.length > 0) {
              rawOut.write(preEncodedSlab);
          }
      }
      rawOut.flush();
  }
  ```
  Only the first closer runs the encode+write; a second closer returns immediately. The buffer is
  not shared. Guard covers the entire write lifecycle (CAS at the top of close, before any
  encode/write).
- `NmsRegionStorageInterceptor` line 303-306: `outWrapper` proxy wraps `os` in a
  `BufferedOutputStream(LcaPreEncodingOutputStream)`.
- Encoder (`api/anvil-api/.../LcaStreamingNbtEncoder.java` `encodeChunkSlab`/`encodeStreamedChunk`)
  runs on the caller thread (C2ME worker) and calls:
  - `archive.registerOrGetBlockStateId(canonical)` (LcaRegionWriter 4606-4612): fast path reads
    `ConcurrentHashMap blockStateToId`; slow path is `registerNewBlockStateId` synchronized
    (4614) — thread-safe, but calls `ensureDictSegmentCapacity`/`flushDictSegment` which write
    dict segments to channel/buffer outside the archive monitor? They are synchronized methods
    on the archive (4614 has `synchronized`, and `flushDictSegment` 4939 is synchronized; the
    monitor is the same `this`). OK.
  - `archive.buildGlobalStatePackedLightV1()` (line 896-898) → `LcaV3Codec.buildStatePackedLightV1(idToBlockState)`
    (LcaV3Codec 258-265): reads `n = canonicalStates.size()` and then `get(i)` for `i < n` on a
    `Collections.synchronizedList`. Each call is individually synchronized on the list, the
    snapshot is not atomic; the list only grows on append (id order stable) except during
    `rollbackDictionaryToBookmark` (synchronized, 4821-4889) which can shrink it. A concurrent
    rollback could make `get(i)` throw `IndexOutOfBoundsException`. Not reproduced; theoretical
    edge case.
  - `archive.atomicDictLitLen()` (890-894) reads non-volatile `atomicDictState.huffmanInitialized`
    and `atomicDictState.litLen`; `atomicDictState` (878) is non-volatile. Benign stale read
    (nullable array is handled by callers as "not available").
  - `archive.encodeModeBWithAtomicDictForStreaming` → `encodeModeBWithAtomicDict` (4765) is
    `synchronized` on the archive.
- `LcaRegionFileStorage.encodeChunkNbtForRegionSlab` (753-789) obtains archive via
  `getOrOpenRegion(..., true)` — subject to the same V-001 eviction use-after-close problem if
  called while the archive is evicted between open and use.

**Classification: FALSE POSITIVE** for the `close()` concurrency claim (the `AtomicBoolean`
guard is correct and complete). Residual theoretical note about
`buildGlobalStatePackedLightV1()` vs dictionary rollback (not reproduced).

---

## 6. V-005 / V-006 — event handlers — FALSE POSITIVE

- `PaperLeafAnvilPlugin.java` handlers (all `MONITOR` priority):
  - `onChunkLoad` 529-535 → `attachAndSampleLoadedChunk` 559-647 (uses
    `isOwnedByCurrentRegionOrNonFolia` at 570, 656; `attachChunkColumn` uses concurrent maps).
  - `onChunkUnload` 712-730 → `coord.markChunkUnloaded` (fences, concurrent maps, dirtyChunkLru
    under `dirtyCacheLock`).
  - `onBlockBreak` 758-780 → `mutateLoadedChunkVoxel` 817-845 → `col.mutateVoxel` (synchronized,
    line 702).
  - `onBlockPlace` 782-815 → `col.mutateVoxel` (synchronized).
- So even though handlers do not route through Folia's `RegionScheduler`/`EntityScheduler`, the
  state they touch is thread-safe per V-003 analysis.
- Residual design observation: handlers rely on the event system's threading; LeafAnvil does not
  add explicit `RegionScheduler` routing. Not demonstrated as a data race.

**Classification: FALSE POSITIVE** (no data race demonstrated).

---

## 7. V-007 — Reflection cache — FALSE POSITIVE (benign races)

`resource/LeafAnvil/leafanvil-paper/src/main/java/net/leaf/anvil/paper/PaperLeafAnvilPlugin.java`:

- `SECTION_META_CACHE` — `ConcurrentHashMap<Class<?>, SectionReflectionMeta>` (line 1289-1290) with
  `computeIfAbsent` in `resolveSectionMeta` (1292-1393). `computeIfAbsent` in a
  `ConcurrentHashMap` is atomic-per-key; the mapping lambda performs reflection only on local
  objects and returns a fully constructed immutable `record SectionReflectionMeta` (1274-1287).
  Safe publication guaranteed by the map.
- Static single-field caches: `cachedCraftBlockDataGetStateMethod` / `cachedBlockGetIdStaticMethod`
  (1555-1556), `cachedPaperParityHash` (1622), `cachedChunkStatusFull` (1661),
  `cachedNmsChunkGetSectionsMethod` (1662), `cachedWorldGetHandleMethod` (1663),
  `cachedLevelDimensionTypeMethod` (1664), `cachedDimTypeHasSkyLightMethod` (1665),
  `cachedLevelGetLightEngineMethod` (1666), `cachedGetLayerListenerMethod` (1667),
  `cachedLightLayerSkyEnum` (1668), `cachedSectionPosOfMethod` (1669),
  `cachedGetDataLayerDataMethod` (1670), `cachedDataLayerIsEmptyMethod` (1671),
  `cachedDataLayerGetDataMethod` (1672), `cachedHeightmapMotionBlockingEnum` (1673),
  `cachedHasPrimedHeightmapMethod` (1674), `cachedChunkGetHeightMethod` (1675) — all
  `private static volatile`.
- Readers check the cached value and if null or wrong declaring class re-resolve via reflection and
  assign the same immutable `Method`/`Object`/`long`. Concurrent duplicate resolution produces
  equal values; volatile write publishes safely; `Method.invoke` is thread-safe for public/private
  methods with `setAccessible(true)` (Method objects are immutable).
- `cachedPaperParityHash` (`long`, volatile → atomic read/write, line 1622, 1630-1649): duplicate
  computation yields the same deterministic hash.
- Pair-read `cachedChunkGetHandle1ArgMethod` + `cachedChunkStatusFull` (resolveLoadedNmsChunkHandle
  ~1895-1905): both volatile; if a reader sees one non-null and the other null it simply falls
  through to the slow path — benign.
- `resolveNmsBlockStateId` (1558-1581) and `resolveBukkitBlockStateId` (1583-1612) use the volatile
  caches as described.

**Classification: FALSE POSITIVE** (benign data races only; no correctness impact). No
reproducible test prepared because any race is a benign duplicate computation, not a state
corruption.

---

## 8. Summary Table (Phase 2C)

| ID | Phase 2B | Phase 2C | Basis |
|---|---|---|---|
| V-001 | FALSE POSITIVE | **REPRODUCED** (silent data loss) | 2 deterministic tests failed; `close()` nulls `channel`, `writeChannelRange`/`persistPointerAndSecDed` silently return; `saveChunkCoW` returns 193 while chunk absent on disk |
| V-002 | PROBABLE | **UNVERIFIED** (data-loss); source-level publisher thread RESOLVED | Folia 26.3 bytecode: autosave calls `saveIncrementally(false)` on region thread → no event; event only from `ServerLevel.save()` (`/save-all` on global tick thread, or `World.save()` caller) |
| V-003 | FALSE POSITIVE | FALSE POSITIVE | All maps concurrent; `dirtyChunkLru` under `dirtyCacheLock`; column/section mutators synchronized |
| V-004 | FALSE POSITIVE | FALSE POSITIVE | `AtomicBoolean` CAS guards whole `close()` body; local buffer |
| V-005 | FALSE POSITIVE | FALSE POSITIVE | Handlers call thread-safe structures |
| V-006 | FALSE POSITIVE | FALSE POSITIVE | `mutateVoxel` synchronized |
| V-007 | UNVERIFIED | FALSE POSITIVE | `ConcurrentHashMap.computeIfAbsent` + volatile immutable caches; benign duplicate computation |

---

## 9. Test Evidence (executed this session)

### 9.1 Unit tests executed

- Command:
  ```
  GRADLE=/c/Users/pooya/.gradle/wrapper/dists/gradle-9.8.2-bin/8wepis63pzuhrlfaiy04bagwu/gradle-9.8.2/bin/gradle
  $GRADLE :anvil-api:test --console=plain
  ```
- Result: `380 tests completed, 2 failed, 3 skipped` (pre-existing skips: `ChunkDecodeCostBenchmarkTest`,
  `LcaLayeredPropertyEntropyProofTest`, `RealWorldLz4TranscodeTest` — benchmark/env-dependent, all
  pre-existing).
- The 2 failures are the two tests in
  `api/anvil-api/src/test/java/io/github/dailystruggle/anvil/LcaEvictionUseAfterCloseTest.java`
  (new file added during this verification; lines 60-119 and 126-175).
- `LcaRegionFileStorageTest` (7 tests) passed: `tests="7" skipped="0" failures="0" errors="0"`.
- Re-running `LcaEvictionUseAfterCloseTest` three times produced identical results.

### 9.2 Integration smoke (isolated dir `.folia-ref/server`, NOT production)

- Downloaded `folia-26.3-31.jar` (sha256 verified `c6c4db65...a086e`).
- Booted Folia 26.3 build 31 with Java 25.0.2: `Done (16.699s)! For help, type "help"`.
- Built LeafAnvil plugin jar via
  `$GRADLE -PexcludeJdk25 -PexcludeNeoforge :resource:LeafAnvil:leafanvil-plugin:shadowJar`
  → `LeafAnvil-0.3.0.jar` (2.2 MB, 44s).
- Booted Folia 26.3 build 31 with `LeafAnvil-0.3.0.jar` in `plugins/`:
  - `[LeafAnvil] LeafAnvil (Paper/Folia) enabled (.lca world save & LCA_NET_V1 wire stream active).`
  - `Attached .lca storage to world 'testworld' (overworld)`, `_nether`, `_the_end`
  - World files produced: `testworld/dimensions/minecraft/{overworld,the_nether,the_end}/region/r.*.lca`
    (4 `.lca` region files each, no `.mca` files) — actual `.lca` format on Folia 26.3.
- Console `save-all` piped on stdin returned `System chat: Unknown or incomplete command` and
  `stop` threw an NPE in Folia's own `Commands.executeCommandInContext` because console source
  `getLevel()` is null. **The same `stop` NPE occurs with the plugin removed** (verified: boot log
  without plugin shows identical stack trace), so this is a Folia 26.3 console-command behavior
  issue, not LeafAnvil.
- No live clients were connected; no chunk generation beyond spawn area; no autosave interval
  wait test; no crash-recovery test; no MCA→LCA→MCA round trip on a real world was executed.

---

## 10. What Remains Untested / Unverified

1. Whether V-001 reproduces on a live Folia 26.3 server (needs >128 simultaneously open region
   archives per storage folder or concurrent `closeRegion`/`close`).
2. Data-integrity round-trip (chunk/entities/POE/POI) on a populated world under Folia 26.3.
3. Abrupt kill / recovery during writes on Folia 26.3.
4. Disk-full / failed-write handling under Folia 26.3 (existing `LcaFaultInjectionAndEdgeCaseTest`
   covers unit-level ENOSPC simulation only).
5. Concurrency stress of `LcaInMemoryChunkCoordinator` across multiple real region threads.
6. `LcaV3Codec.buildStatePackedLightV1(idToBlockState)` concurrent rollback edge case (theoretical).

---

**End of PHASE_2C_VERIFICATION_REPORT**
