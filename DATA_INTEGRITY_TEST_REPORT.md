# DATA_INTEGRITY_TEST_REPORT.md

**Repository:** LeafCraftDev/LeafAnvil @ `55dbf574340280abb3f901d7baebf7fef7859bfe`  
**Date:** 2026-12-19  
**Environment:** JDK 25.0.2 (Temurin), Gradle 9.8.2, Windows 11; Folia 26.3 build 31 in isolated `.folia-ref/server`  
**Scope:** Unit tests executed this session + integration smoke; untested items listed separately.

---

## 1. Tests Actually Executed

### 1.1 Full `:anvil-api:test` suite

Command:

```
GRADLE=/c/Users/pooya/.gradle/wrapper/dists/gradle-9.8.2-bin/8wepis63pzuhrlfaiy04bagwu/gradle-9.8.2/bin/gradle
$GRADLE :anvil-api:test --console=plain
```

Result (from JUnit XML reports under `api/anvil-api/build/test-results/test/`):

```
tests=380  skipped=3  failures=2  errors=0
```

- The 2 failures are the two new tests in `LcaEvictionUseAfterCloseTest`, **both asserting that a
  write must not be silently lost** (the tests are written to fail if the defect is present).
- The 3 skipped are pre-existing benchmark/environment tests:
  `ChunkDecodeCostBenchmarkTest`, `LcaLayeredPropertyEntropyProofTest`, `RealWorldLz4TranscodeTest`.

### 1.2 New reproduction tests (deterministic)

`api/anvil-api/src/test/java/io/github/dailystruggle/anvil/LcaEvictionUseAfterCloseTest.java`

| Test | Result | What it does |
|---|---|---|
| `streamHeldAcrossLruEviction` (line 126) | **FAILED** (assertion at line 174) | Open stream for region (0,0) with `maxOpenRegions=1`; write NBT; open regions (1,0),(2,0) to force LRU eviction of (0,0); then `stream.close()`; reopen storage and assert chunk (0,0) exists |
| `concurrentEvictionAndWriterOnSameArchive` (line 60) | **FAILED** (assertion at line 118) | Writer thread holds archive for (0,0), waits on latch; test thread evicts (0,0) by opening (1,0),(2,0); writer then calls `saveChunkCoW(0,0,...)`; assert no error, positive return value, and chunk persisted |

Unedited test output (JUnit XML `<system-out>`):

```
[LcaEvictionUseAfterCloseTest] chunk (0,0) exists after stream-close post-eviction: false
[LcaEvictionUseAfterCloseTest] file r.0.0.lca size: 10504
[LcaEvictionUseAfterCloseTest] concurrent writer saveChunkCoW returned: 193, error: null
[LcaEvictionUseAfterCloseTest] chunk (0,0) exists after concurrent eviction+save: false
```

Unedited failure messages:

```
LcaEvictionUseAfterCloseTest > Stream held across LRU eviction: does close() persist the chunk? FAILED
  org.opentest4j.AssertionFailedError: Chunk written through a stream that was closed after the archive
  was evicted must not be silently lost ==> expected: <true> but was: <false>
    at ...LcaEvictionUseAfterCloseTest.streamHeldAcrossLruEviction(LcaEvictionUseAfterCloseTest.java:174)

LcaEvictionUseAfterCloseTest > Two threads: eviction thread closes archive while writer thread saves into it FAILED
  org.opentest4j.AssertionFailedError: Concurrent eviction thread closed the archive while the writer thread
  saved a chunk; saveChunkCoW returned success but the chunk was silently lost ==> expected: <true> but was: <false>
    at ...LcaEvictionUseAfterCloseTest.concurrentEvictionAndWriterOnSameArchive(LcaEvictionUseAfterCloseTest.java:118)
```

Determinism: test class executed 3 additional consecutive times — identical results each time
(`concurrent writer saveChunkCoW returned: 193, error: null`).

### 1.3 Pre-existing relevant unit tests (passed this session)

| Suite | Tests | Result | Covers |
|---|---|---|---|
| `LcaRegionFileStorageTest` | 7 | 0 fail | concurrent createIfAbsent; LRU eviction closes without force (asserts `evictedRegion0.isChannelOpen() == false` at line 198 **but does not write to the evicted archive afterwards**); lazy .mca migration preserves chunk NBT; chunk stream concurrent round-trip; Mode A/B parity |
| `LcaFaultInjectionAndEdgeCaseTest` | 8 | 0 fail | ENOSPC rollback; missing footer / torn syndrome recovery; live SEC-DED bit-flip healing; LRU eviction compaction (no concurrent writer); Mode A/B |
| `stream.LcaBoundedSlabPoolConcurrencyTest` | 2 | 0 fail | bounded slab pool L1/L2 concurrency |
| `LcaRegionCodecTest` etc. | ~23 | 0 fail | codec parity |

**Coverage gap identified:** the existing LRU eviction test verifies the channel is closed after
eviction (`LcaRegionFileStorageTest.java:198`) but never performs a write on the evicted handle
afterwards, so the silent-loss defect (V-001) was previously untested.

---

## 2. Integration Smoke: Folia 26.3 build 31 + LeafAnvil 0.3.0 (isolated dir)

Directory: `.folia-ref/server` (throwaway, inside repo — NOT a production world; freshly generated
`testworld` with `level-seed=12345`, `online-mode=false`, `view-distance=4`).

| Step | Result |
|---|---|
| Folia 26.3 build 31 boots on Java 25.0.2 | `Done (16.699s)! For help, type "help"` |
| Build LeafAnvil plugin jar (`-PexcludeJdk25 -PexcludeNeoforge :resource:LeafAnvil:leafanvil-plugin:shadowJar`) | BUILD SUCCESSFUL in 44s; `LeafAnvil-0.3.0.jar` (2.2 MB) |
| Boot Folia 26.3 with plugin in `plugins/` | `[LeafAnvil] LeafAnvil (Paper/Folia) enabled (.lca world save & LCA_NET_V1 wire stream active).`; attached `.lca` storage to `testworld`, `testworld_nether`, `testworld_the_end` |
| Startup chunk save | 4 `.lca` region files per dimension under `testworld/dimensions/minecraft/<dim>/region/`; **no `.mca` files**; no LeafAnvil exception |
| Console `save-all` piped on stdin | `Unknown or incomplete command` (console input parsing) — not investigated |
| Console `stop` piped on stdin | NPE in Folia's `Commands.executeCommandInContext(Commands.java:473)` — **identical NPE reproduced without the plugin installed**, so Folia 26.3 console behavior, not LeafAnvil |
| Read back `.lca` files | Not attempted in this session |

---

## 3. Required Integration Tests — Status

The Phase 2C request listed these integration tests. **Only what is marked EXECUTED was actually
run.** None of the items below were run against a client-populated/populated world.

| # | Required test | Status | Note |
|---|---|---|---|
| 1 | Multiple active regions saving chunks concurrently (exact Folia 26.3 + Java 25) | **NOT EXECUTED** | No player/client simulation; only startup spawn-area chunks saved |
| 2 | Concurrent chunk load and save operations | **NOT EXECUTED** | Same |
| 3 | Concurrent archive flush and close | **PARTIALLY EXECUTED at unit level** | New `concurrentEvictionAndWriterOnSameArchive` test (storage API layer, not Folia server); **FAILED** (V-001) |
| 4 | Repeated server save cycles | **NOT EXECUTED** | Only single startup save; console `save-all` not recognized in piped input |
| 5 | Abrupt process termination during writes | **NOT EXECUTED** | Process was terminated by `timeout` after boot; no targeted kill-during-write test |
| 6 | Restart and recovery after interrupted writes | **NOT EXECUTED** | Existing unit test `LcaFaultInjectionAndEdgeCaseTest` Pillar 2 covers torn footer / syndrome on a synthetic `.lca` (passed), but not on Folia-lived worlds |
| 7 | MCA → LCA → MCA round-trip integrity | **PARTIALLY EXECUTED at unit level** | `LcaRegionFileStorageTest.lazyMigrationPreserveData` (mca→lca→read via AnvilReader) passed; full MCA→LCA→MCA write-back on a real world NOT executed |
| 8 | Chunk data, entities, block entities, POI metadata verification | **NOT EXECUTED** | No real world with entities; storage-layer entity/poi storage directories not exercised on Folia |
| 9 | Disk-full and failed-write handling | **PARTIALLY EXECUTED at unit level** | `LcaFaultInjectionAndEdgeCaseTest` Pillar 1 ENOSPC rollback passed (synthetic); not on Folia |

---

## 4. Data Integrity Findings

### 4.1 Defect reproduced: silent loss on write to evicted (closed) archive

- Mechanism: `LcaRegionWriter.LcaLiveArchive.close()` (line 3255-3279) sets `channel = null` in its
  `finally` (line 3275). `writeChannelRange` (1787-1790) and `persistPointerAndSecDed` (1818-1821)
  return immediately when `channel == null || !channel.isOpen()`. `commitPreEncodedChunkCoW`
  (3406-3487) does not check closed state and returns `payload.length` (e.g. 193) after updating
  the in-memory buffer — so the caller sees success and no exception while nothing is written to
  disk.
- Affected entry points (all obtain an archive reference from `getOrOpenRegion` and may hold it
  across an eviction/close):
  - `LcaRegionFileStorage.getChunkDataOutputStream` (467-471) — stream captures the archive.
  - `writeChunkCompound` (700-709), `writeChunkNbtBytes` (714-726), `writeChunkNbtBuffer`
    (733-745), `commitPreEncodedChunkSlab` (795-806/812-829), `encodeChunkNbtForRegionSlab`
    (753-789), `commitAndGetSplicedChunkFrameCoW` (613-656), `resolveRuntimeIdToDictId` (562-570),
    `registerBlockStateInRegion` (576-579), `registerBiomeInRegion` (585-588) — all call
    `getOrOpenRegion(...)` and then invoke a method on the returned archive.
  - `LcaRegionFileStorage.flush()` (1094-1107) iterates a snapshot `new ArrayList<>(regionCache.values())`
    and calls `archive.flush()`; on a closed archive `flush()` (`synchronized`, 3205-3220) returns
    safely when `dirty` is false (no crash); `flushRegion` (1051-1056) and `closeRegion`
    (1061-1073) similarly.
  - `LcaRegionFileStorage.close()` (1114-1146) clears the cache immediately
    (`regionCache.clear()` at 1119) then closes archives from a snapshot; a concurrent writer that
    got an archive before the clear can then write to a closed archive silently.
- Trigger condition: `regionCache.size() > maxOpenWriteArchives` (default 128 per storage folder,
  `LcaRegionFileStorage.java:51-52, 149, 249`), or explicit `closeRegion`/`storage.close()`.
- Not reproduced on live Folia 26.3 (no >128 open-region scenario exercised).

### 4.2 No other data-integrity defects observed in executed tests

- Existing 378 unit tests (excluding the 2 new failing assertions) passed: codec parity, crash
  consistency, ENOSPC rollback, SEC-DED healing, concurrency of bounded slab pool, migration
  round-trip at unit level.
- Folia 26.3 boot smoke produced valid-looking `.lca` region files (4 per dimension) with no
  plugin exceptions.

---

## 5. Untested Assumptions (explicit)

- That V-001 triggers under normal Folia 26.3 operation (requires >128 simultaneously open region
  archives per storage folder or concurrent close). Default `maxOpenWriteArchives=128` is
  configurable via `-Dleafanvil.storage.maxOpenRegions`.
- That the Folia 26.3 `RegionFileStorage.write` path (single method open→write→close) can interleave
  with eviction on another thread (the stream lives only for the duration of that method).
- That `LcaStreamingNbtEncoder.buildGlobalStatePackedLightV1` (`idToBlockState` iteration) vs
  `rollbackDictionaryToBookmark` shrink is reachable in practice.
- Data integrity for entities / POI / block entities on a populated world.
- Behaviour with Java 25 `Unsafe` terminal deprecation beyond the startup warning.
- Behaviour with `api-version: '1.20'`/`'1.21'` on server 26.3 over long runs.

---

**End of DATA_INTEGRITY_TEST_REPORT**
