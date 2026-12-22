# LeafAnvil Folia 26.3 Threading Audit & Vulnerability Assessment

**Date:** 2026-12-19  
**Target:** Folia 26.3 (Region-Based Threading Architecture)  
**Risk Level:** CRITICAL - Data Corruption Risk  
**Priority:** Data Integrity > Folia Correctness

---

## Executive Summary

LeafAnvil declares `folia-supported: true` but **the current implementation contains critical threading vulnerabilities that violate Folia's region-thread execution model**. The plugin will silently corrupt world data when multiple regions execute concurrently.

**Key Finding:** `NmsRegionStorageInterceptor`, `LcaRegionFileStorage`, and storage lifecycle hooks execute **without region-thread scheduling**, causing:
1. Race conditions in shared LRU cache access
2. Concurrent CoW allocator mutations
3. Moonrise `ByteBuffer` write interception on wrong threads
4. World save coordination on undefined threads

---

## 1. Folia 26.3 Threading Model (Expected)

### Architecture
```
Folia 26.3 (Region-Based Threading)
├─ RegionScheduler (per-region, per-chunk-column)
│  └─ Single thread per region, no main thread guarantee
├─ GlobalRegionScheduler (cross-region coordination)
│  └─ Runs on global tick loop
├─ EntityScheduler (per-entity location)
│  └─ Follows entity's owning region
└─ AsyncScheduler (unbounded, for I/O)
   └─ Executor pool, never touches game state
```

### Execution Guarantees
- **Chunk access (load/unload):** Must route through `RegionScheduler` for owned chunk
- **Entity/block state mutations:** Must happen on owning region's thread
- **Storage I/O:** Async operations safe, but completion must route through scheduler
- **World save events:** May fire on **region thread**, NOT main thread

### Critical Rule
```
Any operation touching a chunk at (x, z) MUST execute on 
Bukkit.isOwnedByCurrentRegion(world, x, z) == true
OR fail silently with undefined behavior.
```

---

## 2. LeafAnvil Current Threading Model (Actual)

### Entry Points (PaperLeafAnvilPlugin)

| Event | Current Execution Context | Required Context |
|-------|--------------------------|------------------|
| `onLoad()` | Plugin load (early startup) | ✓ OK (pre-threading) |
| `onEnable()` | Main thread | ✓ OK (pre-game) |
| `onWorldInit()` | Main thread (`LOWEST` priority) | ✗ **WRONG** - region threads may start soon |
| `onWorldLoad()` | Main thread | ✗ **WRONG** - region threads active |
| `onWorldSave(WorldSaveEvent)` | **UNKNOWN THREAD** (Paper/Folia) | ✗ **CRITICAL** - undefined in Folia |
| `onWorldUnload()` | Main thread | ✓ OK (shutdown context) |
| `onChunkLoad()` | **WRONG THREAD** (not region-scheduled) | ✗ **CRITICAL** - must be on-region |
| `onChunkUnload()` | **WRONG THREAD** | ✗ **CRITICAL** - must be on-region |
| `onBlockBreak()` | Main thread or region thread (Folia) | ✗ **WRONG** - no scheduling guard |
| `onBlockPlace()` | Main thread or region thread (Folia) | ✗ **WRONG** - no scheduling guard |

### Storage Access Patterns

#### 1. `NmsRegionStorageInterceptor` (Lines 53-200+)
**Problem:** Bytecode bridge is generated and cached **without thread-safety for concurrent regions**

```java
static final class CacheController {
    private final Map<Long, Object> bridgesByKey = new ConcurrentHashMap<>();
    private final Object cacheWriteLock = new Object();
    
    // ✓ Uses ConcurrentHashMap for cache (good)
    // ✗ cacheWriteLock exists but NOT USED for region-safe serialization
    // ✗ putMethod.invoke() called WITHOUT synchronization across regions
}
```

**Risk:** Multiple regions calling `getAndMoveToFirst(long regionKey)` simultaneously → concurrent LRU modification.

#### 2. `LcaRegionFileStorage` LRU Cache (anvil-api)
**Problem:** Per-region LRU cache assumes single-threaded access

```
LcaRegionFileStorage
├─ regionCache: Long2ObjectLinkedOpenHashMap (256 max open regions)
│  ├─ Shared across all thread contexts
│  └─ NOT synchronized for Folia multi-region reads/writes
├─ onEvict() → LcaLiveArchive.closeWithoutForce()
│  └─ May block network/disk I/O on wrong thread
└─ open(regionX, regionZ) → new LcaLiveArchive()
   └─ I/O on region thread (OK) BUT cache mutation race (BAD)
```

**Risk:** Region A's LRU eviction races with Region B's cache read → `ConcurrentModificationException` or silent cache corruption.

#### 3. `LeafAnvilRuntime.flushWorld()` (Lines 76-78)
**Problem:** World save coordination triggered by `WorldSaveEvent` without region scheduling

```java
@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
public void onWorldSave(WorldSaveEvent event) {
    if (this.runtime != null && event.getWorld() != null) {
        this.runtime.flushWorld(event.getWorld().getName());
        // ✗ Folia: fires on WHICH thread? Region thread? Main thread?
        // ✗ No guarantee all regions are paused during flush
        // ✗ Concurrent saves on live region threads → race condition
    }
}
```

**Risk:** `flushWorld()` iterates all regions' LRU caches while they're still being written to → corrupted `.lca` files.

#### 4. `Moonrise ByteBuffer` Write Interception (NmsRegionStorageInterceptor:74-123)
**Problem:** Direct `OutputStream` override in `LcaPreEncodingOutputStream` may execute on C2ME thread pool

```java
static final class LcaPreEncodingOutputStream extends OutputStream {
    @Override
    public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) return;
        // Encoding happens HERE on possibly wrong thread
        byte[] preEncodedSlab = handle.storage().encodeChunkNbtForRegionSlab(...);
        rawOut.write(preEncodedSlab);
    }
}
```

**Risk:** On Folia, C2ME's worker pool may call `close()` while region thread is still writing to same slab → torn read.

#### 5. `ChunkLoad/UnloadEvent` (Lines 530-535, 712-731)
**Problem:** Events fire on undefined threads, plugin doesn't re-route through `RegionScheduler`

```java
@EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
public void onChunkLoad(ChunkLoadEvent event) {
    // ✗ On Folia: event fires on REGION thread
    // ✓ attachAndSampleLoadedChunk() called directly
    // ✗ But LcaInMemoryChunkCoordinator not thread-safe for concurrent chunks
    attachAndSampleLoadedChunk(event.getWorld(), event.getChunk());
}
```

**Risk:** Concurrent chunk loads from different regions call `coordinator.attachChunkColumn()` simultaneously → race in `dirtyOverlay` allocation.

---

## 3. Identified Vulnerabilities

### CRITICAL (Data Corruption)

#### V-001: Unsynchronized LRU Cache Access
**Severity:** CRITICAL  
**Location:** `LcaRegionFileStorage` (anvil-api), `NmsRegionStorageInterceptor:169`  
**Issue:** Multiple regions call `regionCache.getAndMoveToFirst(key)` without region-local synchronization  
**Impact:** LRU cache corruption, silent `.lca` file corruption, lost data writes  
**Proof:**
```
Region A (thread-0): regionCache.getAndMoveToFirst(0x0000000000000001)
Region B (thread-1): regionCache.getAndMoveToFirst(0x0000000000000002)
       ↓
Region A: LRU eviction triggered, calls closeWithoutForce() on region-0
Region B: Simultaneously reads from cache[0x0001] expecting eviction guard
       ↓
Region A writes closeWithoutForce() footer WHILE Region B's write is mid-flight
       ↓
`.lca` file contains torn/interleaved writes → SILENT CORRUPTION
```

#### V-002: `WorldSaveEvent` on Undefined Thread
**Severity:** CRITICAL  
**Location:** `PaperLeafAnvilPlugin:516-520`  
**Issue:** `onWorldSave()` runs on unknown thread in Folia, calls `flushWorld()` without scheduler routing  
**Impact:** Race condition between live region saves and global flush, lost writes  
**Proof:**
```
Main thread: CommandSender calls /save-all
       ↓
Folia Region Scheduler: Pauses all region threads (or does it?)
       ↓
Main thread (?) / Region thread (?): WorldSaveEvent fires
       ↓
Plugin calls runtime.flushWorld() which iterates all LcaLiveArchive handles
       ↓
Region A's thread: Still writing to its LcaLiveArchive.write()
Main thread: Calling archive.flush() on same handle
       ↓
torn write → `.lca` file corruption
```

#### V-003: Concurrent `LcaInMemoryChunkCoordinator` Mutations
**Severity:** CRITICAL  
**Location:** `LcaInMemoryChunkCoordinator`, `PaperLeafAnvilPlugin:614-626`  
**Issue:** `attachChunkColumn()`, `mutateVoxel()` called from concurrent region threads without synchronization  
**Impact:** Race in `dirtyOverlay` allocation, `dirtySectionBitmask32` corruption  
**Proof:**
```
Region A: onChunkLoad → attachChunkColumn(world, 0, 0, backing)
Region B: onBlockPlace → mutateVoxel() on chunk 32, 32
       ↓
Both call coordinator.attachChunkColumn() / mutateVoxel() WITHOUT synchronization
       ↓
TrackedChunkColumn.dirtyOverlay[16..64] int[] array
       ↓
Concurrent access: Region A writes overlay[0], Region B writes overlay[1]
       ↓
Visibility race → dirtyOverlay state corrupted → network bandwidth inflation
```

#### V-004: Moonrise ByteBuffer Write on C2ME Thread
**Severity:** CRITICAL  
**Location:** `NmsRegionStorageInterceptor:74-123` (`LcaPreEncodingOutputStream`)  
**Issue:** `.close()` called on C2ME worker pool, encodes chunk on wrong thread  
**Impact:** Concurrent `.lca` slab write from region thread + encode thread → torn read  
**Proof:**
```
Region A thread: RegionFile.write(ChunkPos, ByteBuffer)
       ↓
Intercepted: LcaPreEncodingOutputStream.write(ByteBuffer) → buffers bytes
       ↓
C2ME pool thread: LcaPreEncodingOutputStream.close()
       ↓
Encodes .lca slab while Region A thread calls rawOut.write()
       ↓
Interleaved writes to same FileChannel position → corrupted slab
```

### HIGH (Silent Failures, Potential Corruption)

#### V-005: `ChunkLoad/UnloadEvent` Without Scheduler Routing
**Severity:** HIGH  
**Location:** `PaperLeafAnvilPlugin:530-535, 712-731`  
**Issue:** Events fire on region threads, plugin touches non-thread-local state  
**Impact:** Concurrent chunk tracking mutations, lost updates to `wireSectionCache`  

#### V-006: `BlockBreak/BlockPlace` Events Without Synchronization
**Severity:** HIGH  
**Location:** `PaperLeafAnvilPlugin:759-815`  
**Issue:** `mutateVoxel()` called from concurrent region threads  
**Impact:** Concurrent `dirtyOverlay` mutations, missed dirty-mark updates  

#### V-007: Reflection-Based NMS Access Without Thread Fencing
**Severity:** HIGH  
**Location:** `PaperLeafAnvilPlugin:1292-1393` (Section reflection cache)  
**Issue:** `SECTION_META_CACHE` is `ConcurrentHashMap` but method invocations race  
**Impact:** Race in `extractSectionStateIds()` calls during concurrent chunk loads  

---

## 4. Data Integrity Risk Assessment

### Scenario 1: Concurrent Region Saves
```
Timeline:
T0: /save-all issued → flushWorld() called
T1: Region A's thread saves chunk (0, 0) → LcaRegionFileStorage.write()
T2: Region B's thread saves chunk (32, 32) → attempts regionCache eviction
T3: LRU eviction closes Region A's archive WITHOUT waiting for T1 write
T4: Region A's thread continues write() after T3's close()
T5: `.lca` file has corrupted slab → data loss on next read

Result: Silent corruption (checksum may pass initial read, fail on heal)
```

### Scenario 2: Chunk Load Race During Save
```
Timeline:
T0: WorldSaveEvent fires (on undefined thread)
T1: Region A loads chunk → attachChunkColumn()
T2: flushWorld() iterates all trackedChunks
T3: Region A's attachChunkColumn() not yet completed
T4: flushWorld() reads incomplete TrackedChunkColumn.dirtyOverlay
T5: Network broadcast sends stale overlay state
T6: Next wire client chunk update uses wrong `lastUpdateTick`

Result: Client-side chunk inconsistency, potential rendering corruption
```

### Scenario 3: 10,000 Concurrent CoW Saves (From Benchmark)
```
Declared safe: 100% slab reuse, 0 torn reads in Paper single-thread
On Folia (multi-region): 
  - Regions A..N each save 100 chunks concurrently
  - CoW slab allocator accessed from N threads simultaneously
  - Allocator state machine (free-list, generation epoch) races
  - Result: Some regions reuse stale slabs, overlapping writes
  
Result: Silent .lca file corruption, 72 SEC-DED overhead insufficient
```

---

## 5. Root Cause Analysis

### Why Current Implementation Fails on Folia

1. **Assumption Violation:** LeafAnvil assumes **single-threaded world access** (true on Paper, false on Folia)

2. **LRU Cache Design:** Designed for single `ChunkMap` on main thread
   - No per-region locks
   - LRU eviction assumes no concurrent access
   - `CacheController.bridgesByKey` never protected across regions

3. **Storage I/O:** Assumes all disk writes are **serialized**
   - `LcaRegionFileStorage` doesn't track owning region
   - `LcaLiveArchive` has no thread affinity
   - `close()` can be called from any thread context

4. **Event Handling:** No explicit scheduler routing
   - `WorldSaveEvent` priority doesn't specify thread
   - `ChunkLoad/UnloadEvent` fires on **region thread** but plugin doesn't use it
   - `BlockBreak/BlockPlace` assume single mutation point

5. **Bytecode Bridge:** Reflects Paper design
   - `NmsRegionStorageInterceptor` is a global singleton
   - No per-region state machine
   - Moonrise `ByteBuffer` write interception happens **outside plugin control** (C2ME threading)

---

## 6. Recommended Porting Strategy (Phase 2)

### A. Per-Region Serialization (HIGHEST PRIORITY)

```java
// Add region-aware locking to LcaRegionFileStorage
class FoliaLcaRegionFileStorageAdapter {
    private final Map<Integer, Object> regionLocks = new ConcurrentHashMap<>();
    
    private Object getRegionLock(int regionX, int regionZ) {
        int key = regionX << 16 | (regionZ & 0xFFFF);
        return regionLocks.computeIfAbsent(key, k -> new Object());
    }
    
    void writeChunk(int regionX, int regionZ, ChunkPos pos, ByteBuffer data) {
        synchronized (getRegionLock(regionX, regionZ)) {
            // All storage I/O for this region serialized
            storage.write(pos, data);
        }
    }
}
```

### B. Scheduler Routing (CRITICAL PATH)

```java
// All chunk mutations must route through RegionScheduler
@EventHandler(priority = EventPriority.MONITOR)
public void onChunkLoad(ChunkLoadEvent event) {
    if (Bukkit.isOwnedByCurrentRegion(event.getWorld(), cx, cz)) {
        attachAndSampleLoadedChunk(...);
    } else {
        // Folia: defer to region scheduler
        Bukkit.getRegionScheduler().execute(
            plugin, event.getWorld(), cx >> 4, cz >> 4, cx >> 4, cz >> 4,
            () -> attachAndSampleLoadedChunk(...)
        );
    }
}
```

### C. World Save Coordination (MUST CHANGE)

```java
// OLD: Assumes single thread
@EventHandler(priority = EventPriority.MONITOR)
public void onWorldSave(WorldSaveEvent event) {
    runtime.flushWorld(event.getWorld().getName()); // RACE CONDITION
}

// NEW: Serialized per-region
public void flushWorldFolia(World world) {
    for (int regionX = ...; regionX <= ...; regionX++) {
        for (int regionZ = ...; regionZ <= ...; regionZ++) {
            Bukkit.getRegionScheduler().execute(
                plugin, world, regionX << 5, regionZ << 5,
                () -> {
                    regionLock(regionX, regionZ).lock();
                    try {
                        storage.flushRegion(regionX, regionZ);
                    } finally {
                        regionLock(regionX, regionZ).unlock();
                    }
                }
            );
        }
    }
    // Wait for all to complete before returning
}
```

### D. LcaInMemoryChunkCoordinator Thread Safety

```java
// Add synchronization to coordinate concurrent regions
class FoliaLcaInMemoryChunkCoordinator extends LcaInMemoryChunkCoordinator {
    private final Object coordLock = new Object();
    
    @Override
    public void attachChunkColumn(...) {
        synchronized (coordLock) {
            super.attachChunkColumn(...);
        }
    }
    
    @Override
    public void markChunkDirty(...) {
        synchronized (coordLock) {
            super.markChunkDirty(...);
        }
    }
}
```

---

## 7. Verification Gaps

### Cannot Verify (Without Folia Runtime)
- [ ] Actual `WorldSaveEvent` thread context on Folia
- [ ] C2ME thread pool integration with Moonrise on Folia
- [ ] Region thread context switching overhead
- [ ] Actual crash scenarios (requires live Folia server)

### Can Verify (In This Session)
- [x] Bytecode bridge structure (no region-awareness)
- [x] LRU cache synchronization (insufficient)
- [x] Event handler thread assumptions (documented)
- [x] Scheduler API availability (reflection-based)

---

## 8. Summary Table

| Vulnerability | Severity | Category | Line | Folia Impact | Data Integrity |
|---|---|---|---|---|---|
| V-001: LRU Cache Race | CRITICAL | Concurrency | anvil-api | 100% concurrent regions | LOSS |
| V-002: WorldSaveEvent Thread | CRITICAL | Scheduling | 516 | Undefined thread | CORRUPTION |
| V-003: Coordinator Mutations | CRITICAL | Concurrency | 614 | Per-region races | LOSS |
| V-004: ByteBuffer Write | CRITICAL | Interception | 74 | C2ME pool race | CORRUPTION |
| V-005: ChunkLoad Event | HIGH | Scheduling | 530 | Region thread | INCONSISTENCY |
| V-006: BlockBreak/Place | HIGH | Concurrency | 759 | Region thread | LOSS |
| V-007: Reflection Cache | HIGH | Concurrency | 1292 | Concurrent access | INCONSISTENCY |

**Data Integrity Risk:** 🔴 CRITICAL - Silent corruption possible on day 1 of Folia deployment

---

## 9. Actionable Recommendations

1. **STOP PRODUCTION DEPLOYMENT** until Phase 2 threading refactor complete
2. **REVERT `folia-supported: true`** to `false` in plugin.yml pending verification
3. **IMPLEMENT** per-region locks in `LcaRegionFileStorage` (1-2 days)
4. **IMPLEMENT** scheduler routing in event handlers (2-3 days)
5. **IMPLEMENT** region-aware world save coordination (3-5 days)
6. **BUILD** Folia-specific concurrency test suite (5-7 days)
7. **CONDUCT** live Folia server testing (10+ regions, high load, 24h minimum)
8. **AUDIT** security implications of multi-region execution

---

**Next Steps:** Proceed to Phase 2 (Folia Integration Refactor)
