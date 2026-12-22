# PHASE_5_FINAL_REPORT.md — Nether/End Section-Origin Round-Trip Fix

**Repository:** LeafCraftDev/LeafAnvil
**Base commit:** `9f71d324fa8d39253d75d974f0838a0114ad8ece` (branch `fix/v001-archive-use-after-close`)
**Phase 5 branch:** `fix/nether-roundtrip-minsectiony`
**Fix commit:** `ad59c6b6e1942a60be05bde6131eb7cde9741efc`
**Built JAR:** `resource/LeafAnvil/leafanvil-plugin/build/libs/LeafAnvil-0.3.0.jar`
**JAR SHA-256:** `5b597089c7678e149f02527787c5be0eeaebbeeafec4f89b8ccb68eea00ff75f`
**`main`:** unchanged at `55dbf574340280abb3f901d7baebf7fef7859bfe`
**Target environment:** Folia 26.3 build 31, Java 25.0.2, Windows 11
**Scope:** the single Nether/End `minSectionY`/`yPos` round-trip regression found in Phase 4. No other change.

---

## 1. Root Cause

`api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionWriter.java`,
`transcodeFromReaderWithVersion(...)`, before the fix:

```java
int minSectionY = -4;                       // hard-coded Overworld floor
int maxSectionY = 19;
...
if (sy < minSectionY) minSectionY = sy;      // only ever lowers, never derives
if (sy > maxSectionY) maxSectionY = sy;
```

The section origin was seeded from an Overworld constant and could only move **down**. A chunk's own
`yPos` — the dimension's minimum block section — was never read. A Nether or End chunk has its lowest
block section at `Y = 0`, so `minSectionY` stayed at `-4` and the archive header and every chunk's
`yPos` were written as `-4`.

### Evidence (`transcodeFromReaderWithVersion` inputs vs. outputs, Phase 4 world)

Ground truth as vanilla Folia 26.3 wrote it:

```
MCA r.-1.-1.mca chunks=230 yPos=-4..-4 sectionY=-5..19 span=25 sectionsPerChunk={24=221, 25=9}
MCA r.-1.0.mca  chunks=360 yPos=-4..-4 sectionY=-5..19 span=25 sectionsPerChunk={24=311, 25=49}
MCA nether r.-1.-1.mca chunks=121 yPos=0..0 sectionY=0..15 span=16 sectionsPerChunk={16=121}
MCA nether r.0.0.mca   chunks=144 yPos=0..0 sectionY=-1..15 span=17 sectionsPerChunk={16=143, 17=1}
```

Two facts this fix depends on, both taken from the real data rather than assumed:

1. **`yPos` is the dimension's section origin, not the lowest entry in `sections`.** An Overworld chunk
   at `yPos=-4` can carry a light-only `Y=-5` section, and a Nether chunk at `yPos=0` can carry a
   light-only `Y=-1` section. Every section below `yPos` observed in the whole Phase 4 world was
   inspected and holds only `SkyLight`/`BlockLight` — no `block_states`:

   ```
   BELOW r.0.0.mca chunk=0,0 yPos=0 sectionY=-1 block_states=absent palette=none data=false sky=false blk=true keys=[Y, BlockLight, starlight.blocklight_state]
   BELOW r.-1.-1.mca chunk=29,29 yPos=-4 sectionY=-5 block_states=absent palette=none data=false sky=true blk=true keys=[Y, SkyLight, starlight.skylight_state, BlockLight, starlight.blocklight_state]
   ```

2. **The full dimension height is stored per archive.** Vanilla writes 16 sections for Nether/End and
   24 block sections for Overworld, plus the boundary sections. Confirmed live (§4).

### Before the fix (re-running the Phase 4 comparator on the same world)

```
lca2 nether r.-1.-1.lca  yPos=-4..-4  sectionY=0..15  span=16  yPos!=lowestY=121
lca2 nether r.-1.0.lca   yPos=-4..-4  sectionY=0..15  span=16  yPos!=lowestY=132
lca2 nether r.0.0.lca    yPos=-4..-4  sectionY=-1..15 span=17  yPos!=lowestY=144
TOTAL chunksCompared=529 semanticChunkDiffs=529
```

Every Nether chunk read back with `yPos=-4` instead of `0`.

---

## 2. The Fix

`LcaRegionWriter.transcodeFromReaderWithVersion` now derives the origin from the source chunks:

```java
int yPosSectionY = Integer.MAX_VALUE;          // min source `yPos`
int lowestBlockSectionY = Integer.MAX_VALUE;   // min section Y that carries `block_states`
int lowestSectionY = Integer.MAX_VALUE;        // min section Y of any kind
int highestSectionY = Integer.MIN_VALUE;       // max section Y of any kind
...
if (highestSectionY != Integer.MIN_VALUE) {
    int origin = yPosSectionY == Integer.MAX_VALUE ? lowestSectionY : yPosSectionY;
    if (lowestBlockSectionY < origin) {
        origin = lowestBlockSectionY;          // block data below yPos must stay addressable
    }
    minSectionY = origin;
    sectionCount = highestSectionY - origin + 1;
} else {
    minSectionY = -4;                          // no sections at all (entities/poi, pre-1.13 roots)
    sectionCount = 24;
}
```

Properties of the rule:

- **No dimension is named.** Overworld, Nether, End and custom dimensions all follow the same
  derivation; `-4`/`0` fall out of the data, not out of a per-dimension branch.
- **`yPos` wins over the lowest section**, so a light-only boundary section below the origin is kept
  out of the addressable range and lands in the format's boundary slot (`minSectionY - 1`), exactly as
  vanilla structures it.
- **A block-bearing section below `yPos` lowers the origin** rather than being dropped. No vanilla
  dimension produces that shape, but the encoder must never silently discard blocks.
- **The span reaches the highest source section**, so an above-top light-only section is also
  preserved.
- **Chunks with no sections** keep the previous `-4`/`24` default, so `entities/`/`poi/` storage and
  pre-1.13 `Level`-wrapped roots are unaffected.

`LcaLiveArchive`, the reader, the CoW path and `entity/poi` handling are untouched. The V-001 fix in
the same file (closed-archive redirect and pinning) is not modified; its regression suite still passes
(§3).

### Diff

```
 .../dailystruggle/anvil/LcaRegionWriter.java       | 47 +++++++++++++++++-----
 1 file changed, 36 insertions(+), 11 deletions(-)
```

---

## 3. Test Results

### New regression suite — `LcaSectionOriginRoundTripTest` (9 tests, all pass)

```
LcaSectionOriginRoundTripTest > Overworld MCA->LCA->MCA keeps minSectionY=-4 and every chunk yPos=-4 PASSED
LcaSectionOriginRoundTripTest > Nether MCA->LCA->MCA keeps minSectionY=0 and every chunk yPos=0 PASSED
LcaSectionOriginRoundTripTest > End MCA->LCA->MCA keeps minSectionY=0 and every chunk yPos=0 PASSED
LcaSectionOriginRoundTripTest > Every valid 16-aligned origin (-4..3) round-trips ... PASSED
LcaSectionOriginRoundTripTest > A source whose sections start above yPos ... PASSED
LcaSectionOriginRoundTripTest > A source whose lowest section sits below yPos with blocks ... PASSED
LcaSectionOriginRoundTripTest > Empty sections, an air-only section, and a block-bearing section ... PASSED
LcaSectionOriginRoundTripTest > A region with only non-voxel/entity-style chunks ... PASSED
LcaSectionOriginRoundTripTest > A section that omits biomes is normalized to the chunk's biome ... PASSED
```

Each round-trip test compares, per chunk: `xPos`, `zPos`, `yPos`, `Status`, `DataVersion`, the section
`Y` list, block palettes, effective biome per section, block-entity ids/positions, and uniform-light
class per section. Two normalizations are explicit and documented:

- an absent light array equals an all-zero array (the codec writes the zero case as absent);
- a section that omits `biomes` receives the chunk's default biome (the codec stores one chunk-level
  default and re-emits it), which leaves the biome of every voxel unchanged.

### Full module suites

| Module | Result |
|---|---|
| `:anvil-api:test` | **397 tests, 0 failures, 0 errors, 3 skipped** (was 388 + 9 new) |
| `:resource:LeafAnvil:leafanvil-paper:test` | **7 tests, 0 failures** |
| `:resource:LeafAnvil:leafanvil-common:test` | **59 tests, 0 failures** — only with the Phase 3 runtime JUnit-platform force workaround (`-I /tmp/force-junit.gradle`, not committed). Without it the module fails at discovery with a **pre-existing** `NoSuchMethodError: ReflectionUtils.returnsVoid`; re-confirmed in this phase by stashing this fix and rerunning (6 executor failures), so it is unrelated to Phase 5. |
| `LcaEvictionUseAfterCloseTest` (V-001) | **10/10 pass** |

The 3 skipped tests, named exactly as Gradle reports them, all opt out through environment
guards (`Assumptions.assumeTrue` / `@EnabledIfEnvironmentVariable`), none of which is set here:

```
anvil-api-ADR-003: ... > Comprehensive Zero-Tax LCA Studies: Structures (.nbt),
    Schematics (.schem/.litematic), World, Lighting & Ticks SKIPPED
ADR-016: real-world chunks transcoded to mode 4 decode identically > transcodeRealRegions() SKIPPED
ChunkDecodeCostBenchmarkTest > ADR-120: per-chunk decode cost split and the terrain-square decode SKIPPED
```

None of the three covers the section origin.

---

## 4. MCA/LCA Round-Trip — All Three Dimensions (live Folia 26.3 world)

Procedure per dimension (`RoundTrip`, Phase 4 comparator, recompiled against the fixed jar): copy the
pristine `.lca` dimension, `convertWorldToMca`, then `convertWorldToLca`, then compare logical NBT per
chunk across `region/`, `entities/`, `poi/`.

### Overworld

```
LCA_TO_MCA scanned=147 converted=147 bytesBefore=21329816 bytesAfter=33017856
MCA_TO_LCA scanned=147 converted=147 bytesBefore=33017856 bytesAfter=23151000
FOLDER region   regions=64/64 compared=3309 semanticDiffs=0 lightOnlyDiffs=3201 missing=0
FOLDER entities regions=62/62 compared=222  semanticDiffs=0 lightOnlyDiffs=0    missing=0
FOLDER poi      regions=21/21 compared=82   semanticDiffs=0 lightOnlyDiffs=0    missing=0
TOTAL chunksCompared=3613 semanticChunkDiffs=0 semanticOnlyLightDiffs=3201 chunkMissing=0 chunkExtra=0 decodeErrors=0
```

### Nether — the regression

```
LCA_TO_MCA scanned=4 converted=4 bytesBefore=211488 bytesAfter=2199552
MCA_TO_LCA scanned=4 converted=4 bytesBefore=2199552 bytesAfter=220448
FOLDER region regions=4/4 compared=529 semanticDiffs=0 lightOnlyDiffs=1 missing=0
TOTAL chunksCompared=529 semanticChunkDiffs=0 semanticOnlyLightDiffs=1 chunkMissing=0 chunkExtra=0 decodeErrors=0
```

**529 → 0 semantic diffs** (was 529 before the fix).

### End

```
LCA_TO_MCA scanned=4 converted=4 bytesBefore=178208 bytesAfter=2199552
MCA_TO_LCA scanned=4 converted=4 bytesBefore=2199552 bytesAfter=182304
FOLDER region regions=4/4 compared=529 semanticDiffs=0 lightOnlyDiffs=1 missing=0
TOTAL chunksCompared=529 semanticChunkDiffs=0 semanticOnlyLightDiffs=1 chunkMissing=0 chunkExtra=0 decodeErrors=0
```

### Origins before and after the round trip

```
[overworld] orig: yPos=-4..-4 sectionY=-5..19 span=25   |  lca2: yPos=-4..-4 sectionY=-5..19 span=25
[nether]    orig: yPos=0..0   sectionY=0..15  span=16   |  lca2: yPos=0..0   sectionY=0..15  span=16
[end]       orig: yPos=0..0   sectionY=0..15  span=16   |  lca2: yPos=0..0   sectionY=0..15  span=16
```

The 1–3201 `lightOnlyDiffs` are the documented absent-vs-zero light equivalence; an unnormalized
comparison reports only those, and a spot check confirmed the arrays were all-zero.

### Live Folia write per dimension

The harness wrote 4 chunks per dimension on a running Folia 26.3 server (`World.save(false)` on the
owning region thread), then the server was stopped and the archives inspected:

| Dimension | Resulting archive | Acks |
|---|---|---|
| Overworld | `yPos=-4..-4 sectionY=-5..19 span=25` on all 64 regions | 4/4 present |
| Nether | `yPos=0..0 sectionY=-1..15 span=17` | 4/4 present |
| End | `yPos=0..0 sectionY=-1..15 span=17` | 4/4 present |

Live Nether and End wrote `yPos=0` with the light-only `Y=-1` boundary retained, and Overworld wrote
`yPos=-4`; the written marker chunks read back at the acked coordinates.

Re-inspecting the live archives after the run confirmed the boundary sections themselves survive
(the Nether's carry `BlockLight` only, the End's `SkyLight` and `BlockLight`):

```
BELOW r.0.0.lca chunk=... yPos=0 sectionY=-1 block_states=absent ... keys=[Y, BlockLight, starlight.blocklight_state]
```

---

## 5. Files Changed

| File | Change |
|---|---|
| `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionWriter.java` | origin derivation in `transcodeFromReaderWithVersion` |
| `api/anvil-api/src/test/java/io/github/dailystruggle/anvil/LcaSectionOriginRoundTripTest.java` | new, 9 tests |

No plugin metadata, no `main`, no V-001 code, no deployment, no production world.

---

## 6. Limitations

- The fixture-based tests use synthetic chunks with uniform light. They verify origin handling, not
  compressed light-array round-tripping, which the live World comparison covers instead.
- The live round-trip reuses the Phase 4 world. It is a freshly generated, briefly played world, not a
  long-played survival world; 3613 Overworld, 529 Nether and 529 End chunks were compared.
- The End was written to and round-tripped here for the first time; the Phase 4 report had not
  covered it.
- `entities/` and `poi/` were included in the Overworld comparison (222 and 82 chunks) but no POI data
  exists in the Nether/End folders of this world.
- Hardware-level faults (power loss, torn sectors) were not exercised in this phase; Phase 4's
  failure-injection results still apply, and this change does not touch the write path.

---

**End of PHASE_5_FINAL_REPORT**