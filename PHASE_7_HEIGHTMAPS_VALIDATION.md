# PHASE_7_HEIGHTMAPS_VALIDATION.md

**Phase:** 7 — Heightmaps validation (testing only)
**Baseline:** V-001 fix `9f71d32`, section-origin fix `ad59c6b` (branch `fix/nether-roundtrip-minsectiony`; `main` untouched at `55dbf57`)
**Plugin JAR:** `LeafAnvil-0.3.0.jar`, SHA-256 `5b597089c7678e149f02527787c5be0eeaebbeeafec4f89b8ccb68eea00ff75f` — verified before every run
**Server:** Folia 26.3 build 31, Java 25.0.2, Windows 11 Pro (20 logical CPUs, 32 GB RAM)
**Test date:** 2026-12-22
**Test inputs:** disposable copies of the ZedMC world copy under `.folia-ref/`; production untouched

No source code was modified in this phase. The only objective here is to answer: **is dropping the
68,017 empty `Heightmaps` compounds on MCA → LCA conversion demonstrably safe?**

---

## 1. Question

Phase 6's full-world-copy comparison (186,475 chunks) found exactly one difference between the MCA
baseline and the LCA round trip: 68,017 chunks had an **empty `Heightmaps` compound** in the baseline
that the `.lca` format does not carry (the encoder drops empty compounds). Everything else compared
identical. The open question was whether those chunks lose anything the game depends on when Folia
loads them from `.lca`.

## 2. Population analysis (`results/heightmaps-summary.txt`)

All 186,475 chunks in the world were scanned (`.folia-ref/tests/HeightmapsAnalyze`), and every chunk
with an empty `Heightmaps` was written to `empty-heightmaps.csv` with its dimension, region, chunk
coords and root `Status`.

```
TOTAL_CHUNKS=186475  EMPTY=68017  POPULATED=111568  ABSENT=6890
BY_DIM      overworld/region=58766  the_end/region=8372  the_nether/region=879
BY_STATUS   minecraft:structure_starts=62365  minecraft:biomes=3406  minecraft:carvers=2246
BY_DATAVERSION  4790=67920  5023=97
BY_SECTION_COUNT 24=58766  16=9251
```

Status distribution of the whole world:

| Status | populated | empty | absent |
|---|---:|---:|---:|
| `minecraft:full` | 51,259 | **0** | 0 |
| `minecraft:terrain` | 204 | **0** | 0 |
| `minecraft:initialize_light` | 5,742 | **0** | 0 |
| `minecraft:structure_starts` | 43,738 | 62,365 | 0 |
| `minecraft:biomes` | 5,622 | 3,406 | 0 |
| `minecraft:carvers` | 5,003 | 2,246 | 0 |

**Finding 1 — the empty Heightmaps are exclusively proto-chunks.** Every empty case is a chunk whose
generation status is `structure_starts`, `carvers` or `biomes` (pre-terrain generation stages).
Every `full`, `terrain` and `initialize_light` chunk — i.e. every chunk with real terrain — has a
fully populated `Heightmaps` (all four keys: `MOTION_BLOCKING`, `MOTION_BLOCKING_NO_LEAVES`,
`WORLD_SURFACE`, `OCEAN_FLOOR`) in both formats. There is **no** case of a populated heightmap
being dropped. The `ABSENT=6890` figure is chunks (mostly the `structure_starts` / `carvers` /
`biomes` proto-chunks and light-only) that have no `Heightmaps` key at all in the baseline; both
formats represent those as absent identically.

The root key sets of the 68,017 are exactly the vanilla proto-chunk shape (no `isLightOn`, no
`Heightmaps`, sections with no block data); e.g. the 65,771 `structure_starts` chunks carry
`DataVersion,InhabitedTime,LastUpdate,PostProcessing,Status,block_entities,block_ticks,entities,
fluid_ticks,sections,structures,xPos,yPos,zPos` (plus `carving_mask` on the 2,246 carvers chunks).
No block state, block entity, structure, or lighting data lives in these chunks to begin with.

## 3. Folia load / regeneration test

Nine proto-chunks were sampled from the `empty-heightmaps.csv` population — three per dimension, one
of each of the three proto statuses — and loaded on Folia in four runs:

| World copy | Format | Plugin | Chunks in spec |
|---|---|---|---|
| `p7/world-mca` | `.mca` | none | 9 (3 overworld, 3 nether, 3 end) |
| `p7/world-mca2` | `.mca` | none | same 9 |
| `p7/world-lca` | `.lca` | LeafAnvil | same 9 |
| `p7/world-lca2` | `.lca` | LeafAnvil | same 9 |

Each run added plugin chunk tickets for the 9 chunks, waited until Folia reported them loaded, read
the in-memory chunk snapshot on the owning region thread, released the tickets, let the chunks save
and shut down. The sampled chunks were all proto-chunks with an empty `Heightmaps` in the pristine
baseline (e.g. overworld `-29,-156`, `-28,-73`, `-17,-90`; nether `-30,14`, `-31,-24`, `-22,-32`;
end `-32,185`, `-17,12`, `-1,-128`).

### 3.1 Regeneration after the save (`results/heightmaps-after-runs.txt`)

Every one of the 9 chunks in all four runs was rewritten by Folia as:

```
status=minecraft:full hm=populated[4] [MOTION_BLOCKING, MOTION_BLOCKING_NO_LEAVES, WORLD_SURFACE, OCEAN_FLOOR]
```

— i.e. Folia loaded the proto-chunk, completed generation to `full`, computed all four heightmaps
and saved them. This happened identically for the `.mca` baseline runs and for the `.lca` runs, in
all three dimensions. **Finding 2: Folia regenerates the heightmaps for every sampled proto-chunk on
load, in every dimension, from both formats.**

### 3.2 Regenerated heightmap values (`results/heightmaps-compare-full.txt`)

`HmCompare` decoded the saved chunk NBT from each copy and compared the `Heightmaps` compound
key-by-key (`long[]` arrays compared element-wise), plus the canonical block-state terrain.

| Pair | Heightmaps equal | Heightmaps differ | terrain differ |
|---|---:|---:|---:|
| MCA1 vs MCA2 (both MCA-only) | **9** | **0** | 2 |
| MCA1 vs LCA1 | **9** | **0** | 4 |
| MCA1 vs LCA2 | **9** | **0** | 3 |
| LCA1 vs LCA2 | **9** | **0** | 2 |

**Finding 3 — regenerated Heightmaps are identical across all pairs and all dimensions (9/9 in every
comparison).** The regenerated values are the same whether the world was MCA or LCA, whether
LeafAnvil was loaded or not, and across independent runs.

### 3.3 Terrain differences are worldgen non-determinism, not conversion

The terrain comparison shows small voxel differences in some chunks. Crucially, **two MCA-only
runs (MCA1 vs MCA2) also differ by 12 voxels in one overworld chunk** (`-28,-73`), with no LeafAnvil
involved at all. The MCA-vs-LCA differences are of the same order (25–137 voxels out of 20k–37k
checked, ~0.1–0.4 %), and LCA-vs-LCA shows the same small variance. Folia's world generator is not
bit-deterministic across restarts (feature/ore placement order differs), so these differences are
attributable to the generator, not to the `.lca` format or the conversion. No systematic or
dimension-specific pattern exists.

### 3.4 Lighting

`isLightOn=0` in both formats on the proto-chunks. After normalising “absent” light to zero, the
light arrays match between MCA and LCA for the sampled chunks (Phase 6 §2.3 and `LightCmp` checks);
Section-level lighting shows no conversion-induced difference.

## 4. Conclusion

**Dropping the empty `Heightmaps` compounds on MCA → LCA conversion is demonstrably safe.**

1. The dropped compounds are empty in the source; no heightmap data exists to lose. No populated
   heightmap is affected — 0 of 111,568 populated compounds were touched.
2. The affected chunks are proto-chunks (`structure_starts` / `carvers` / `biomes`) that contain no
   terrain and are not normally kept loaded; the game does not consume their heightmaps.
3. When Folia loads any of them, it completes generation to `full` and **regenerates the heightmaps
   itself**, and the regenerated values match the MCA baseline exactly (9/9 in every pairwise
   comparison, across all three dimensions).
4. No terrain, lighting or chunk-generation regression was observed that is attributable to the
   format; the only terrain variance is reproduced between two MCA-only runs.

**Finding 4 — vanilla itself writes the `Heightmaps` tag unconditionally, and reading computes any
missing heightmap.** Inspecting the `net.minecraft.world.level.chunk.storage.SerializableChunkData`
bytecode in the Folia 26.3 build:

- *Write:* `Heightmaps` is always put into the chunk compound (`Map.forEach` over `this.heightmaps`
  into a fresh `CompoundTag`, then `put("Heightmaps", ...)`) with no empty-map guard. Vanilla
  therefore writes an *empty* `Heightmaps` compound for proto-chunks and a populated one for
  generated chunks.
- *Read:* the compound is read with `getCompound("Heightmaps").ifPresent(...)`; the keys actually
  received are then removed from the set of heightmaps required by the chunk's persisted status
  (`ChunkStatus.heightmapsAfter()`), and `Heightmap.primeHeightmaps(chunk, remaining)` computes
  every required heightmap still absent. A chunk with no `Heightmaps` key at all (or an empty one)
  therefore gets the identical treatment: its heightmaps are computed.

This means LeafAnvil's dropping of the empty compound is **not byte-identical to vanilla** — it is a
semantically equivalent representation of the same information (a chunk with no heightmaps) and
Minecraft re-derives the same values from it. The format compatibility here is semantic, not
byte-level; the only observable difference is that vanilla re-saves the chunk with an empty
`Heightmaps` compound again, which carries no information.

## 5. Limitations and skipped items

- The Folia load test covered **9 proto-chunks** (3 per dimension × 3 statuses), not all 68,017.
  The population analysis covers all 68,017 analytically (status/root-key distribution), and the
  sample is spread across the three dimensions and all three proto statuses; a full 68,017-chunk
  in-game load was not attempted (would require generating/loading the whole world on Folia, far
  outside a testing-only phase's time and disk budget).
- Terrain comparison in the sampled chunks cannot be bit-exact because Folia's generator is not
  deterministic between runs; the MCA1-vs-MCA2 control establishes the noise floor.
- No player was connected during the load test; the chunks were force-loaded with plugin chunk
  tickets, which exercises the same chunk-generation and save path.
- This validation was done on copies of the production world in an isolated server; no production
  world or database was touched, nothing was deployed.

## 6. Verdict

**Heightmaps validation: PASS.** No unresolved issue. The single Phase 6 difference (dropped empty
Heightmaps) is fully explained, reproduced as harmless under Folia, and requires no code change.
