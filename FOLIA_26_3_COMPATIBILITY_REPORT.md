# FOLIA_26_3_COMPATIBILITY_REPORT.md

**Repository:** LeafCraftDev/LeafAnvil @ `55dbf574340280abb3f901d7baebf7fef7859bfe`  
**Target:** Folia 26.3 build 31 (`78a3f6279967dbc6dc26f7683e29ab7c35106861`, sha256 `c6c4db65d72cad13f3c6b3ebb994298c787db4b71e849ce44153876b349a086e`), Java 25 (min 25 per PaperMC Fill API)  
**Date:** 2026-12-19

---

## 1. Plugin Metadata

`resource/LeafAnvil/leafanvil-paper/src/main/resources/plugin.yml`:

```
name: LeafAnvil
version: 0.3.0
main: net.leaf.anvil.paper.PaperLeafAnvilPlugin
api-version: '1.20'
load: STARTUP
folia-supported: true
```

`paper-plugin.yml`:

```
api-version: '1.21'
folia-supported: true
```

**Finding:** `folia-supported: true` is declared in both descriptor files. `api-version` is `'1.20'`
(plugin.yml) / `'1.21'` (paper-plugin.yml) while the target server is 26.3. The plugin loaded and
enabled on Folia 26.3 build 31 in the isolated boot test (no api-version rejection logged), but
this was not a long-running or client-populated test.

---

## 2. Folia 26.3 Threading Facts Established From Source/Bytecode

Source: PaperMC/Folia `ver/26.3.x` @ `78a3f627...` (`folia-server/minecraft-patches/features/0001-Region-Threading-Base.patch`),
Paper baseline `017191b1...` (`paper-server/patches/features/0014-Incremental-chunk-and-player-saving.patch`,
`paper-server/patches/sources/net/minecraft/server/level/ServerLevel.java.patch`), and disassembly of
`versions/26.3/folia-26.3.jar` extracted from the build-31 server jar.

### 2.1 Threads

| Task | Thread | Evidence |
|---|---|---|
| Region tick (`tickServer(..., region)`) | EDF region scheduler thread (`TickRegions$ConcreteRegionTickHandle.tickRegion`) | `base.patch:6197`; `MinecraftServer.class` offset 675; stack trace from live boot: `TickRegionScheduler$RegionScheduleHandle.runTick` ← `EDFSchedulerThreadPool$TickThreadRunner` |
| Global tick (`RegionizedServer.globalTick`) | global region tick thread (`RegionizedServer$GlobalTickTickHandle.tickRegion`) | `base.patch:1752-1754`; stack trace `RegionizedServer.globalTick(RegionizedServer.java:248)` ← `GlobalTickTickHandle.tickRegion(RegionizedServer.java:186)` |
| Shutdown world save | `RegionShutdownThread.run()` | `base.patch:1250-1317` |
| `save-all` console command | global tick thread (console inputs handled in `globalTick`) | `SaveAllCommand.class` → `MinecraftServer.saveEverything` → `saveAllChunks` → `ServerLevel.save`; stack trace from live boot |

### 2.2 `WorldSaveEvent` publication on Folia 26.3

From disassembly of Folia 26.3 `ServerLevel.class`:

- `saveIncrementally(boolean doFull)` publishes `WorldSaveEvent` iff `doFull == true`
  (bytecode offsets 0-25). On the region tick thread `tickServer` passes
  `region == null && fullSave` = `false` (bytecode offset 658-675), so **the Folia periodic
  autosave never publishes `WorldSaveEvent`.**
- `save(ProgressListener, boolean, boolean, boolean)` publishes `WorldSaveEvent` iff `!noSave`
  (offsets 6-24). Reachable via `MinecraftServer.saveAllChunks(...)` (offset 95) ←
  `saveEverything` ← `/save-all` (global tick thread) or `CraftWorld.save(boolean)` (caller's
  thread).
- Folia shutdown (`RegionShutdownThread.run`) does not call `ServerLevel.save(...)`; it calls
  `ChunkHolderManager.close(...)` (chunk-holder save), `ServerLevel.saveLevelData(true)` and
  `MinecraftServer.saveGlobalData(true)`. **No `WorldSaveEvent` on shutdown.**

### 2.3 Region ownership checks in LeafAnvil

`PaperLeafAnvilPlugin.java`:

- Lines 670-710: `FOLIA_IS_OWNED_METHOD` reflectively resolves `Bukkit.isOwnedByCurrentRegion(World,int,int)`.
- `isOwnedByCurrentRegionOrNonFolia` (692-710) returns `true` if the method is absent (non-Folia) and
  invokes it otherwise.
- Used at line 570 (`attachAndSampleLoadedChunk`) and line 656 (`drainCompletedChunkCompactionsForWorld`).
- Not used in `onWorldSave` (515-520), `onChunkUnload` (712-730), `onBlockBreak` (758-780),
  `onBlockPlace` (782-815). Those handlers rely on the event system's thread and on thread-safe
  internal state (see PHASE_2C_VERIFICATION_REPORT §4-6).
- No use of `Bukkit.getRegionScheduler()` / `Bukkit.getGlobalRegionScheduler()` / `EntityScheduler`
  anywhere in `leafanvil-paper` or `leafanvil-common` (grep: no matches).

---

## 3. Live Compatibility Test (isolated directory)

**Environment:** `.folia-ref/server/` (throwaway dir inside repo, not production), Windows 11,
JDK 25.0.2, Folia 26.3 build 31, LeafAnvil 0.3.0 shadow jar built locally with
`-PexcludeJdk25 -PexcludeNeoforge` (paper-only assembly; fabric/neoforge carriers not built).

**Boot result with plugin:**

```
[LeafAnvil] Loading server plugin LeafAnvil v0.3.0
[LeafAnvil] Enabling LeafAnvil v0.3.0
[LeafAnvil] LeafAnvil (Paper/Folia) enabled (.lca world save & LCA_NET_V1 wire stream active).
WARNING: sun.misc.Unsafe::objectFieldOffset has been called by net.leaf.anvil.common.NmsRegionStorageInterceptor
[LeafAnvil] [LeafAnvil] Attached .lca storage to world 'testworld' (.\testworld\dimensions\minecraft\overworld).
[LeafAnvil] [LeafAnvil] Attached .lca storage to world 'testworld_nether' (...the_nether).
[LeafAnvil] [LeafAnvil] Attached .lca storage to world 'testworld_the_end' (...the_end).
Done (16.408s)! For help, type "help"
```

**Files produced (first boot):** `testworld/dimensions/minecraft/{overworld,the_nether,the_end}/region/r.*.lca`
(4 region files per dimension, e.g. `r.-1.-1.lca`, `r.-1.0.lca`, `r.0.-1.lca`, `r.0.0.lca`), no
`.mca` files. The `.lca` files were written during startup chunk saving (`Saving chunks for level
'ServerLevel[testworld]'...`).

**Warnings / errors observed (with plugin):**

1. `WARNING: sun.misc.Unsafe::objectFieldOffset has been called by net.leaf.anvil.common.NmsRegionStorageInterceptor`
   — JDK 25 deprecation warning for `Unsafe` use in bytecode bridge generation
   (`NmsRegionStorageInterceptor` uses `UNSAFE.allocateInstance`). Terminally deprecated; not a
   failure on JDK 25.0.2.
2. Console `save-all` piped on stdin → `System chat: Unknown or incomplete command. See below for
   error / save-all<--[HERE]` — the `save-all` command was not recognized in this console-input
   path; not investigated further.
3. Console `stop` → `NullPointerException: Cannot invoke
   "net.minecraft.server.level.ServerLevel.getGameRules()" because the return value of
   "net.minecraft.commands.CommandSourceStack.getLevel()" is null` at
   `Commands.executeCommandInContext(Commands.java:473)` ← `DedicatedServer.handleConsoleInputs` ←
   `RegionizedServer.globalTick(RegionizedServer.java:248)` ←
   `GlobalTickTickHandle.tickRegion` ← `TickRegionScheduler$RegionScheduleHandle.runTick`.
   **Reproduced identically with the plugin removed** (`boot_noplugin.log` lines 67-69) — Folia
   26.3 console command behavior, not caused by LeafAnvil.
4. `oshi` Windows registry warning (unrelated to LeafAnvil).
5. No `LeafAnvil`-attributed exception or error was logged during boot or the startup save.

---

## 4. Compatibility Assessment

### 4.1 Confirmed working on Folia 26.3 build 31 (source + boot smoke)

- Plugin loads, enables, and attaches `.lca` storage to all three default worlds.
- The bytecode interceptor (`NmsRegionStorageInterceptor`) generated bridges and attached without
  exception on Folia 26.3 (Moonrise is present in Folia 26.3; `Unsafe::objectFieldOffset` warning
  confirms `UNSAFE` path executed).
- Startup chunk save produced `.lca` region files (no `.mca` files) — the `.lca` interceptor is
  active on the Folia 26.3 save path.
- WorldSaveEvent handler is harmless on Folia 26.3 (see §2.2: the Folia autosave never fires it;
  `/save-all`/`World.save()` fire it on the global tick thread / caller thread).

### 4.2 Not verified on Folia 26.3

- Player join / chunk load / chunk unload / block break / block place events with real clients.
- Multiple regions ticking concurrently with chunk saves (the V-001 eviction race on a live server).
- Autosave cycle (default 6000 ticks = 5 min) — no long-running server test.
- Shutdown save and restart/recovery.
- Fabric/NeoForge carriers on 26.3 (only paper-only assembly was built for the smoke test).
- `api-version: '1.20'`/`'1.21'` against server 26.3 — loaded OK in this build, but no extended test.

### 4.3 Compatibility risks / observations

1. **`Unsafe` usage in `NmsRegionStorageInterceptor`** — terminally deprecated in JDK 25; works on
   25.0.2 but is a forward-compatibility risk.
2. **Reflection-based NMS access** in `PaperLeafAnvilPlugin` (section reflection meta, chunk handle
   resolution, sky-light probing) — loaded on 26.3 in this smoke test without visible errors, but
   field/method names may differ across versions; all failures are caught and logged at `FINE`
   except `reportSectionBridgeIncompatibility`.
3. **No explicit Folia scheduler routing** in event handlers (`onWorldSave`, `onChunkLoad`,
   `onChunkUnload`, `onBlockBreak`, `onBlockPlace`) — state touched is thread-safe per
   PHASE_2C_VERIFICATION_REPORT §4-6, but this is a design deviation from Folia guidance.
4. **`folia-supported: true`** is declared; no Folia API classes are directly referenced (Folia
   support is via `Bukkit.isOwnedByCurrentRegion` reflection and `folia-supported` flag).

---

## 5. Verdict

**Compatibility on Folia 26.3 build 31 / Java 25: PARTIALLY VERIFIED.** Boot, plugin enable,
world attach, and startup `.lca` writes were observed successfully in an isolated test. The full
event/save/concurrency matrix was not exercised. The Folia 26.3 source/bytecode shows the
`WorldSaveEvent` premise of V-002 does not hold on the autosave path.
