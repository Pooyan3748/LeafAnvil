# PHASE_7_CRASH_DURABILITY.md

**Phase:** 7 — Crash recovery and durability validation (testing only)
**Baseline:** V-001 fix `9f71d32`, section-origin fix `ad59c6b` (branch `fix/nether-roundtrip-minsectiony`)
**Plugin JAR:** `LeafAnvil-0.3.0.jar`, SHA-256 `5b597089c7678e149f02527787c5be0eeaebbeeafec4f89b8ccb68eea00ff75f` — verified before every run
**Server:** Folia 26.3 build 31, Java 25.0.2, Windows 11 Pro
**Test date:** 2026-12-22
**World input:** fresh `.lca` conversion of `.folia-ref/p6/pristine` → `.folia-ref/p7/crash-world` (all 9 storage folders converted: overworld/the_nether/the_end × region/entities/poi)

No source change; nothing deployed; production untouched. All crashes are **process termination**
(`Stop-Process -Force`, SIGKILL-equivalent) — see §4 for what this does *not* prove about power loss.

---

## 1. Method

Harness: `TestHarness.jar` in `alldims` mode (Phase 6, unchanged): 16 chunks per dimension (48 total,
spread over 4×4 regions per dimension), block edits in each chunk, `World.save(false)` on the owning
region thread after each round, an **acknowledgment** written to `plugins/TestHarness/ack.txt` for
every marker block whose save returned (`<world> X Y Z minecraft:stone_bricks <epochMs>`), and every
5th round a drop-and-re-add of chunk tickets (unload/reload, forcing region close/reopen).

Orchestrator: `.folia-ref/p7/run_crash7.sh <label> <seconds> [extra -D flags]`:

1. Start Folia with LeafAnvil on the fully-converted world.
2. Wait until the harness is loading/saving (`state.txt` reports `saves=`), then wait 10 s.
3. Kill the whole JVM tree with `powershell … Stop-Process -Force` — **never a graceful shutdown**.
   Snapshot `state.txt` and `ack.txt` immediately before the kill.
4. Verify **every** `.lca` archive in all 9 folders with `LcaScan` (superblock validation + SEC-DED
   heal report) and `LcaScan2` (decode every chunk), and verify **every** acknowledged marker block
   is present on disk with `AckVerifyWorld`.
5. `run_restart7.sh`: start Folia again on the crashed world, let it load and write 30 s, stop,
   re-verify all archives, and re-verify the pre-crash acked writes.

## 2. Results

| Run | Kill timing | State at kill | Acked writes on disk | Archives (9 folders) | Repairs |
|---|---|---|---|---:|---:|
| `c7-early` | 25 s after load+saves | mods=11,360 saves=12,959 | **11,360 / 11,360** present, 0 missing, 0 unreadable | 0 bad, 0 unreadable, 196,410 chunks decoded | 0 |
| `c7-mid` | 90 s after load+saves | mods=14,976 saves=17,214 | **14,992 / 14,992** present, 0 missing, 0 unreadable | 0 bad, 0 unreadable, 196,410 chunks decoded | 0 |
| `c7-fsync` | 45 s after load+saves, `-Dleafanvil.fsync=true -Dleafanvil.fsync.onClose=true` | mods=2,025 saves=2,304 | **2,047 / 2,047** present, 0 missing, 0 unreadable | 0 bad, 0 unreadable, 196,410 chunks decoded | 0 |

(`c7-fsync` started from a fresh world copy, hence the lower mods/saves count. `ACK_TOTAL` is the
ack file line count; `mods` is the harness counter which increments slightly before the ack is
appended, so ACK_TOTAL ≥ mods by the in-flight round.)

Per-folder archive validation (c7-mid and c7-fsync identical; c7-early differs by one live entity
chunk in two folders — overworld entities 5,786 and nether entities 373 — because the world is
live, not corruption: 0 bad in every folder in every run):

```
overworld  region 272 files / 138,442 chunks  entities 78 / 5,785  poi 62 / 481
the_nether region  26 files /  12,281 chunks  entities 13 /   374  poi  1 /   1
the_end    region  77 files /  38,743 chunks  entities 21 /   296  poi  6 /   7
all: badHeader=0  unreadable=0  SEC-DED repairs=0  quarantined=0
```

### 2.1 Restart after the crashes (`c7-restart`)

Folia was started again on the same crashed world and ran 30 s (`mods=1,284 saves=1,442 round=30`).
- The server log contains **no** recovery/corruption/heal/failure message (only the known `oshi`
  Perflib warning and the offline-mode/public-key lines present in every offline test run).
- Post-restart integrity: every folder `bad=0 unreadable=0` (same chunk counts).
- Pre-crash acknowledged writes re-verified after restart: **2,047 / 2,047 present, 0 missing**.

### 2.2 What was exercised

- All **three dimensions** and all **three storage kinds** (`region`, `entities`, `poi`) — the full
  272+78+62 / 26+13+1 / 77+21+6 archive set, 196,410 chunks.
- **Both fsync modes**: default (`fsync` off; writes land in the OS page cache) and explicit
  `-Dleafanvil.fsync=true -Dleafanvil.fsync.onClose=true`.
- Kills at **three different points** in the save loop (early, mid, with fsync) while writes were
  actively flowing; the harness was mid-loop at every kill.

## 3. Per-file durability behaviour (code inspection, for interpretation)

This is context from reading `LcaRegionWriter.java` (not modified in this phase):

- **Transcode (MCA → LCA)** opens the target with `TRUNCATE_EXISTING`, writes the whole file, calls
  `channel.force(true)`, moves it into place with `ATOMIC_MOVE`, then fsyncs the parent directory.
  The conversion output is crash-safe at the file level.
- **Live chunk saves** are positional `FileChannel.write` into slabs, with the trailing footer canary
  written on flush. `flush()` calls `channel.force(false)` **only if** `-Dleafanvil.fsync=true`.
  With the default configuration, acked writes are in the OS page cache but not forced to the platter.
- **LRU eviction** (`closeWithoutForce()`) writes the footer canary and closes the channel without
  calling `force()`.
- **`close()`** (normal shutdown / eviction close) forces the channel when it was dirty or had
  unsynced writes and `leafanvil.fsync.onClose` is true (default **true**).

## 4. What this proves, and what it does not

**Proven here:** a hard process termination (no graceful shutdown, no final flush by the shutdown
hook) loses **no acknowledged write** in any of the three runs; all archives remain parseable with
zero SEC-DED repairs; the world restarts and continues writing; pre-crash acked writes survive the
restart. 12,959 + 17,214 + 2,304 ≈ 32,000 saves were in flight across the kills.

**Not proven — hardware power loss:** this is a process kill. Windows terminates the process; the OS
page cache keeps the file contents and the disk write-back still happens afterwards. On real power
loss:
- With default settings, writes not yet written back from the OS page cache can be lost (the JVM was
  killed before the OS flushed). Per `LcaRegionWriter`, only `-Dleafanvil.fsync=true` forces on
  `flush()`; the normal default is that `World.save(false)` does not fsync.
- A torn sector write at the moment of power loss is not reproduced by a process kill. LeafAnvil's
  SEC-DED per-slab table, footer canary and slab-scan reconstruction are designed to detect/heal
  exactly that (Phase 4 fault injection covers logical corruption), but no test in this phase
  observed a real torn write.

**Therefore: no claim of hardware power-loss safety is made.** The crash-safety evidence here is
process-termination durability on a live local filesystem, which is what a JVM crash / `kill -9` /
OOM-kill / container kill produces.

## 5. Limitations and skipped items

- **No power-loss test** (no VM snapshot / hypervisor power-off, no disk-level fault injection).
  Distinguishing process kill from power loss is the point of §4; the former is tested, the latter
  is not.
- **`-Dleafanvil.fsync=true` is not observable in the logs** — no counter is logged, so the fsync run
  shows that the system behaves correctly with the flag set, but does not independently prove the
  `force()` syscalls occurred. The flag was passed on the command line (recorded in `meta.txt`).
- **Killed at 3 points in time**, not at every possible instruction; the writes on disk were
  verified, but a per-instruction fault-injection (Phase 4) is the stronger tool for the code paths.
- The restart test stopped the JVM with `kill` (not a graceful server stop command) because stdin
  was not attached; `post-restart-integrity` is therefore after a 30 s run, not after a clean
  shutdown. The post-crash integrity checks (§2) ran before any restart.
- Single-machine, single-JVM, local SSD; no network filesystem.

## 6. Verdict

**Crash recovery: PASS for process termination.** 0 acknowledged writes lost, 0 archive failures,
0 repairs across 3 hard kills over 196,410 chunks in all dimensions and storage kinds, and a clean
restart. **Hardware power-loss durability is not claimed**; default settings do not force on
`flush()` (only `-Dleafanvil.fsync=true` does), so un-flushed page-cache data would be vulnerable on
real power loss.
