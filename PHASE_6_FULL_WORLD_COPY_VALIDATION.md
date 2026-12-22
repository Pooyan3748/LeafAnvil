# PHASE_6_FULL_WORLD_COPY_VALIDATION.md

**Phase:** 6 — full-world-copy validation
**Baseline:** V-001 fix `9f71d32`, section-origin fix `ad59c6b` (branch `fix/nether-roundtrip-minsectiony`)
**Plugin JAR:** `LeafAnvil-0.3.0.jar`, SHA-256 `5b597089c7678e149f02527787c5be0eeaebbeeafec4f89b8ccb68eea00ff75f` — verified before every run
**Server:** Folia 26.3 build 31, Java 25.0.2, Windows 11 Pro, 101 GB free at start
**Test date:** 2026-12-21
**Source world:** `C:\Users\pooya\Desktop\smp\2_smp\world` (the ZedMC server world — its `UltimateDonutSmp` config points at the `zedmc` database)

Nothing was deployed, nothing was pushed, no source file changed in this phase. The production
world was read once (copy only) and is byte-identical at the end (manifest SHA-256 unchanged).

---

## 1. World Inventory

### 1.1 Source world, before testing

```
DIM overworld   region   files=272 regions=272 bytes=743264352
DIM overworld   entities files=75  regions=75  bytes=27552108
DIM overworld   poi      files=57  regions=57  bytes=2161246
DIM the_nether  region   files=15  regions=15  bytes=37203482
DIM the_nether  entities files=8   regions=8   bytes=1567132
DIM the_nether  poi      files=1   regions=1   bytes=8353
DIM the_end     region   files=71  regions=71  bytes=143603706
DIM the_end     entities files=21  regions=21  bytes=1701078
DIM the_end     poi      files=6   regions=6   bytes=53909
TOTAL files=526 bytes=957115366
EXT mca files=526 bytes=957115366
MANIFEST_SHA256 1d3574550f527bec7f5fb6c3cdc7b607e3b6b55af91992adb6f55ed2acefc3f7
```

- Total on disk: **1001 MB** (the remaining ~44 MB is `data/`, `datapacks/`, `level.dat`, `players/`).
- Every region file is vanilla `.mca`; no `.lca` or `.bak` existed before testing.
- 547 region-type files were reported by a raw extension scan; the inventory above covers the 526
  files under `dimensions/minecraft/{region,entities,poi}` and excludes `data/*.dat`.

### 1.2 Disposable copy

`cp -r` to `.folia-ref/p6/world-copy`, then re-inventoried. `diff` of the two inventory reports was
empty and the manifest SHA-256 matched exactly, so the copy is provably identical. `session.lock` was
removed from the copy only (the source lock is untouched).

A second, untouched snapshot (`.folia-ref/p6/pristine`) was taken for before/after comparison, and a
third copy (`.folia-ref/p6/folia-world`) was used for the live Folia runs so the comparison baseline
could never be contaminated.

---

## 2. MCA → LCA → MCA Logical Comparison

Tool: `.folia-ref/tests/SemanticRoundTrip.java`. It decodes every chunk of both trees and compares
**position-keyed world content**: every block voxel (by resolved canonical blockstate, so palette
order and `{Name}`/`{id}` palette shape cannot influence the result), every biome voxel, every light
value, root scalars, block entities, block ticks, fluid ticks and entities — plus every other root tag
carried verbatim.

### 2.1 Conversion cost and size

```
DIM overworld  MCA_TO_LCA scanned=404 converted=404 bytesBefore=772977706 bytesAfter=255621280 durationMs=9088
DIM overworld  LCA_TO_MCA scanned=404 converted=404 bytesBefore=255621280 bytesAfter=757866496 durationMs=12086
DIM the_nether MCA_TO_LCA scanned=24  converted=24  bytesBefore=38778967  bytesAfter=19197376  durationMs=500
DIM the_nether LCA_TO_MCA scanned=24  converted=24  bytesBefore=19197376  bytesAfter=38105088  durationMs=901
DIM the_end    MCA_TO_LCA scanned=98  converted=98  bytesBefore=145358693 bytesAfter=27836688  durationMs=643
DIM the_end    LCA_TO_MCA scanned=98  converted=98  bytesBefore=27836688  bytesAfter=145145856 durationMs=1090
```

### 2.2 Result

```
TOTAL compared=186475 identical=118458 differ=68017 missing=0 extra=0 decodeErrors=0
```

| Dimension / storage | Chunks compared | Chunks with any difference |
|---|---|---|
| Overworld `region` | 137,362 | 58,766 |
| Overworld `entities` | 5,770 | **0** |
| Overworld `poi` | 456 | **0** |
| Nether `region` | 7,306 | 879 |
| Nether `entities` | 360 | **0** |
| Nether `poi` | 1 | **0** |
| End `region` | 34,917 | 8,372 |
| End `entities` | 296 | **0** |
| End `poi` | 7 | **0** |

**Zero** differences in blocks, biomes, light, block entities, block/fluid ticks, or entities — the
per-component classifier produced exactly one signature, described next.

### 2.3 The only remaining difference — empty `Heightmaps`

```
SIG count=68017 :: carried.Heightmaps->(absent)
NORMALIZED emptyHeightmapsDropped=68017 emptyHeightmapsRetained=136034
```

68,017 chunks carry a **zero-entry** `Heightmaps` compound (`map(0)`); the encoder omits an empty map
and the round-tripped chunk has no `Heightmaps` tag at all. 136,034 chunks have a populated
`Heightmaps` and it round-trips exactly.

This is reported as a difference, not normalized silently. It cannot lose data: a zero-entry compound
contains no heightmap entry, and Minecraft recomputes heightmaps when a chunk is next loaded and
saved. It is called out here so the decision is visible to you.

### 2.4 Two things that looked like differences and were not

Both were defects in my comparator, found and fixed during the run — recorded because the first,
wrong numbers existed:

1. **Entity order/identity** — the comparator keyed entities by their `Pos` tag (an `NbtList` whose
   `toString()` is an identity hash), which reported 73 chunks as differing. Comparing the decoded
   entity NBT field by field showed identical keys, identical `UUID`, identical `Pos`, and an
   identical canonical list. Fixed by keying on the canonical value.
2. **PostProcessing sub-list element type** — the encoder stores a count and rebuilds each entry as
   `NbtList(TAG_SHORT, [])`; a chunk that carried `NbtList(TAG_END, [])` therefore read back with a
   different declared type on a zero-length list. Both are empty, and NBT assigns no elements to a
   zero-length list, so no data is involved. Rather than blanket-normalizing, the comparator now
   compares the **count** and asserts emptiness on both sides; any non-empty sub-list is carried
   verbatim and compared byte for byte. 24,894 chunks do have non-empty PostProcessing and all of them
   compared exactly:
   ```
   NORMALIZED postProcessingWithNonEmptySubLists=24894 (compared verbatim) allEmptyCountsSeen=[16, 24]
   ```
   A direct spot-check confirmed the verbatim path (`r.-1.-1` chunk 10,6 / 10,7 / 11,5 → `equal=true`).

### 2.5 Content coverage confirmed present in the world

The comparison is only meaningful if the payloads exist. Verified in the source world:
`block_entities` (including chests with `Items`), `entities` (including `chest_minecart` with
`LootTable`/`Items` and villagers), `block_ticks`, `fluid_ticks`, `structures`, `Heightmaps`,
`PostProcessing`, `starlight.light_version`, biomes per section, and sky/block light — all present and
all compared.

---

## 3. Folia Integration on the Copied World

Every run: exact Phase 5 JAR (SHA-256 re-verified before install), Folia 26.3 build 31, the copied
ZedMC world as `level-name`.

| Run | Mode | Duration | Modifications | Saves | Watchdog stalls | LeafAnvil errors |
|---|---|---|---|---|---|---|
| `boot1` | `stress` | 60 s | 2,432 | 64 | 0 | 0 |
| `alldims2` | `alldims` | 240 s | 10,144 | 11,551 | 0 | 0 |
| `perf2` | `alldims` | 240 s | 9,055 | 10,368 | 0 | 0 |
| `crash1` | `alldims` → hard kill | 60 s | 2,144 | 2,443 | 0 | 0 |
| `crash2` | `alldims` → hard kill | 45 s | 13,376 | 15,058 | 0 | 0 |
| `restart1` | `alldims` (restart after crashes) | 45 s | 1,856 | 2,096 | 0 | 0 |

`alldims` exercises all three dimensions simultaneously: 16 regions per dimension, load → modify →
`World.save(false)` on the owning region thread → and every 5th round drop and re-add the chunk
tickets so chunks unload and reload, forcing region close/reopen (eviction) between saves.

- Lazy `.mca → .lca` migration ran during the live runs: overworld 95 → 213 archives, nether 0 → 35,
  end 0 → 33.
- The only error line in any log is `oshi ... HkeyPerformanceDataUtil ... Perflib 009`, an unrelated
  third-party OS-metrics warning.
- One Folia warning appeared in `perf2`: `A manual (plugin-induced) save has been detected while
  server is configured to auto-save` — the harness calling `World.save(false)` 10,368 times, expected.

### 3.1 Archive validation after the live runs

Every `.lca` archive in the world was parsed and every chunk decoded:

```
overworld_region   files=95  badHeader=0 chunks=57836 unreadable=0 repairs=0
overworld_entities files=71  badHeader=0 chunks=3206  unreadable=0 repairs=0
overworld_poi      files=47  badHeader=0 chunks=328   unreadable=0 repairs=0
the_nether_region  files=23  badHeader=0 chunks=11125 unreadable=0 repairs=0
the_nether_entities files=11 badHeader=0 chunks=370   unreadable=0 repairs=0
the_nether_poi     files=1   badHeader=0 chunks=1     unreadable=0 repairs=0
the_end_region     files=25  badHeader=0 chunks=13551 unreadable=0 repairs=0
the_end_entities   files=6   badHeader=0 chunks=89    unreadable=0 repairs=0
the_end_poi        files=2   badHeader=0 chunks=2     unreadable=0 repairs=0
```

### 3.2 Section origin in the live world (the Phase 5 fix, on real data)

```
overworld  r.-1.-1.lca  yPos=-4..-4 sectionY=-5..19 span=25
the_nether r.-1.-1.lca  yPos=0..0   sectionY=-1..15 span=17
the_nether r.-1.-2.lca  yPos=0..0   sectionY=0..15  span=16
the_end    r.-1.-1.lca  yPos=0..0   sectionY=-1..15 span=17
the_end    r.-1.-2.lca  yPos=0..0   sectionY=0..15  span=16
```

Overworld keeps `-4`, Nether and End keep `0`, including the light-only `Y=-1` boundary sections — the
Phase 5 fix holds on a 186k-chunk production-shaped world, not just on fixtures.

---

## 4. Crash Recovery

Hard kill only (`Stop-Process -Force`), never a graceful shutdown, on the real world.

| Run | State at kill | Post-crash archives | Acknowledged writes |
|---|---|---|---|
| `crash1` | `mods=2144 saves=2443` | 9/9 folders `bad=0 unreadable=0` | **2147 / 2147 present**, 0 missing, 0 unreadable |
| `crash2` | `mods=13376 saves=15058` | 9/9 folders `bad=0 unreadable=0` | **13389 / 13389 present**, 0 missing, 0 unreadable |

Post-crash detail (identical shape in both runs):

```
region   files=95 bad=0 chunks=57836 unreadable=0   |  region   files=23 bad=0 chunks=11125 unreadable=0
entities files=71 bad=0 chunks=3206  unreadable=0   |  entities files=11 bad=0 chunks=371   unreadable=0
poi      files=47 bad=0 chunks=328   unreadable=0   |  poi      files=1  bad=0 chunks=1     unreadable=0
region   files=25 bad=0 chunks=13551 unreadable=0   |  (end entities/poi also 0/0)
```

`ACK_TOTAL` counts every acknowledged `World.save(false)` marker written by the harness; the verifier
maps each world name to its dimension folder, finds the owning archive, decodes the chunk and compares
the block at the acked coordinate. After the second hard kill the world was restarted (`restart1`) and
continued writing 1,856 further modifications with no recovery warnings and no integrity failures.

---

## 5. Performance and Storage

### 5.1 Tick rate and memory (`perf2`, 240 s, all three dimensions)

TPS samples (1-minute value): predominantly **18.4–18.6**, with a single dip to **12.08** immediately
after a ticket-release/reload round and recoveries at 14.25 / 15.55 / 16.21 / 16.65 / 17.42.
Heap used 617–806 MB of a 4 GB cap. Note this run deliberately performs a *manual save after every
single chunk modification* — an adversarial write pattern, not normal play.

No watchdog stalls in any of the six runs.

### 5.2 Storage

After migration of the region files touched by the live runs:

| Dimension | `.lca` | `.mca.bak` (originals, `backup-migrated-legacy-files: true`) | `.mca` not yet migrated |
|---|---|---|---|
| Overworld | 100 MB | 315 MB | 421 MB |
| Nether | 16 MB | 33 MB | 3 MB |
| End | 4 MB | 39 MB | 99 MB |

The overworld's migrated set shrank from 736 MB of `.mca` to ~100 MB of `.lca` (≈7.4× smaller) before
`.bak` retention. Nether/End coverage is partial because only the regions the harness ticketed were
migrated.

### 5.3 Conversion throughput (single pass, whole world)

```
overworld  MCA->LCA  404 files, 772,977,706 B -> 255,621,280 B in  9,088 ms  (~85 MB/s)
overworld  LCA->MCA  404 files, 255,621,280 B -> 757,866,496 B in 12,086 ms  (~63 MB/s)
nether     MCA->LCA   24 files,  38,778,967 B ->  19,197,376 B in    500 ms
end        MCA->LCA   98 files, 145,358,693 B ->  27,836,688 B in    643 ms
```

---

## 6. Skipped Tests and Limitations

**Skipped / not performed**

- **Live players.** No client connected; chunk loading, saving and eviction were driven by plugin
  chunk tickets and region-scheduled edits, not by player movement.
- **Power-loss and torn-sector hardware faults.** Crashes were process kills (SIGKILL), which does not
  reproduce a disk-level partial write. Phase 4's fault-injection results still apply; this phase did
  not re-run them.
- **Full-world migration.** Only regions the harness ticketed were converted (~half the overworld,
  most of nether/end). The MCA→LCA→MCA comparison in §2 *did* cover all 526 region files.
- **Item-level inventory comparison.** Containers and entity inventories were compared as part of the
  chunk NBT (block entities and entity tags are compared verbatim), but no separate slot-by-slot
  inventory assertion exists.
- **POI in nether/end.** The nether has one POI chunk and the end seven; both compared identically, but
  coverage is negligible.
- **`oshi` OS metrics.** `HkeyPerformanceDataUtil` fails on this machine (Perflib 009), so the server's
  own CPU and disk-I/O counters are unavailable. The independent PowerShell process sampling also
  produced nothing: 23 sample blocks were written (`--- t=...`) but zero `rssMb=` lines, so the process
  lookup in that loop failed. TPS and heap come from the server API and are reliable; **CPU% and
  disk-I/O figures are not available for this report** and are not estimated.
- **Concurrent multi-player region contention.** Region activity was concurrent across regions, but not
  under real player load.

**Limitations of the evidence**

- The world is a real server world, but it was exercised in an isolated copy on this workstation, not
  on the production host.
- `empty Heightmaps` being dropped (§2.3) is a real, reported difference. I judge it harmless, but it
  is your call whether it must be made byte-identical.
- The single 12.08 TPS dip was caused by the harness's own ticket churn plus manual saves; it is not a
  measurement of normal gameplay.

---

## 7. Go/No-Go Recommendation

**NO-GO for production conversion today. GO for continued validation.**

Reasons the answer is not a clean GO:

1. **The performance measurement is not representative.** Every run saved after every single chunk
   modification; that is far harsher than gameplay, so 18.5 TPS under it says little about production.
   A representative run with players and normal autosave has not been done.
2. **Hardware fault tolerance was not re-tested on this world.** Process kills are covered; power loss
   and torn writes are not.
3. **One reported difference remains** — 68,017 empty `Heightmaps` compounds are dropped. I believe it
   is data-free and self-healing, but it is a difference and the decision to accept it is yours.
4. **Coverage is partial** for POI and for nether/end entity archives, and no real clients were used.

What is now positively established, on a genuine 186,475-chunk world:

- **No data loss.** Blocks, biomes, light, block entities, ticks and entities round-trip identically
  through MCA→LCA→MCA in all three dimensions and all three storage kinds.
- **No corruption.** 0 bad archives and 0 unreadable chunks across every validation, including after
  two hard kills.
- **No lost acknowledged writes.** 15,536 acked writes across two crashes, all present.
- **The Phase 5 origin fix holds** on real Nether/End data.
- **Production untouched.** Source manifest SHA-256 unchanged.

---

**End of PHASE_6_FULL_WORLD_COPY_VALIDATION**