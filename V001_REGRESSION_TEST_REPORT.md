# V001_REGRESSION_TEST_REPORT.md

**Repository:** LeafCraftDev/LeafAnvil  
**Branch:** `fix/v001-archive-use-after-close`  
**Fix commit:** `9f71d324fa8d39253d75d974f0838a0114ad8ece` (parent `55dbf57`)  
**Environment:** Windows 11, JDK 25.0.2 (Temurin), Gradle 9.8.2 (cached distribution)  
**Date:** 2026-12-20

---

## 1. Regression Test Class

`api/anvil-api/src/test/java/io/github/dailystruggle/anvil/LcaEvictionUseAfterCloseTest.java`
(10 tests, all kept from Phase 2C reproduction + 8 new).

| # | Test method | Phase 2C state | After fix | What it verifies |
|---|---|---|---|---|
| 1 | `streamHeldAcrossLruEviction` | FAILED | **PASS** | `DataOutputStream` obtained before eviction, closed after eviction → chunk persisted and readable from a fresh storage |
| 2 | `concurrentEvictionAndWriterOnSameArchive` | FAILED | **PASS** | Writer thread holds archive; eviction closes it; writer `saveChunkCoW` succeeds and chunk persisted |
| 3 | `writerStartsBeforeEvictionFinishesAfter` | new | **PASS** | Writer is *in-flight inside* `saveChunkCoW` (blocked via a latch inside the chunk map's `get("LastUpdate")`); eviction is requested concurrently; writer finishes and persists with correct block name and coordinates |
| 4 | `multipleWritersShareSameArchive` | new | **PASS** | 8 threads write 8 chunks to the same archive concurrently; all 8 chunks persist with correct `xPos` |
| 5 | `concurrentEvictionAndChunkSaving` | new | **PASS** | 24 regions, `maxOpenRegions=2` (continuous eviction), 24 concurrent writers via `writeChunkCompound`; every region's chunk persists with correct `xPos` |
| 6 | `flushDuringActiveWrites` | new | **PASS** | Background flusher calls `storage.flush()` + `flushRegion(0,0)` while 8 writers write 10 chunks each; all 8 chunks persist |
| 7 | `archiveCloseDuringActiveWrites` | new | **PASS** | 8 writers concurrently write; `storage.closeRegion(0,0)` is called mid-write; each writer either returns success (then its chunk MUST exist and be intact — checked) or throws (explicit failure accepted); silent success impossible |
| 8 | `reopenEvictedArchiveVerifiesPersistedData` | new | **PASS** | Evicted archive reopened from disk; verifies `xPos` and first block name (`minecraft:diamond_block`); also checks other regions |
| 9 | `failedWriteNeverReturnsSuccess` | new | **PASS** | Standalone (non-storage) archive closed; `saveChunkCoW`, `saveChunkNbtBytes`, `commitPreEncodedChunkCoW`, `compact`, `getChunkDataOutputStream` all throw `IOException`/`RuntimeException`; reopened archive confirms nothing silently persisted |
| 10 | `repeatedConcurrentExecution` | new | **PASS** | 25 iterations of concurrent eviction + writer; every iteration writer returns success and chunk persists with correct `xPos` |

**Tests verify actual persisted chunk data** (read back via a fresh `LcaRegionFileStorage`:
`doesChunkExist`, `readChunkCompound` → `xPos`, block palette `Name`), not merely absence of
exceptions.

---

## 2. Before Fix vs After Fix (same test class)

Before fix (Phase 2C, commit `55dbf57`, 2 tests):
```
LcaEvictionUseAfterCloseTest > Stream held across LRU eviction: does close() persist the chunk? FAILED
LcaEvictionUseAfterCloseTest > Two threads: eviction thread closes archive while writer thread saves into it FAILED
2 tests completed, 2 failed
[LcaEvictionUseAfterCloseTest] chunk (0,0) exists after stream-close post-eviction: false
[LcaEvictionUseAfterCloseTest] concurrent writer saveChunkCoW returned: 193, error: null
[LcaEvictionUseAfterCloseTest] chunk (0,0) exists after concurrent eviction+save: false
```

After fix (commit `9f71d32`, 10 tests):
```
tests="10" skipped="0" failures="0" errors="0"
[LcaEvictionUseAfterCloseTest] chunk (0,0) exists after stream-close post-eviction: true
[LcaEvictionUseAfterCloseTest] file r.0.0.lca size: 10760
[LcaEvictionUseAfterCloseTest] concurrent writer saveChunkCoW returned: 193, error: null
[LcaEvictionUseAfterCloseTest] chunk (0,0) exists after concurrent eviction+save: true
```

Run command:
```
GRADLE=/c/Users/pooya/.gradle/wrapper/dists/gradle-9.8.2-bin/8wepis63pzuhrlfaiy04bagwu/gradle-9.8.2/bin/gradle
$GRADLE :anvil-api:test --tests "io.github.dailystruggle.anvil.LcaEvictionUseAfterCloseTest" --console=plain
```

### Flakiness check

The 10-test class was run repeatedly (`--rerun-tasks`) after the final race fix:
- 6 consecutive full-class runs: `tests="10" failures="0"` each time.
- (Earlier intermediate version exposed a race in `getOrOpenRegion` returning a just-closed
  cached archive during the eviction `remove()` window; fixed by skipping closed cached entries
  in `getOrOpenRegion` and retrying in `delegateToLiveArchive`. The final 6-run sequence is all green.)

---

## 3. Full `:anvil-api:test` Suite (after fix)

Command:
```
$GRADLE :anvil-api:test --console=plain
```
Result:
```
BUILD SUCCESSFUL
tests=388  skipped=3  failures=0  errors=0
```

- 388 total = 380 pre-existing tests + 8 new regression tests (the 2 Phase 2C tests were already
  in the 380 count before the fix).
- **Skipped (3, pre-existing, unrelated to V-001):**
  - `ChunkDecodeCostBenchmarkTest` — "ADR-120: per-chunk decode cost split and the terrain-square decode" (benchmark)
  - `LcaLayeredPropertyEntropyProofTest` — "Comprehensive Zero-Tax LCA Studies..." (environment/large fixture)
  - `RealWorldLz4TranscodeTest` — "transcodeRealRegions()" (requires external real-world region fixture)
- Key suites passing: `LcaRegionFileStorageTest` (7), `LcaFaultInjectionAndEdgeCaseTest` (8),
  `LcaRegionCodecTest` (23), `stream.LcaBoundedSlabPoolConcurrencyTest` (2), `StorageLatencyProbeTest` (11).

---

## 4. Relevant Module Tests

### 4.1 `:resource:LeafAnvil:leafanvil-paper:test`
```
BUILD SUCCESSFUL
paper tests=7  skipped=0  failures=0  errors=0
```
(`PaperLcaNettyChannelHandlerTest`, `PaperLeafAnvilLcaWireAndSectionTest`)

### 4.2 `:resource:LeafAnvil:leafanvil-common:test`

- **Pre-existing build issue:** running `:resource:LeafAnvil:leafanvil-common:test` directly fails
  at test discovery with
  `java.lang.NoSuchMethodError: 'boolean org.junit.platform.commons.util.ReflectionUtils.returnsVoid(java.lang.reflect.Method)'`
  — a JUnit platform version conflict (`junit-jupiter 5.10.0` + `junit-platform-commons 1.11.3`)
  in that module's test classpath. **Confirmed pre-existing**: reproduced with the V-001 source
  changes stashed (on base `55dbf57`). Not caused by this fix.
- **Workaround used for verification only (not committed):** a Gradle init script forcing
  `junit-platform-{commons,engine,launcher}:1.10.0`:
  ```
  $GRADLE -I /tmp/force-junit.gradle :resource:LeafAnvil:leafanvil-common:test
  ```
  Result: `BUILD SUCCESSFUL`, **59 tests, 0 failures, 0 errors**.
- One timing-sensitive test (`LeafAnvilInterceptorAndConverterTest.coordinatorCompactionCowSaveTicketsAndAuxiliaryHelpers`,
  assertion on `tickDeferredChunkCompaction` at line 1257) failed once during a full-suite run and
  passed on reruns and in isolation (3/3 consecutive `--rerun-tasks` runs) — it does not touch
  the storage code changed by this fix and is flaky/timing-dependent.

---

## 5. Isolated Folia 26.3 Integration Test (after fix)

Environment: `.folia-ref/server` (throwaway dir, fresh generated world, `online-mode=false`,
`level-seed=12345`), Folia 26.3 build 31 (`sha256 c6c4db65…a086e`), Java 25.0.2.

- Built fixed plugin jar:
  ```
  $GRADLE -PexcludeJdk25 -PexcludeNeoforge :resource:LeafAnvil:leafanvil-plugin:shadowJar
  ```
  → `resource/LeafAnvil/leafanvil-plugin/build/libs/LeafAnvil-0.3.0.jar`
  sha256 `5b5e9169bb8c6dabb50b312eb025188ef0edb7781efc1e69dc9751ae01e80595`
  Verified the jar contains the fixed classes (`LcaLiveArchive.isClosed`,
  `bindOwnerStorage`, `delegateToLiveArchive`).
- Boot 1 with fixed jar in `plugins/`: `[LeafAnvil] LeafAnvil (Paper/Folia) enabled`;
  attached `.lca` storage to `testworld`, `testworld_nether`, `testworld_the_end`;
  `Done (18.006s)!`; no LeafAnvil exception.
- Boot 2 (existing world): `Done (13.944s)!`; no LeafAnvil exception.
- Generated 12 `.lca` region files (4 per dimension). Structural verification with
  `LcaRegionReader.healRegionBitRot` over all 12 files:
  ```
  TOTAL=12 needHeal=0
  ```
- Known non-LeafAnvil log lines: JDK 25 `sun.misc.Unsafe::objectFieldOffset` deprecation warning
  from `NmsRegionStorageInterceptor`; `oshi` Windows registry warning. (Folia 26.3 console
  `/stop` NPE and `/save-all` input issue are Folia upstream, reproduced without the plugin in
  Phase 2C.)

---

## 6. Not Executed / Untested (explicit)

- No live clients were connected; no multi-region entity/POI/block-entity world test.
- No abrupt-kill / restart-recovery test on Folia (unit-level crash tests in
  `LcaFaultInjectionAndEdgeCaseTest` still pass).
- No disk-full test on Folia (unit-level ENOSPC test passes).
- No full MCA→LCA→MCA round-trip on a real populated world (unit-level migration test passes).
- `leafanvil-fabric` / `leafanvil-neoforge` modules were not built/tested (excluded in the
  plugin build command; anvil-api change is platform-neutral).

---

**End of V001_REGRESSION_TEST_REPORT**
