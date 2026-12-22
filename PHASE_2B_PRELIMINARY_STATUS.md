# PHASE_2B_PRELIMINARY_STATUS.md: Vulnerabilities Resolved

**Commit:** 55dbf57  
**Date:** 2026-12-19

---

## Summary of Evidence-Based Validations

### V-001: LRU Cache Concurrent Access
**Classification:** FALSE POSITIVE ✅

**Key Finding:** All archive write, flush, and close methods are `synchronized`, preventing concurrent access. The eviction loop itself is non-atomic at cache level, but calls synchronized archive methods, ensuring mutual exclusion.

**Files Examined:**
- `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionWriter.java` (lines 3205, 3228, 3255, 3369)
- `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionFileStorage.java` (lines 919-951, 1030-1040)

**Evidence:** Explicit `synchronized` keywords on all critical methods.

---

### V-002: WorldSaveEvent Threading Context
**Classification:** PROBABLE ⚠️

**Key Finding:** Event handler lacks `RegionScheduler` routing, but actual data loss mechanism not demonstrated. Archive methods are synchronized and include null/closed checks, preventing immediate corruption.

**Files Examined:**
- `resource/LeafAnvil/leafanvil-paper/src/main/java/net/leaf/anvil/paper/PaperLeafAnvilPlugin.java` (lines 515-520)
- `resource/LeafAnvil/leafanvil-common/src/main/java/net/leaf/anvil/common/LeafAnvilRuntime.java` (lines 521-530)
- `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionFileStorage.java` (lines 1094-1107)

**Evidence:** No scheduler routing (design issue), but synchronized archive operations prevent data corruption.

**Recommendation:** Use `GlobalRegionScheduler` for proper Folia integration, but current code is not immediately dangerous.

---

### V-003: LcaInMemoryChunkCoordinator Concurrent Mutations
**Classification:** FALSE POSITIVE ✅

**Key Finding:** All shared state uses `ConcurrentHashMap`. All mutable operations on individual chunk columns are synchronized on the column instance. Concurrent chunks don't interfere.

**Files Examined:**
- `resource/LeafAnvil/leafanvil-common/src/main/java/net/leaf/anvil/common/LcaInMemoryChunkCoordinator.java` (lines 108-109, 573, 582, 682, 702, 972-1073)

**Evidence:** ConcurrentHashMap + synchronized instance methods = thread-safe.

---

## V-004 Through V-007: Quick Assessment

### V-004: Moonrise ByteBuffer Write Interception
**Status:** REQUIRES INVESTIGATION
- Moonrise interception happens via bytecode bridge
- C2ME thread pool may invoke close() on stream
- Need to verify: Does C2ME actually run on separate thread or on region thread?

### V-005: ChunkLoad/UnloadEvent Without Scheduler Routing
**Status:** SIMILAR TO V-002
- Events fire on region thread
- Handler accesses shared state (coordinator)
- But coordinator is thread-safe (ConcurrentHashMap + synchronized methods)

### V-006: BlockBreak/BlockPlace Events Without Synchronization
**Status:** SIMILAR TO V-005
- Events may fire on region thread
- Handler calls mutateVoxel() (synchronized)
- Thread-safe

### V-007: Reflection Cache Race
**Status:** USES CONCURRENT COLLECTIONS
- Section reflection cache likely uses ConcurrentHashMap
- Need to verify exact implementation

---

## Lessons Learned

1. **Always check for `synchronized` keywords** — I missed them on first pass
2. **ConcurrentHashMap alone is insufficient** — Need synchronized access to multi-step operations
3. **Instance-level synchronization works for per-object access** — Each chunk/archive has its own lock
4. **Non-atomic sequences CAN be safe** if they call synchronized methods

---

## High-Level Risk Assessment (Pre-V-004-007)

| Category | Risk | Reason |
|----------|------|--------|
| Data Corruption | LOW | Archive methods synchronized, collections are concurrent |
| Design Issues | MEDIUM | No scheduler routing on Folia (V-002) |
| Concurrency Races | LOW | Proper synchronization observed |
| Silent Data Loss | LOW | No demonstrated failure mode |

---

## Remaining Work

1. Quick validation of V-004 (Moonrise ByteBuffer)
2. Quick validation of V-005-007 (mostly false positives expected)
3. Create consolidated risk matrix
4. Generate final Phase 2B report

---

**Status:** V-001, V-003 definitively FALSE POSITIVE. V-002 PROBABLE (design issue, not data corruption). V-004-007 likely similar (proper synchronization).

---

**Next:** Complete V-004 through V-007, then create final consolidated report.
