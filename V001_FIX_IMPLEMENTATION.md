# V001_FIX_IMPLEMENTATION.md — V-001 Archive Use-After-Close Fix

**Repository:** LeafCraftDev/LeafAnvil  
**Base commit:** `55dbf574340280abb3f901d7baebf7fef7859bfe` (main, untouched)  
**Branch:** `fix/v001-archive-use-after-close`  
**Fix commit:** `9f71d324fa8d39253d75d974f0838a0114ad8ece`  
**Date:** 2026-12-20

---

## 1. Changed Files

| File | Insertions / Deletions |
|---|---|
| `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionWriter.java` | +243 / -8 |
| `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionFileStorage.java` | +164 / -37 |
| `api/anvil-api/src/test/java/io/github/dailystruggle/anvil/LcaEvictionUseAfterCloseTest.java` (new) | regression tests (10 tests) |

No plugin metadata (`plugin.yml`, `paper-plugin.yml`), no build files, no other files changed.
No `.lca` format, codec, or `.mca` code changed.

---

## 2. Design Summary (see V001_FIX_DESIGN.md for analysis)

Three cooperating mechanisms, no global lock:

1. **Terminal closed-state on `LcaLiveArchive`** (`closed` volatile flag set inside the
   synchronized `close()` / `closeWithoutForce()`).
2. **Never silently succeed**: `writeChannelRange` and `persistPointerAndSecDed` now throw
   `ClosedChannelException` (an `IOException`) when the archive is closed instead of returning.
   In-memory archives (no backing file) keep buffering in memory as before.
3. **Redirect to a live archive instance**: every mutating/stream/dictionary entry point on a
   closed archive retries the operation through the owning `LcaRegionFileStorage`
   (`getOrOpenRegion(regionX, regionZ, true)`) with a bounded retry depth, else throws.
4. **Pinning**: storage-mediated operations pin the archive (`tryAcquireOperation` /
   `releaseOperation`, a per-archive `AtomicInteger`); LRU eviction skips archives with active
   pins; `getOrOpenRegion` never returns a closed cached archive during the eviction `remove()`
   window.

---

## 3. `LcaRegionWriter.java` — exact changes

Line numbers refer to the fixed file at commit `9f71d32`.

### 3.1 Imports
- `java.nio.channels.ClosedChannelException`
- `java.util.concurrent.atomic.AtomicInteger`

### 3.2 New lifecycle fields on `LcaLiveArchive`
- **L818** `private volatile boolean closed = false;`
- **L821** `private volatile LcaRegionFileStorage ownerStorage;` (set by storage via `bindOwnerStorage`)
- **L824** `private final AtomicInteger activeOperations = new AtomicInteger();`

### 3.3 New lifecycle methods on `LcaLiveArchive`
- **L1742** `public boolean isClosed()`
- **L1750** `void bindOwnerStorage(LcaRegionFileStorage storage)` (package-private)
- **L1762** `boolean tryAcquireOperation()` — increment, if `closed` decrement and return false
- **L1771** `void releaseOperation()`
- **L1775** `int activeOperationCount()`
- **L1786** `MAX_REDIRECT_RETRIES = 16`, **L1787** `ThreadLocal<int[]> REDIRECT_RETRY_DEPTH`
- **L1793** `private <T> T delegateToLiveArchive(LiveArchiveCall<T> op)` — bounded (16) retry loop:
  resolves `owner.getOrOpenRegion(regionX, regionZ, true)`, skips `this`/closed candidates
  (up to 64 attempts with yield), invokes `op` on the live archive; throws `ClosedChannelException`
  if no live archive can be reached.
- **L1831** `closedArchiveException(regionX, regionZ)` — `ClosedChannelException` with region message.

### 3.4 Persistence paths no longer silently no-op
- **L1914** `writeChannelRange(...)`:
  - `if (length <= 0) return;`
  - if `closed` or `(channel == null && backingFile != null)` or `(channel != null && !channel.isOpen())`
    → `throw closedArchiveException(regionX, regionZ)`
  - `channel == null` with `backingFile == null` (in-memory archive) → return (unchanged semantics).
- **L1954** `persistPointerAndSecDed(int chunkIdx) throws IOException`:
  - `if (closed) throw closedArchiveException(...)`
  - `channel == null || !channel.isOpen()` with `backingFile != null` → throw; in-memory → return.
  - (signature gained `throws IOException`; its one internal caller in `resolveAndHealLivePointer`
    catches `IOException | RuntimeException`.)

### 3.5 Closed-archive redirect sites (each `if (closed) return delegateToLiveArchive(...)`)
- **L1697** `resolveRuntimeIdToDictId` (wraps IOException in `UncheckedIOException` — public signature unchanged)
- **L2593** `spliceAndCommitChunkFrameCoW` (8-arg overload; 6-arg delegates to it)
- **L3022** `getChunkDataInputStream`
- **L3043** `getChunkDataOutputStream` (wraps IOException in `UncheckedIOException` — signature unchanged)
- **L3129** `saveChunkNbtBuffer`
- **L3156** `removeChunk` (signature now `throws IOException`; all callers already declare it:
  `LcaRegionFileStorage.removeChunk` declares `throws IOException`, the reflection proxy handler
  is in a `throws IOException` lambda, and `LcaRegionFileStorage.createRegionFileInterfaceProxy`
  handler passes exceptions through.)
- **L3485** `saveChunkInitial` (package-private, `throws IOException`)
- **L3544** `rollbackCorruptChunkToPriorCoW` (now `throws IOException`; caller `tryRecoverLiveChunkPointer`
  declares `throws IOException`; the test `LcaRegionCodecTest` method declares `throws Exception`)
- **L3565** `saveChunkCoW`
- **L3605** `commitPreEncodedChunkCoW`
- **L3734** `applyChunkPatchCoW`
- **L3804** `spliceOutOfOrderSectionCoW`
- **L4816** `registerOrGetBlockStateId`; **L4826** `registerNewBlockStateId`
- **L4862** `registerOrGetBiomeId`; **L4877** `registerNewBiomeId`
  (these four wrap any IOException in `UncheckedIOException`; signatures unchanged)

### 3.6 Close / flush / compact guards
- **L3401** `closeWithoutForce()`: early return if `closed`; `closed = true;` in `finally`
  before `channel.close()`/`channel = null`.
- **L3432** `close()`: early return if `closed`; `closed = true;` in `finally`.
- **L3194** `compactIfFragmented`: returns `false` if `closed` (so the double-close eviction path
  and concurrent close are benign no-ops).
- **L3209** `compact()`: throws `closedArchiveException` if `closed`.
- **L3373** `flush()`: returns immediately if `closed` (close already flushed/forced).
- **L3466** `reserveCoWHeadroomSlabs`: throws `UncheckedIOException(closedArchiveException)` if `closed`.

---

## 4. `LcaRegionFileStorage.java` — exact changes

Line numbers refer to the fixed file at commit `9f71d32`.

- **L315** `private LcaLiveArchive acquirePinnedArchive(int regionX, int regionZ, boolean createIfAbsent)`:
  loops (max 256 attempts, yield every 8): checks `regionCache.get(key)` → `tryAcquireOperation()`;
  else `getOrOpenRegion(...)` → `tryAcquireOperation()`. Returns pinned archive or `null` (absent).
- **L342** `private static void releasePinnedArchive(LcaLiveArchive archive)` → `releaseOperation`.
- Pin-wrapped storage operations (`acquirePinnedArchive` + `try/finally releasePinnedArchive`):
  - **L608** `resolveRuntimeIdToDictId`
  - **L621** `registerBlockStateInRegion`
  - **L634** `registerBiomeInRegion`
  - **L697** `commitAndGetSplicedChunkFrameCoW` (8-arg)
  - **L763** `writeChunkCompound`
  - **L784** `writeChunkNbtBytes`
  - **L807** `writeChunkNbtBuffer`
  - **L903** `commitPreEncodedChunkSlab` (byte[] overload; ByteBuffer overload delegates)
  - **L940** `removeChunk`
- **L845** `encodeChunkNbtForRegionSlabPinned(regionX, regionZ, EncodeSlabFn)` — pins the archive
  for the encode; catches `UncheckedIOException` with `ClosedChannelException` cause and retries
  (up to 16 attempts) against the live archive; **L870** `EncodeSlabFn` functional interface.
  Used by **L840** (byte slice) and **L885** (ByteBuffer) `encodeChunkNbtForRegionSlab`.
- **L964** `getOrOpenRegion`: cache hit with `cached.isClosed()` → `regionCache.remove(key, cached)`
  and re-open (never return a closed archive during the eviction `remove()` window).
- **L980** joined future path: `joined.isClosed()` → continue.
- **L1001** recheck path: `recheck.isClosed()` → remove and fall through.
- **L1040** after opening/creating an archive: `result.bindOwnerStorage(this)` before caching.
- **L1063** eviction loop: if `evicted.activeOperationCount() > 0` → re-queue key
  (`regionEvictionQueue.offer(eldestKey)`) and continue — eviction respects active readers/writers.

---

## 5. Concurrency / Deadlock Analysis

- **No global lock introduced.** Locks: per-archive monitor (`synchronized (this)`), per-storage
  `ConcurrentHashMap`/`ConcurrentLinkedQueue`, per-archive `AtomicInteger` pin. The redirect path
  holds the closed archive's monitor while calling `owner.getOrOpenRegion(...)` and the live
  archive's synchronized method; lock order is always closed → live (a single direction), and the
  depth is bounded to 16 levels, so no cycle can form between two archives (an archive that is
  "live" is never a closed predecessor of another in the same chain).
- **Close vs active write:** `close()` and every write method are synchronized on the archive,
  so a close cannot interleave mid-write; a write that entered before close completes and persists
  before close proceeds. After close, a stale reference either redirects to the live archive or
  throws.
- **Eviction vs pinned operation:** eviction checks `activeOperationCount() > 0` before closing;
  a pinned archive is skipped and re-queued. (There is a benign race where eviction sees count 0
  just before a pin; in that case `close()` waits on the archive monitor for the in-flight
  synchronized write to finish — the write persists.)
- **Throughput:** pinning adds one `AtomicInteger` increment/decrement per storage-mediated
  operation and one volatile boolean check per persisted write path. Under the regression stress
  tests (`maxOpenRegions=2`, 24 concurrent region writers), the cache-hit pin path does not
  serialize unrelated regions.

---

## 6. Compatibility

- `.lca` binary format and codec paths untouched.
- `.mca` migration / transcode untouched.
- Entities/POI storage kinds (`storageKind` 1/2) use the same `LcaRegionFileStorage`, so they
  receive the same fix automatically.
- Public method signatures unchanged except:
  - `LcaLiveArchive.removeChunk(int,int)` and `rollbackCorruptChunkToPriorCoW(int,int)` now declare
    `throws IOException` (checked exception added). Existing callers in the repository already
    declare `throws IOException` / `throws Exception`; external callers compiled against the old
    signature would need to handle `IOException`, which is the intended "fail explicitly" contract.
  - New `LcaLiveArchive.isClosed()` (additive).
- No change to `plugin.yml` / `paper-plugin.yml` (`api-version`, `folia-supported`, etc.).
- Java 17 source level (anvil-api) compatible; verified on JDK 25.0.2 and Folia 26.3 build 31.

---

## 7. Performance Impact

- Added cost per persisted operation: one volatile read (`closed`) inside synchronized write
  paths + one `AtomicInteger` inc/dec per storage-mediated op (pinning).
- Eviction loop: one `activeOperationCount()` read per eviction candidate.
- Redirect path only runs on a stale (closed) archive — not on the normal path.
- Existing benchmark/latency tests in `:anvil-api:test` (`StorageLatencyProbeTest`,
  `LcaRegionCodecTest` empirical/warm path) pass; no regression observed in the full suite run.

---

## 8. Verification Summary

See `V001_REGRESSION_TEST_REPORT.md` and `PHASE_3_FINAL_REPORT.md` for full outputs.
Summary: `:anvil-api:test` 388 tests / 0 failures / 3 skipped (pre-existing skips);
`leafanvil-paper:test` 7/7; `leafanvil-common:test` 59/59 (with a pre-existing JUnit platform
version conflict worked around at test-run time only, not committed — see final report);
isolated Folia 26.3 build 31 boot + save with fixed plugin jar: 12 valid `.lca` files, 0 heal
issues, no LeafAnvil errors.
