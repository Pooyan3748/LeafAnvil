# V001_FIX_DESIGN.md — Archive Use-After-Close Silent Data-Loss Fix

**Repository:** LeafCraftDev/LeafAnvil  
**Base commit:** `55dbf574340280abb3f901d7baebf7fef7859bfe`  
**Branch:** `fix/v001-archive-use-after-close`  
**Date:** 2026-12-19

---

## 1. Problem Statement (from Phase 2C, reproduced)

`LcaRegionWriter.LcaLiveArchive.close()` sets `channel = null` (line 3275) and
`closeWithoutForce()` sets `channel = null` (line 3243). Persistence goes through
`writeChannelRange(long, byte[], int, int)` (line 1787), which starts with:

```java
if (channel == null || !channel.isOpen() || length <= 0) {
    return;   // silent no-op
}
```

and `persistPointerAndSecDed(int)` (line 1818):

```java
if (channel == null || !channel.isOpen()) {
    return;   // silent no-op
}
```

Consequently, a writer that holds an `LcaLiveArchive` reference after the storage evicts
and closes it:

- mutates the in-memory buffer/pointer table,
- calls `commitPreEncodedChunkCoW` which returns `payload.length` (e.g. `193`),
- and **no bytes reach the file** — silent data loss with a success return and no exception.

Two deterministic tests reproduce this:
`api/anvil-api/src/test/java/io/github/dailystruggle/anvil/LcaEvictionUseAfterCloseTest.java`
(`streamHeldAcrossLruEviction`, `concurrentEvictionAndWriterOnSameArchive`).

---

## 2. Requirements (from Phase 3 authorization)

1. An archive cannot be closed while an active write operation is using it.
2. A writer cannot report success when its data was not persisted.
3. Closed archive access must fail explicitly or safely retry through a valid archive instance.
4. Archive eviction must respect active readers and writers.
5. Concurrent writes, flushes, and eviction must preserve data integrity.
6. No silent data loss.
7. No global lock serializing all region writes.
8. Preserve `.lca` format, `.mca` compatibility, entity/POE/POI data, Folia 26.3 / Java 25
   compatibility, and existing public API behavior where possible.

---

## 3. Lifecycle Analysis

### 3.1 How a reference escapes the cache

`LcaRegionFileStorage.getOrOpenRegion()` (lines 849-959) returns the `LcaLiveArchive`
object directly. Ownership is "retained in `regionCache`" (comment at 846), and eviction
(lines 921-947) does:

```
evicted = regionCache.get(eldestKey)
closeArchiveQuietlyWithCompaction(evicted)   // compactIfFragmented + closeWithoutForce/close
regionCache.remove(eldestKey, evicted)
```

Every `LcaRegionFileStorage` public method first calls `getOrOpenRegion(...)` and then
calls a method on the returned archive. The interceptor (`NmsRegionStorageInterceptor`)
also calls `getOrOpenRegion`-backed methods and holds a `DataOutputStream` from
`getChunkDataOutputStream()` (stream `close()` calls `saveChunkNbtBytes` on the captured
archive).

### 3.2 Which methods are synchronized on the archive monitor

All state-mutating archive methods are `synchronized` on `this`: `saveChunkCoW` (3369),
`commitPreEncodedChunkCoW` (3406), `saveChunkNbtBuffer` (2967), `spliceAndCommitChunkFrameCoW`
(2426/2439), `removeChunk` (2993), `compactIfFragmented` (3032), `compact` (3044),
`flush` (3205), `closeWithoutForce` (3228), `close` (3255), `reserveCoWHeadroomSlabs`
(3286), `rollbackCorruptChunkToPriorCoW` (3351), `applyChunkPatchCoW` (3527),
`spliceOutOfOrderSectionCoW` (3592), `persistPointerAndSecDed` (1818), `writeSlabBytes`
(5119), `writeFooterCanary` (5191), `writeSuperblockAndFooter` (5167), dict/allocator
helpers (`registerNewBlockStateId` 4614, `registerNewBiomeId` 4651,
`ensureDictSegmentCapacity` 4684, `allocateSlabs` 4994, `flushDictSegment` 4939,
`ensureBufferCapacity` 5160, etc.).

So `close()` **cannot interleave inside** a synchronized write body. The defect is that
a **stale reference after close** is accepted and silently no-ops. (A non-synchronized
hole also exists: `encodeChunkPayloadForSlab` (3393) runs on a C2ME worker and calls
partially-synchronized dictionary methods; it is handled by the same closed-state guard
plus pinning — see §4.4.)

### 3.3 Additional observation (pinning need)

Between `getOrOpenRegion()` returning an archive and the caller invoking the channel-writing
method, another thread can evict/close it (because the cache has no in-use notion). A
per-archive "active operations" pin lets eviction skip/defer an archive that is currently
being used, avoiding unnecessary retries in the common case. It is not sufficient by
itself because a caller can hold the reference indefinitely (the Phase 2C test does exactly
that), so the closed-state guard + safe retry is the primary guarantee.

---

## 4. Design

### 4.1 Explicit archive lifecycle state (LcaLiveArchive)

Add to `LcaLiveArchive`:

```java
private volatile boolean closed = false;
private volatile LcaRegionFileStorage ownerStorage;   // set by the storage that owns this archive
private final AtomicInteger activeOperations = new AtomicInteger();

public boolean isClosed() { return closed; }

void bindOwnerStorage(LcaRegionFileStorage storage) { this.ownerStorage = storage; }
```

Semantics:

- `close()` and `closeWithoutForce()` (both `synchronized`) set `closed = true` **inside the
  synchronized body, before releasing the monitor** (in `finally` with the channel close).
  Idempotent: a second call sees `closed == true` and returns immediately (channel already null).
- `isChannelOpen()` remains `channel != null && channel.isOpen()` (unchanged contract).
- New `isUsable()` = `!closed`.

### 4.2 "No silent success": closed archive writes fail explicitly

`writeChannelRange(...)` becomes:

```java
private void writeChannelRange(long fileOffset, byte[] src, int srcOffset, int length) throws IOException {
    if (length <= 0) return;
    if (closed) throw new java.nio.channels.ClosedChannelException();
    FileChannel ch = this.channel;
    if (ch == null) {
        if (backingFile != null) throw new java.nio.channels.ClosedChannelException();
        return; // in-memory archive (no backing file): writes stay in buffer
    }
    if (!ch.isOpen()) throw new java.nio.channels.ClosedChannelException();
    ... positional write with `ch` ...
}
```

`writeChannelRangeUnchecked` already wraps `IOException` into `UncheckedIOException`; every
caller that must be transactional already catches `RuntimeException`/`UncheckedIOException`
and rolls back (`commitPreEncodedChunkCoW` line 3468, `saveChunkNbtBuffer` 2981,
`saveChunkCoW` 3378, `spliceAndCommitChunkFrameCoW` etc.), rethrowing an `IOException` — so the
caller gets a **checked failure instead of a success return**. `persistPointerAndSecDed`
becomes:

```java
private synchronized void persistPointerAndSecDed(int chunkIdx) throws IOException {
    if (closed) throw new java.nio.channels.ClosedChannelException();
    if (channel == null || !channel.isOpen()) {
        if (backingFile != null) throw new java.nio.channels.ClosedChannelException();
        return; // in-memory
    }
    ...
}
```

(It currently swallows by returning; making it throw is inside a synchronized method already
called from `commitPreEncodedChunkCoW`'s try block, which rolls back.)

`flush()` on a closed archive: no-op (close already flushed/forced; nothing to persist).
`toByteArray()` on a closed archive: returns the in-memory snapshot (read-only; unchanged).

### 4.3 Safe retry through a valid archive instance (stale reference handling)

Every public write/mutate entry point on `LcaLiveArchive` checks `closed` at the start of
its synchronized body. If closed:

- if `ownerStorage != null`, delegate the whole operation to the **current** archive for the
  same `(regionX, regionZ)` obtained via `ownerStorage.getOrOpenRegion(regionX, regionZ, true)`.
  The live archive opens from disk (the evicted archive flushed its state on close), then the
  operation runs on it (re-encoding/registering dictionary state against the live instance, so
  dictionary IDs are consistent). If the live archive is the same object (impossible if closed)
  or also closed, loop with a small bounded retry count (e.g. 8) and finally throw
  `ClosedChannelException("archive was evicted repeatedly during write")`.
- if `ownerStorage == null` (standalone archive created by `LcaRegionWriter.createEmptyLiveArchive`
  / `openLiveArchive` and explicitly closed by the caller), throw `ClosedChannelException`.

Affected entry points (all get this behaviour):

- `saveChunkCoW` (3369)
- `saveChunkNbtBuffer` (2967) → also used by the `getChunkDataOutputStream` stream's `close()`
- `saveChunkNbtBytes` (2940/2952) — thin wrappers → `saveChunkNbtBuffer`
- `commitPreEncodedChunkCoW` (3406)
- `spliceAndCommitChunkFrameCoW` (2426/2439)
- `applyChunkPatchCoW` (3527), `spliceOutOfOrderSectionCoW` (3592) — package-private
- `removeChunk` (2993) — returns false if nothing to remove; delegate if closed
- `rollbackCorruptChunkToPriorCoW` (3351)
- `reserveCoWHeadroomSlabs` (3286)
- `saveChunkInitial` (3299) — package-private, not synchronized; add closed check + delegate
- `registerNewBlockStateId` (4614) / `registerNewBiomeId` (4651) — dictionary mutation that
  writes dict segments to the channel; delegate to the live archive if closed. Also public
  `registerOrGetBlockStateId` (4606) / `registerOrGetBiomeId` (4643) fast paths read the
  stale `blockStateToId` map (harmless read) and fall through to the synchronized register.
  If the stale archive is closed and the key is present, returning the stale ID is wrong
  for a subsequent commit against the live archive... The retry happens at commit time; but
  the ID was produced by the stale dictionary. To keep dictionary IDs consistent, the
  **public** `registerOrGetBlockStateId` / `registerOrGetBiomeId` / `resolveRuntimeIdToDictId`
  and `resolveDictIdToRuntimeId` should also check `closed` first and delegate to the live
  archive. Note `resolveRuntimeIdToDictId` is synchronized.
- `getChunkDataOutputStream(rx, rz)` (2886) — if closed, delegate to the live archive's stream
  (so the stream's close will target a valid archive; if that gets evicted later the retry
  mechanism handles it).
- `getChunkDataInputStream(rx, rz)` (2872) — if closed, delegate to the live archive (or leave
  as is: read path falls back to file). Delegate for consistency.
- Reads (`readChunkNbtBytes`, `readChunkEntry`, `readRawChunkFrame`, `hasChunk`,
  `getChunkDataInputStream`): already fall back to `backingFile` on closed channel. Add
  `if (closed) return ownerLive().readX(...)` when owner present, to avoid stale in-memory
  state after a reopen (a reopened archive may have advanced state). If no owner, keep
  existing graceful fallback.
- `flush()`: if closed → return (no-op). Storage `flush()` snapshots cache and may include an
  archive that got closed concurrently: no-op is correct since close() flushed.
- `compact()` / `compactIfFragmented()`: if closed → `compactIfFragmented` returns false,
  `compact` throws `ClosedChannelException` (eviction's double-close path calls
  `compactIfFragmented` on an already-closed archive; must be benign → return false).

### 4.4 Active-operation pinning (eviction respects in-flight readers/writers)

Add to `LcaLiveArchive`:

```java
private final AtomicInteger activeOperations = new AtomicInteger();

boolean tryAcquireOperation() {          // returns false if closed
    // increment; recheck closed; if closed, decrement and return false
}
void releaseOperation() { activeOperations.decrementAndGet(); }
int activeOperationCount() { return activeOperations.get(); }
```

`LcaRegionFileStorage` wraps every "get archive, call method" composite in pin/unpin
(`try { archive.tryAcquireOperation() ... } finally { release }`). Crucially, the
storage-level helpers that hand out a stream (`getChunkDataOutputStream`) cannot hold a
pin for the stream's whole lifetime (the stream may be held arbitrarily long; pinning would
keep evicting blocked). The stream is handled by §4.3 retry.

Eviction loop (`getOrOpenRegion` lines 921-947): before closing `evicted`, check
`evicted.activeOperationCount() > 0`; if so, do not close and do not remove from cache this
round — re-queue key to `regionEvictionQueue` (bounded by existing `maxScans`) so a later
eviction attempt handles it. Also `closeRegion`/`close` (explicit/storage shutdown): these
are synchronized on the archive for the archive ops being performed by pinned callers;
waiting is done implicitly by `synchronized`. No global lock is introduced.

This pinning is an optimization/robustness layer: correctness in all cases comes from §4.2
(explicit failure) + §4.3 (safe retry). In particular, eviction of an archive that has a
**pinned operation in progress** skips the close, so the operation completes and persists.

### 4.5 Non-synchronized encode path

`encodeChunkNbtForRegionSlab` (753-789) obtains the archive then calls static
`LcaStreamingNbtEncoder.encodeChunkSlab(archive, ...)`. Wrap this in a pin
(`tryAcquireOperation` / `release`) and if the `UncheckedIOException` cause is
`ClosedChannelException` (archive closed mid-encode) — retry with the live archive via
`getOrOpenRegion` (bounded). The encoder's dictionary registrations use
`registerOrGetBlockStateId/registerOrGetBiomeId`, which §4.3 makes closed-aware.

### 4.6 What the two Phase 2C regression tests now do

1. `streamHeldAcrossLruEviction`: `out` stream holds archive A(0,0). Eviction closes A.
   `out.close()` → `A.saveChunkNbtBuffer` (synchronized) sees `closed`, delegates via
   `ownerStorage.getOrOpenRegion(0,0,true)` → new archive B(0,0) → `B.saveChunkNbtBuffer`
   saves; returns count. `storage.close()` flushes B. Verify storage reopens r.0.0.lca and
   sees chunk. **PASS.**
2. `concurrentEvictionAndWriterOnSameArchive`: writer holds A(0,0), main evicts (closes A),
   writer calls `A.saveChunkCoW(0,0,...)` → `closed` → delegates to owner → live B(0,0) saves
   → returns 193 (>0), no error → persisted. **PASS.**

### 4.7 Compatibility / constraints

- `.lca` / `.mca` formats, chunk/entity/block-entity/POI serialization: **unchanged** (no
  on-disk format or codec change).
- Public API: `getOrOpenRegion` signature unchanged; `LcaLiveArchive` gains `isClosed()`
  (additive). Existing methods keep signatures.
- No global lock: locks remain per-archive monitors + per-storage `ConcurrentHashMap`
  + per-archive `AtomicInteger`.
- Performance: closed-state check is a volatile boolean read on the synchronized hot path
  (negligible); pinning adds one `AtomicInteger` increment/decrement per storage-mediated
  operation; retry path only triggers on eviction-after-obtain (rare).

---

## 5. Files to Change

1. `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionWriter.java`
   - closed flag, owner storage binding, pin methods, closed-aware writeChannelRange /
     persistPointerAndSecDed, retry/delegate in mutating entry points, compact/flush guards.
2. `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionFileStorage.java`
   - bind owner storage on open/create/migrate; pin/unpin around storage-mediated archive
     operations; eviction skips pinned archives; thread-safe retry loop helper.
3. `api/anvil-api/src/test/java/io/github/dailystruggle/anvil/LcaEvictionUseAfterCloseTest.java`
   - keep the two reproduction tests; add the regression matrix (below).

## 6. Regression Test Matrix

| # | Test | Requirement covered |
|---|---|---|
| 1 | `streamHeldAcrossLruEviction` (existing) | stream held across eviction persists |
| 2 | `concurrentEvictionAndWriterOnSameArchive` (existing) | writer starts before eviction, finishes after |
| 3 | `multipleWritersShareSameArchive` | multiple writers, same archive, concurrent |
| 4 | `concurrentEvictionAndChunkSaving` | eviction + save concurrently, verify persisted data |
| 5 | `flushDuringActiveWrites` | flush concurrently with writers; all data persists |
| 6 | `archiveCloseDuringActiveWrites` | explicit close during active writer: either persists or throws, never silent success |
| 7 | `reopenEvictedArchiveVerifiesPersistedData` | reopen after eviction, read back chunk content (not just existence) |
| 8 | `failedWriteNeverReturnsSuccess` | closed standalone archive write throws; no success return |
| 9 | `repeatedConcurrentExecution` | loop N iterations of concurrent eviction+save to catch intermittent failures |
| 10 | `streamHeldAcrossEvictionVerifiesPersistedChunkContent` | verify block name/coords read back from reopened archive |

---

**End of V001_FIX_DESIGN**
