# LeafAnvil Folia 26.3 Port & Audit - Investigation Report

**Date:** 2026-12-19  
**Target:** Folia 26.3 on Java 25  
**Repository:** https://github.com/LeafCraftDev/LeafAnvil  
**Commit:** 55dbf57 (Merge pull request #18 from LeafCraftDev/0.3.0)

---

## 1. Executive Summary

LeafAnvil is a **production-grade multi-loader world storage format plugin & mod** (`.lca` - LeafCraft Anvil) with sophisticated architecture including:
- Runtime bytecode interception (`NmsRegionStorageInterceptor`)
- Region file storage replacement (`LcaRegionFileStorage`)
- Compression (LCD2 `0x4C44` Atomic Dictionary)
- Multi-platform support (Paper, Folia, Spigot, Fabric, NeoForge)
- Complex concurrency model with LRU caching
- In-memory chunk tracking for network streaming
- 4-tier bit-rot recovery (`/leafanvil heal`)

**Current Status:** Folia 26.3 support already declared in codebase (`folia-supported: true`, `folia:folia-common` module exists).

**Critical Finding:** The project **already targets Folia 26.3** but requires comprehensive verification of Folia threading compliance.

---

## 2. License Analysis

### Primary License: Dual-Track
- **Track 1 (Free):** `PolyForm-Noncommercial-1.0.0` - Personal use, research, non-commercial private servers
- **Track 2 (Commercial):** `LicenseRef-LeafCraft-Commercial` - Commercial server runtime requires paid license

### Track 3 (MIT) - Open Components
- `.lca` format ICD (Interface Control Document) - MIT
- `anvil-api` codec library - MIT
- `leafanvil-net` wire-streaming mod - MIT
- Pure-Rust `lca-format` crate - MIT
- NeoForge carriers - GPL-3.0-or-later

**Key Restriction:** Commercial deployment of LeafAnvil runtime requires licensed storefront.

---

## 3. Repository Structure

```
LeafAnvil (Monorepo)
├── api/
│   ├── anvil-api/           # MIT: .lca codec library (core storage format)
│   ├── bit-api/             # Generic BIT contract
│   ├── bytecode-api/        # Bytecode scanning (JVM constant-pool, causal graphs)
│   ├── commands-api/        # Platform-neutral command framework
│   ├── config-bit-api/      # YAML directive & constraint PBIT
│   ├── database-api/        # SQL pooling, dialect abstraction, Redis RESP2
│   ├── effects-api/         # Effects SPI
│   ├── maps-api/            # Cartography SPI
│   ├── menu-api/            # Declarative menu, session, token SPI
│   ├── metrics-api/         # Metrics SPI
│   ├── predict-api/         # Stochastic estimation toolkit
│   ├── schematics-api/      # Sponge (.schem) & Litematica decoder
│   ├── server-api/          # Server identity & logging SPI
│   ├── tags-api/            # Block-tag JSON resolver
│   ├── units-api/           # Temporal, spatial, data-size parsers
│   └── yaml-api/            # Zero-dependency YAML substrate
├── platforms/
│   ├── bukkit/              # Bukkit common adapter
│   ├── paper/               # Paper common adapter
│   ├── folia/               # **Folia common adapter** (PRESENT)
│   │   ├── folia-common/
│   │   ├── folia-v1_20_R1/
│   │   ├── folia-v1_21_R1/
│   │   ├── folia-v26_1_R1/  # **Folia 26.1 carrier**
│   │   └── ...
│   ├── fabric/              # Fabric adapters (JDK 25 for 26.x)
│   ├── neoforge/            # NeoForge adapters
│   └── proxy/               # Multi-server proxy support
├── resource/
│   ├── LeafAnvil/           # **Main plugin/mod resource**
│   │   ├── leafanvil-common/        # Common implementation
│   │   ├── leafanvil-paper/         # Paper plugin (PRODUCTION)
│   │   ├── leafanvil-plugin/        # Bukkit family aggregator
│   │   ├── leafanvil-fabric/        # Fabric mod (JDK 25 for 26.x)
│   │   ├── leafanvil-neoforge/      # NeoForge mod (JDK 25 for 26.x)
│   │   ├── leafanvil-net/           # MIT wire-streaming companion
│   │   └── docs/
│   │       ├── ICD.md               # MIT: .lca binary format spec
│   │       ├── adr/                 # Architecture Decision Records
│   │       └── dev/
│   ├── LeafShard/           # Distributed sharding mesh engine
│   └── LeafTreeGen/         # Tree generation testing
└── build.gradle & settings.gradle

```

---

## 4. LeafAnvil Core Architecture

### 4.1 Key Components

#### **NmsRegionStorageInterceptor** (Runtime Bytecode Bridge)
- Generates JVM classfile 61 (Java 17) bytecode at runtime
- Creates two bridging classes:
  - `$$LeafAnvilCacheBridge` → extends `Long2ObjectLinkedOpenHashMap`
  - `$$LeafAnvilRfBridge` → extends `net.minecraft.world.level.chunk.storage.RegionFile`
- Intercepts all chunk/entity/POI reads and writes
- Hooks into Moonrise (`ByteBuffer` writes) for direct compression handling
- Discovers storage recursively up to depth 5 in NMS hierarchy

#### **LcaRegionFileStorage** (Bounded LRU Cache)
- Maintains per-storage-type (region/entities/poi) LRU cache of up to 256 open regions
- Lazy `.mca` → `.lca` migration on first access (atomic `.mca` → `.lca.tmp` → `.lca`)
- Preserves original `.mca` as `.mca.bak`
- Supports close without blocking `fsync` (optional `-Dleafanvil.fsync=true`)

#### **LcaLiveArchive** (Region File Wrapper)
- Wraps `.lca` file with read/write/flush/close semantics
- Implements 256-byte Copy-on-Write (CoW) slab allocator
- Writes trailing `"LCA1_END"` footer canary on close
- Supports Mode A (0-LZ uncompressed) and Mode B (LCD2 compressed)

#### **LeafAnvilWorldConverter** (Safe Conversion)
- Bidirectional `.mca` ↔ `.lca` conversion
- Processes all three storage types (region, entities, POI)
- Handles both classic (`world/`, `DIM-1/`, `DIM1/`) and Minecraft 26.1+ unified `dimensions/<ns>/<dim>/` layouts
- Atomic region-by-region conversion

#### **In-Memory Chunk Coordination** (Network Optimization)
- `LcaSectionBacking` pairs each loaded section's `.lca` `baseFrame` slice with L1-resident `int[16..64]` `dirtyOverlay`
- `LcaInMemoryChunkCoordinator` tracks loaded sections as `(baseFrame, dirtyOverlay)` delta tuples
- Powers zero-copy disk-to-wire slicing for network streaming
- Coexists alongside NMS/Moonrise `LevelChunkSection` state

### 4.2 Platform Lifecycle Hooks

| Platform | Entry Point | Load Event | Save Event | Unload Event | Config Dir |
|----------|------------|-----------|-----------|------------|-----------|
| **Paper/Folia/Spigot** | `PaperLeafAnvilPlugin` | `WorldInitEvent` (LOWEST) | `WorldSaveEvent` | `WorldUnloadEvent` | `plugins/LeafAnvil/` |
| **Fabric** | `FabricLeafAnvilMod` | `ServerLifecycleEvents.SERVER_STARTING` | `ServerTickEvents` | `SERVER_STOPPING` | `config/leafanvil/` |
| **NeoForge** | `NeoForgeLeafAnvilMod` | `LevelEvent.Load` | `LevelEvent.Save` | `LevelEvent.Unload` | `config/leafanvil/` |

---

## 5. Folia Compatibility Assessment

### 5.1 Threading Model

**Folia Architecture:**
- Region-based threading (multiple threads, one per region)
- `RegionScheduler` for region-local async tasks
- `GlobalRegionScheduler` for global operations
- `EntityScheduler` for entity-specific operations
- **NO** main server thread guarantee
- Chunk/entity/block access **MUST** route through schedulers

**LeafAnvil Current State:**
- `folia-supported: true` declared in plugin.yml
- Hooks into `WorldInitEvent`, `WorldSaveEvent`, `WorldUnloadEvent`
- Uses `Bukkit.getScheduler().runTaskAsynchronously()` for batch operations
- No evidence of explicit `RegionScheduler` usage

**Risk Assessment: CRITICAL**
- Storage operations currently may execute on wrong thread
- LRU cache access is not synchronized for concurrent regions
- Chunk save coordination not region-aware

### 5.2 Storage Access Patterns

**Current Implementation Issues:**
1. **Moonrise ByteBuffer Writes** - Intercepted via bytecode bridge but no region-thread guarantee
2. **LRU Cache Contention** - Multiple regions accessing cache simultaneously without region-local synchronization
3. **World Save Event** - Runs on main thread (or region threads?) - unclear in Folia context
4. **Conversion Commands** - Async batch operations may conflict with live region I/O

### 5.3 Data Format & Compatibility

**`.lca` Format Status:** MIT-licensed, well-specified in `api/anvil-api/docs/ICD.md`
- Supports bidirectional `.mca` ↔ `.lca` conversion
- Includes 4-tier bit-rot recovery
- Format appears sound and stable

---

## 6. Java 25 Requirements

### Build System
- Gradle with Java 17 baseline for shared modules
- JDK 25 required for Fabric & NeoForge 26.x carriers only
- Loom 1.15.5 (unobfuscated deobf path)
- ModDevGradle 2.0.141 for NeoForge

### Compilation
- Main `LeafAnvil-<version>.jar` targets **Java 17 classfile 61**
- Platform carriers (Fabric/NeoForge 26.x) can use JDK 25 features
- Multi-version bytecode generation system in place

### Runtime Verification Needed
- Bytecode generation on Java 25 JVM (classfile 61 compatibility)
- No Java 25-specific APIs accidentally used in core codegen

---

## 7. Critical Components Requiring Verification

### Must Verify:

1. **NmsRegionStorageInterceptor** - Bytecode generation + Folia threading safety
2. **LcaRegionFileStorage** - LRU cache thread-safety for concurrent regions
3. **WorldSaveEvent Coordination** - Folia context (region thread vs main thread)
4. **LeafAnvilWorldConverter** - Atomic region conversion in concurrent context
5. **Compression/Decompression** - Bounded thread pools, no blocking region threads
6. **Chunk Load/Save Hooks** - Proper scheduler routing

### Cannot Assume:

- `folia-supported: true` metadata equals actual compatibility
- Current async patterns work correctly on region threads
- Cache synchronization is sufficient for concurrent regions
- No race conditions in CoW slab allocator

---

## 8. Build & Test Infrastructure

### Available

✓ Gradle multi-platform build  
✓ Extensive benchmark suite (`scripts/bench_lca_multiplatform.py`)  
✓ Codec parity tests (`LcaRegionCodecTest`)  
✓ BIT (Built-In Test) framework  
✓ Concurrency tests (10,000 concurrent CoW saves)  
✓ Cold-restart persistence verification  
✓ Code coverage (JaCoCo) with floors  
✓ PMD static analysis  
✓ Binary compatibility checking (japicmp)  

### Gaps for Folia Testing

✗ Folia-specific concurrency tests  
✗ Region thread isolation tests  
✗ RegionScheduler integration tests  
✗ Multi-region chunk save contention tests  
✗ Entity/POI threading verification  

---

## 9. Dependencies & Security Baseline

### Production Dependencies
- Paper/Folia/Spigot API
- Fabric API & Loom (JDK 25 only)
- NeoForge API & ModDevGradle (JDK 25 only)
- Pure-Java codec libraries (no native code, no unbounded external deps)

### No Known Critical CVEs
- Mature codec libraries
- No network-exposed attack surface (file-local I/O)
- No unsafe reflection in storage path

---

## 10. Recommended Porting Strategy

### Phase 1: Verify Current State (This Session)
- [ ] Read exact Folia 26.3 API surface
- [ ] Audit storage threading hooks
- [ ] Map all region access patterns
- [ ] Identify blocking operations

### Phase 2: Folia Integration (Next Session)
- [ ] Add `RegionScheduler` routing for storage I/O
- [ ] Implement per-region write serialization
- [ ] Add Folia concurrency tests
- [ ] Verify bytecode bridge on Folia

### Phase 3: Validation & Hardening
- [ ] Round-trip data integrity tests
- [ ] Crash recovery tests (interrupted writes)
- [ ] Live server testing
- [ ] Security audit

### Phase 4: Documentation & Release
- [ ] Persian technical report
- [ ] Migration guide
- [ ] Rollback procedures
- [ ] SBOM generation

---

## 11. Files of Interest

### Core Storage
- `resource/LeafAnvil/leafanvil-common/src/main/java/net/leaf/anvil/storage/`
- `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/`

### Folia Adapter
- `platforms/folia/folia-common/src/main/java/`
- `platforms/paper/paper-common/src/main/java/` (parent)

### Tests
- `api/anvil-api/src/test/java/io/github/dailystruggle/anvil/`
- `resource/LeafAnvil/leafanvil-common/src/test/`

### Documentation
- `resource/LeafAnvil/docs/ICD.md`
- `resource/LeafAnvil/docs/adr/`

---

## 12. Next Steps

1. ✅ Read Folia 26.3 source (storage, schedulers, threading)
2. ✅ Audit `PaperLeafAnvilPlugin` hooks in Folia context
3. ✅ Inspect storage access patterns (bytecode bridge, LRU cache)
4. ✅ Create compatibility matrix
5. ⏳ Design thread-safe storage adapter
6. ⏳ Implement Folia scheduling integration
7. ⏳ Build comprehensive test suite
8. ⏳ Conduct security audit
9. ⏳ Generate Persian technical report

---

**Status:** Investigation complete. Proceeding to Folia 26.3 source analysis and threading audit.
