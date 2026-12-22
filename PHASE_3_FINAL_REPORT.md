# PHASE_3_FINAL_REPORT.md — V-001 Fix (Strictly Limited Scope)

**Repository:** LeafCraftDev/LeafAnvil  
**Branch:** `fix/v001-archive-use-after-close` (created from `main` @ `55dbf57`; main untouched)  
**Fix commit:** `9f71d324fa8d39253d75d974f0838a0114ad8ece`  
**Base commit:** `55dbf574340280abb3f901d7baebf7fef7859bfe`  
**Date:** 2026-12-20

---

## 1. Scope Compliance

| Requirement | Status |
|---|---|
| Fix V-001 only | ✅ Only `LcaRegionWriter.java` and `LcaRegionFileStorage.java` changed (+ new regression test file). No changes to V-002..V-007 related code. |
| Separate Git branch, main untouched | ✅ `fix/v001-archive-use-after-close`; `main` still at `55dbf57` |
| No plugin metadata changes | ✅ `plugin.yml` / `paper-plugin.yml` / build files unchanged |
| No production access / no deployment / no conversion | ✅ All tests in temp dirs; isolated Folia test in `.folia-ref/server` |
| No fixes without analyzing lifecycle | ✅ Lifecycle analysis in `V001_FIX_DESIGN.md` |
| No global lock | ✅ Per-archive monitor + per-archive `AtomicInteger` pin; no cross-region lock |
| Report failures and skipped tests | ✅ See §4 |
| Deliverables created | ✅ `V001_FIX_DESIGN.md`, `V001_FIX_IMPLEMENTATION.md`, `V001_REGRESSION_TEST_REPORT.md`, `PHASE_3_FINAL_REPORT.md` |

---

## 2. What Was Fixed

### 2.1 Root cause (Phase 2C reproduced)
- `LcaLiveArchive.close()` / `closeWithoutForce()` set `channel = null`; `writeChannelRange()` and
  `persistPointerAndSecDed()` silently returned when `channel == null || !channel.isOpen()`;
  `commitPreEncodedChunkCoW()` returned `payload.length` (e.g. 193) without checking closed state.
- A writer holding an archive reference across LRU eviction (or a `DataOutputStream` held across
  eviction) got a success return and no exception while the chunk was not persisted.

### 2.2 Fix (commit `9f71d32`, +407/-45 in 2 main files)
1. **Terminal closed state** — `LcaLiveArchive.closed` set inside synchronized
   `close()`/`closeWithoutForce()`; new `isClosed()`.
2. **No silent success** — `writeChannelRange` / `persistPointerAndSecDed` throw
   `ClosedChannelException` when closed (in-memory archives with no backing file still buffer in
   memory, unchanged).
3. **Safe redirect** — every write / dictionary / stream entry point on a closed archive delegates
   to the live archive for the same region via the owning `LcaRegionFileStorage.getOrOpenRegion`
   (bounded depth 16; else throws `ClosedChannelException`). Includes `saveChunkCoW`,
   `saveChunkNbtBuffer`, `saveChunkNbtBytes`, `commitPreEncodedChunkCoW`,
   `spliceAndCommitChunkFrameCoW`, `applyChunkPatchCoW`, `spliceOutOfOrderSectionCoW`,
   `removeChunk`, `saveChunkInitial`, `rollbackCorruptChunkToPriorCoW`,
   `reserveCoWHeadroomSlabs`, `getChunkDataOutputStream`, `getChunkDataInputStream`,
   `registerOrGetBlockStateId`, `registerOrGetBiomeId`, `resolveRuntimeIdToDictId`.
4. **Eviction respects active operations** — storage-mediated operations pin the archive
   (`tryAcquireOperation`/`releaseOperation`); the eviction loop skips pinned archives
   (`activeOperationCount() > 0` → re-queue); `getOrOpenRegion` never returns a closed cached
   archive (eviction `remove()` window).
5. **Flush/compact/close on closed archive** — `flush()` no-op; `compactIfFragmented()` returns
   false; `compact()` throws; `close*()` idempotent.

Full line references: `V001_FIX_IMPLEMENTATION.md`.

---

## 3. Built JAR

- Path: `resource/LeafAnvil/leafanvil-plugin/build/libs/LeafAnvil-0.3.0.jar`
- Size: 2,269,155 bytes
- **SHA-256:** `5b5e9169bb8c6dabb50b312eb025188ef0edb7781efc1e69dc9751ae01e80595`
- Built with: `$GRADLE -PexcludeJdk25 -PexcludeNeoforge :resource:LeafAnvil:leafanvil-plugin:shadowJar`
  (paper-only assembly; fabric/neoforge carriers not built).
- Verified to contain fixed classes: `LcaLiveArchive.isClosed`, `bindOwnerStorage`,
  `delegateToLiveArchive`, `LcaRegionFileStorage.acquirePinnedArchive`,
  `encodeChunkNbtForRegionSlabPinned`, and `isClosed` checks in `getOrOpenRegion`.

---

## 4. Test Results (actual)

| Suite / run | Result |
|---|---|
| `LcaEvictionUseAfterCloseTest` (10 tests: 2 Phase 2C reproduction + 8 new) | **10 passed, 0 failed** — 6 consecutive `--rerun-tasks` runs all green |
| Full `:anvil-api:test` | **388 tests, 0 failures, 0 errors, 3 skipped** |
| Skipped (pre-existing, unrelated) | `ChunkDecodeCostBenchmarkTest` (1), `LcaLayeredPropertyEntropyProofTest` (1), `RealWorldLz4TranscodeTest` (1) |
| `:resource:LeafAnvil:leafanvil-paper:test` | **7 tests, 0 failures** |
| `:resource:LeafAnvil:leafanvil-common:test` | **59 tests, 0 failures** — only with a runtime JUnit-platform force workaround (`-I /tmp/force-junit.gradle`, not committed); without it the module has a **pre-existing** `NoSuchMethodError` at test discovery (reproduced on base `55dbf57`). One timing-sensitive test (`LeafAnvilInterceptorAndConverterTest` line 1257) failed once during a full run and passed on 3/3 reruns + isolation — unrelated to storage. |
| Isolated Folia 26.3 build 31 + Java 25.0.2 boot (fixed jar) | Boot 1 `Done (18.006s)`, Boot 2 `Done (13.944s)`, plugin enabled, 3 worlds attached, 12 `.lca` region files written, **no LeafAnvil errors**; all 12 `.lca` files pass `LcaRegionReader.healRegionBitRot` with `needHeal=0` |
| `leafanvil-fabric` / `leafanvil-neoforge` | Not built/tested (excluded) |

Exact commands and outputs: `V001_REGRESSION_TEST_REPORT.md`.

---

## 5. Compatibility

- `.lca` format, `.mca` transcode/migration, codecs: **unchanged** (no on-disk format change).
- Entities/POI/block-entity data: same storage class → same fix; no codec change.
- Folia 26.3 / Java 25: smoke boot + save OK; JDK 25 `Unsafe::objectFieldOffset` warning from
  `NmsRegionStorageInterceptor` unchanged (pre-existing).
- Public API: signatures preserved except `LcaLiveArchive.removeChunk(int,int)` and
  `rollbackCorruptChunkToPriorCoW(int,int)` now declare `throws IOException` (checked); new
  additive `isClosed()`. All in-repo callers already declare `IOException`/`Exception`.
- Plugin metadata: untouched.

---

## 6. Performance Impact

- One volatile `closed` read per synchronized write path; one `AtomicInteger` inc/dec per
  storage-mediated operation; one `activeOperationCount()` read per eviction candidate.
- Redirect path only executes on a stale (closed) reference — not on the normal path.
- Existing latency/benchmark tests in `:anvil-api:test` pass (`StorageLatencyProbeTest` 11/11,
  `LcaRegionCodecTest` 23/23).

---

## 7. What Remains Untested

- Live client / populated-world multi-region entity, POI, block-entity test on Folia 26.3.
- Abrupt kill / restart recovery on Folia (unit-level crash tests pass).
- Disk-full handling on Folia (unit-level ENOSPC test passes).
- Full MCA→LCA→MCA round-trip on a real world (unit-level migration test passes).
- Fabric / NeoForge modules.

---

## 8. Status

**V-001 fix is implemented, committed on `fix/v001-archive-use-after-close` (`9f71d32`), and all
required regression tests pass.** No deployment performed. Stopping after Phase 3 pending
explicit approval for any deployment or additional changes.

---

**End of PHASE_3_FINAL_REPORT**
