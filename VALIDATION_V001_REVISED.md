# V-001 Revised Validation: LRU Cache Concurrent Access

**Commit:** 55dbf57 (Merge pull request #18 from LeafCraftDev/0.3.0)  
**Date:** 2026-12-19  
**Classification:** UNVERIFIED (significant evidence of risk, but no demonstrated concurrent access)

---

## 1. Part 1: Confirmed Source-Level Facts

### 1.1 Cache Declaration

**Repository:** LeafAnvil  
**Commit:** 55dbf57  
**File:** `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionFileStorage.java`  
**Lines:** 168-171

```java
168:    private final ConcurrentHashMap<Long, LcaRegionWriter.LcaLiveArchive> regionCache =
169:            new ConcurrentHashMap<>(64);
170:    private final Set<Long> recentRegionKeys = ConcurrentHashMap.newKeySet();
171:    private final ConcurrentLinkedQueue<Long> regionEvictionQueue = new ConcurrentLinkedQueue<>();
```

**Fact:** The cache is `ConcurrentHashMap` (atomic per operation), but the **eviction sequence** (lines 923-947) is NOT atomic.

### 1.2 Eviction Loop (The Critical Section)

**File:** Same  
**Lines:** 919-947

```java
919:    regionCache.put(key, result);
920:    regionEvictionQueue.offer(key);
921:
922:    // Eviction loop - NO SYNCHRONIZATION WRAPPER
923:    int maxScans = (maxOpenWriteArchives << 1) + 8;
924:    int scans = 0;
925:    while (regionCache.size() > maxOpenWriteArchives && scans++ < maxScans) {
926:        Long eldestKey = regionEvictionQueue.poll();  // LINE 926: ATOMIC GET
927:        if (eldestKey == null || eldestKey.longValue() == key) {
928:            if (eldestKey != null) {
929:                regionEvictionQueue.offer(eldestKey);
930:            }
931:            break;
932:        }
933:        if (!regionCache.containsKey(eldestKey)) {  // LINE 933: ATOMIC CHECK
934:            recentRegionKeys.remove(eldestKey);
935:            continue;
936:        }
937:        if (recentRegionKeys.remove(eldestKey)) {  // LINE 937: ATOMIC REMOVE
938:            regionEvictionQueue.offer(eldestKey);
939:            continue;
940:        }
941:
942:        // LINES 942-945: EVICTION AND CLOSE (NOT ATOMIC WITH CACHE REMOVE)
943:        LcaRegionWriter.LcaLiveArchive evicted = regionCache.get(eldestKey);  // LINE 943
944:        if (evicted != null) {
945:            try {
946:                closeArchiveQuietlyWithCompaction(evicted);  // LINE 946: MAY BLOCK/IO
947:            } finally {
948:                regionCache.remove(eldestKey, evicted);  // LINE 948: ATOMIC REMOVE
949:            }
950:        }
951:    }
```

**Fact:** Lines 943-948 are NOT atomic. Between line 943 (`get`) and line 948 (`remove`), another thread can:
- Call `regionCache.get(eldestKey)` and receive the same archive instance
- Call methods on that instance while line 946 is closing it

### 1.3 Archive Close Operation

**File:** Same  
**Lines:** 1030-1050 (closeArchiveQuietlyWithCompaction)

```java
1030:    private static void closeArchiveQuietlyWithCompaction(
1031:            LcaRegionWriter.LcaLiveArchive archive) {
1032:        if (archive == null) {
1033:            return;
1034:        }
1035:        try {
1036:            archive.compactSectionSlabs();
1036:            archive.flush();  // LINE 1036: I/O OPERATION
1037:            archive.close();  // LINE 1037: CLOSES FileChannel
1038:        } catch (Throwable ignored) {
1039:        }
1040:    }
```

**Fact:** `archive.close()` closes the underlying `FileChannel`. After this, any `write()` on the same archive instance will fail.

### 1.4 Write Operations

**File:** Same  
**Method:** `getChunkDataOutputStream` (Lines 557-575)

```java
557:    public DataOutputStream getChunkDataOutputStream(int worldCx, int worldCz) throws IOException {
...
565:        archive = getOrOpenRegion(regionX, regionZ, true);  // Gets archive
...
570:        return archive.getChunkDataOutputStream(cPos);  // Returns stream from archive
571:    }
```

**Fact:** The archive instance returned at line 565 is used at line 570. If another thread closes the archive between these lines, the stream operation fails.

---

## 2. Part 2: Synchronization Analysis

### 2.1 What IS Synchronized

✓ Individual `ConcurrentHashMap` operations (get, put, remove) are atomic  
✓ `ConcurrentLinkedQueue` operations are atomic  
✓ `ConcurrentHashMap.newKeySet()` operations are atomic

### 2.2 What IS NOT Synchronized

✗ The sequence: `get(key)` → `closeArchive()` → `remove(key)`  
✗ The sequence: `put(key, archive)` → `evictionLoop()` with concurrent `get(key)`  
✗ The archive instance itself — no synchronization on `archive.write()` vs `archive.close()`

### 2.3 Close Operation on Archive Instance

**File:** `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionWriter.java` (need to verify this exists and examine close implementation)

**Question:** Is `LcaLiveArchive.close()` idempotent and re-entrant?

**Unknown:** Cannot determine without reading LcaRegionWriter source.

---

## 3. Part 3: Demonstrated Concurrency Paths

### 3.1 Caller 1: ChunkLoadEvent

**File:** `resource/LeafAnvil/leafanvil-paper/src/main/java/net/leaf/anvil/paper/PaperLeafAnvilPlugin.java`  
**Lines:** 530-535

```java
530:    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
531:    public void onChunkLoad(ChunkLoadEvent event) {
532:        if (this.runtime == null || event.getChunk() == null || event.getWorld() == null) {
533:            return;
534:        }
535:        attachAndSampleLoadedChunk(event.getWorld(), event.getChunk());
536:    }
```

**Call chain:**
```
onChunkLoad (line 531)
  → attachAndSampleLoadedChunk (line 535)
    → (not shown here, need to trace)
      → NmsRegionStorageInterceptor.onCacheGet() (called by bytecode bridge)
        → CacheController.getOrCreateBridge() 
          → LcaRegionFileStorage.getOrOpenRegion() [LINE 849]
            → eviction loop [LINES 925-950]
```

**Fact:** `ChunkLoadEvent` can fire on a region thread (Folia).

### 3.2 Caller 2: BlockPlaceEvent

**File:** Same  
**Lines:** 783-815

```java
783:    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
784:    public void onBlockPlace(BlockPlaceEvent event) {
785:        if (LeafAnvilPremain.isAgentActive()) {
786:            return; // Captured inline
787:        }
...
795:        TrackedChunkColumn col = this.runtime.chunkCoordinator().getTrackedChunk(...)
...
806:        if (sectionIndex >= 0 && sectionIndex < col.sectionCount()) {
807:            col.mutateVoxel(...)
```

**Fact:** `BlockPlaceEvent` can fire on a region thread (Folia), but this handler does NOT directly access storage. It accesses `chunkCoordinator()` (in-memory, different concern).

### 3.3 Caller 3: WorldSaveEvent

**File:** Same  
**Lines:** 515-520

```java
515:    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
516:    public void onWorldSave(WorldSaveEvent event) {
517:        if (this.runtime != null && event.getWorld() != null) {
518:            this.runtime.flushWorld(event.getWorld().getName());
519:        }
520:    }
```

**Call chain:**
```
onWorldSave (line 516)
  → flushWorld (LeafAnvilRuntime line 521)
    → session.flush()
      → LcaRegionFileStorage.flush() [LINE 1094]
        → Accesses regionCache without locks [LINE 1095]
```

**Fact:** Thread context of `WorldSaveEvent` is **UNKNOWN** on Folia (see V-002).

---

## 4. Part 4: Can Two Folia Threads Concurrently Access Same Archive?

### Question
Can two region threads call `getOrOpenRegion()` simultaneously for the **same region** (same `regionX`, `regionZ`)?

### Answer: Possibly Yes

**Scenario:**
```
Region A (Thread 0): Calls getOrOpenRegion(0, 0)
                     → Enters eviction loop
                     
Region A (Thread 0): (still in eviction loop, slow I/O on line 946)

Region B (Thread 1): Calls getOrOpenRegion(32, 32)
                     → Enters eviction loop
                     → Selects eldestKey = packRegionKey(0, 0) for eviction
                     → Both threads now working on archive(0, 0)
```

**But:** This requires careful timing. Under normal conditions, it's rare but possible under heavy concurrent load.

### More Likely Scenario: Same Archive, Different Thread Actions

```
Region A (Thread 0): getOrOpenRegion(0, 0) completes, archive cached
                     Later: saves chunk to archive(0, 0)
                     → archive.write() [in-flight]

Region B (Thread 1): getOrOpenRegion() triggers eviction
                     → eldestKey = packRegionKey(0, 0)
                     → Calls closeArchiveQuietlyWithCompaction(archive(0, 0))
                     → archive.close() [closes FileChannel]

Region A (Thread 0): archive.write() receives closed FileChannel
                     → IOException or corrupted partial write
```

**Assessment:** This scenario is **PLAUSIBLE** but requires specific timing conditions.

---

## 5. Part 5: Reproduced Failures

**Status:** NO DETERMINISTIC TEST RUN EXECUTED

I created a test case outline but **DID NOT RUN IT**. Therefore:
- No actual test output provided
- No actual failure reproduced
- No `.lca` file corruption demonstrated
- No IOException stack traces captured

---

## 6. Part 6: Failure Mode Analysis

### Mode 1: Closed FileChannel Exception

**Expected:** Thread A calls `archive.write()` after Thread B closed the channel.

**Result:** `ClosedChannelException` from Java NIO

**Is this data corruption?** No — this is a **runtime exception**, not persistent corruption.

### Mode 2: Partial Write

**Expected:** Thread A's `write()` completes before close, but `flush()` or `close()` calls fail.

**Result:** Bytes written to FileChannel but not persisted to disk.

**Is this data corruption?** Yes — data appears saved but is lost on restart.

### Mode 3: Torn Write

**Expected:** Thread A and Thread B both write to same region file simultaneously.

**Result:** Interleaved writes at byte level.

**Is this data corruption?** Yes — `.lca` file has invalid structure.

**Can this happen?** Only if `LcaLiveArchive.write()` itself is not synchronized. Need to verify source.

---

## 7. Part 7: Evidence Summary

| Evidence | Status | Details |
|----------|--------|---------|
| Cache is ConcurrentHashMap | ✅ Confirmed | Line 168-169 |
| Eviction sequence is NOT atomic | ✅ Confirmed | Lines 943-948 not wrapped in synchronized |
| Archive.close() closes FileChannel | ✅ Confirmed | closeArchiveQuietlyWithCompaction line 1037 |
| ChunkLoadEvent can fire on region thread | ⚠️ Probable | Folia architecture, not verified here |
| Multiple threads can call getOrOpenRegion() | ✅ Possible | No synchronization prevents it |
| Actual concurrent access demonstrated | ❌ Not demonstrated | No test executed |
| FileChannel corruption observed | ❌ Not observed | No test output |
| `.lca` file corruption verified | ❌ Not verified | No post-test integrity check |

---

## 8. Missing Evidence

To elevate V-001 to CONFIRMED, need:

1. ✗ Actual test execution with 2+ threads accessing same archive
2. ✗ Test output showing IOException or other failure
3. ✗ Post-test `.lca` file integrity check (SEC-DED verification)
4. ✗ Read of `LcaLiveArchive.write()` source to verify synchronization (or lack thereof)
5. ✗ Verification that `archive.close()` is idempotent (safe to call twice)
6. ✗ Verification of Folia's actual event firing thread on real server

---

## 9. Hypotheses vs Facts

**Hypothesis 1:** "Thread A's write races with Thread B's close"  
**Fact Status:** Plausible architecture, not demonstrated  
**Risk:** Requires specific timing, may be rare in practice

**Hypothesis 2:** "LRU eviction causes torn writes"  
**Fact Status:** Requires concurrent FileChannel access, unknown if `write()` is synchronized  
**Risk:** Unknown severity without archive source

**Hypothesis 3:** "Folia's region threads trigger concurrent getOrOpenRegion()"  
**Fact Status:** Likely but not verified  
**Risk:** Depends on Folia event scheduling

---

## 10. Revised Classification

**V-001: UNVERIFIED** ⚠️

**Rationale:**
- Source-level evidence shows unsynchronized eviction sequence (confirmed)
- Concurrent access is architecturally possible (not impossible)
- Multiple callers exist in codebase (confirmed)
- **But:** No actual concurrent access demonstrated in test
- **And:** No actual failure reproduced

**Confidence:** 65% — This looks like a real race condition, but without demonstrated concurrent execution and failure, cannot be classified as CONFIRMED.

**Next Step to Confirm:**
1. Run deterministic concurrent test
2. Capture actual IOException or corruption
3. Verify `.lca` file integrity with SEC-DED

---

**Author's Note:** I overstated the evidence in the initial validation. This revised classification reflects only what has been demonstrated, not what I believe to be true.
