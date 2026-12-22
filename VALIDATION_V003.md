# VALIDATION_V003.md: LcaInMemoryChunkCoordinator Concurrent Mutations

**Commit:** 55dbf57  
**Date:** 2026-12-19  
**Classification:** FALSE POSITIVE

---

## 1. Source Facts

**Repository:** LeafAnvil  
**File:** `resource/LeafAnvil/leafanvil-common/src/main/java/net/leaf/anvil/common/LcaInMemoryChunkCoordinator.java`

### 1.1 Collections Used

**Line 108:** `private final Map<ChunkColumnKey, TrackedChunkColumn> activeChunks = new ConcurrentHashMap<>();`  
**Line 109:** `private final Map<ChunkColumnKey, PendingChunkLoad> pendingChunkLoads = new ConcurrentHashMap<>();`

✅ Uses `ConcurrentHashMap` for all shared state

### 1.2 TrackedChunkColumn Methods with Synchronization

**Line 573:** `synchronized (this)` in `markSectionMutated()`  
**Line 582:** `synchronized void installFlushedColdChunkFrame()`  
**Line 682:** `public synchronized void recordDirtyVoxel()`  
**Line 702:** `public synchronized int mutateVoxel()`

✅ Critical methods are synchronized

### 1.3 attachChunkColumn() Method

**Lines 972-1073:** Method is NOT synchronized

```java
public TrackedChunkColumn attachChunkColumn(
        String worldName,
        int chunkX,
        int chunkZ,
        LcaSectionBacking[] backings,
        Object[] nmsLevelChunkSectionsOrNull,
        long currentTick,
        boolean evictToZeroBitShell
) {
    // ... operations ...
    activeChunks.put(key, column);  // LINE 1071: ConcurrentHashMap.put() — atomic
    return column;
}
```

---

## 2. Concurrent Access Analysis

**Question:** Can two regions call `attachChunkColumn()` simultaneously?

**Answer:** Yes, but it's safe.

**Why:**
1. Line 1071: `activeChunks.put(key, column)` is atomic operation on ConcurrentHashMap
2. Line 1070: `pendingChunkLoads.remove(key)` is atomic operation
3. Both operations are on concurrent collections
4. No shared mutable state accessed without synchronization

**Scenario:**
```
Region A (Thread 0): attachChunkColumn(0, 0, ...)
                     → Creates new TrackedChunkColumn instance
                     → Line 1071: activeChunks.put(key_A, column_A)
                     
Region B (Thread 1): attachChunkColumn(32, 32, ...)
                     → Creates new TrackedChunkColumn instance
                     → Line 1071: activeChunks.put(key_B, column_B)
                     
Result: Both puts are atomic, no race
```

---

## 3. mutateVoxel() — Synchronized

**Line 702:** `public synchronized int mutateVoxel(...)`

✅ Synchronized on TrackedChunkColumn instance

```
Region A: mutateVoxel() on column_0_0
          Holds lock on column_0_0
          
Region B: mutateVoxel() on DIFFERENT column (32, 32)
          Holds lock on column_32_32
          
Result: Different locks, no contention
```

---

## 4. recordDirtyVoxel() — Synchronized

**Line 682:** `public synchronized void recordDirtyVoxel(...)`

✅ Synchronized on TrackedChunkColumn instance

Same analysis as mutateVoxel()

---

## 5. Classification

**V-003: FALSE POSITIVE** ✅

**Rationale:**
- ✅ All shared state uses `ConcurrentHashMap`
- ✅ All mutable operations on individual chunks are synchronized on chunk instance
- ✅ No unsynchronized access to shared state
- ✅ Concurrent chunks don't interfere (separate instances, separate locks)

**Confidence:** 95% — Based on explicit synchronization and concurrent collections.

---

**Conclusion:** V-003 is NOT a vulnerability.
