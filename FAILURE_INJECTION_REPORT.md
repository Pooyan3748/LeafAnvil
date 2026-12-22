# FAILURE_INJECTION_REPORT.md — Phase 4

**Repository:** LeafCraftDev/LeafAnvil @ `9f71d32`  
**Plugin JAR SHA-256:** `5b5e9169bb8c6dabb50b312eb025188ef0edb7781efc1e69dc9751ae01e80595`  
**Environment:** Windows 11, JDK 25.0.2 (Temurin); standalone JVM (no server) against `anvil-api` `3.3.3`  
**Test date:** 2026-12-21  
**Harness:** `.folia-ref/tests/FailureInjection.java` (test-only; package `io.github.dailystruggle.anvil` to
use the package-private `LcaLiveArchive(Path, FileChannel, int)` constructor)

---

## 1. Scenarios and Invariant

Invariant under test: **LeafAnvil must never report a successful persisted write when the data was not
safely persisted.** Each scenario either (a) injects a fault into the `FileChannel`/filesystem and
asserts the save throws a checked `IOException`, or (b) asserts that an independent read of the file
agrees with any success return.

A `FaultChannel` (delegating `FileChannel`) injects:
- **ENOSPC** — positional write past a byte quota.
- **Interrupted write** — fail on the Nth `write(ByteBuffer, long)` call.
- **force() failure** — `channel.force(false)` throws (flush error).
- **close() failure** — `implCloseChannel()` throws.

Plus filesystem-level: read-only target, uncreatable path (parent is a regular file).

### Exact command

```
javac --release 17 -cp <anvil-api;bit-api> -d .folia-ref/tests/fi-out .folia-ref/tests/FailureInjection.java
java -cp <anvil-api;bit-api;fi-out> io.github.dailystruggle.anvil.FailureInjection
```

---

## 2. Results — 12 / 12 checks PASS

```
PASS enospc: write fails with ENOSPC (no silent success)
PASS enospc: aborted chunk not present in-memory
PASS enospc: aborted chunk not on disk
PASS enospc: pre-existing chunk intact on disk
PASS interrupted-write: save fails explicitly
PASS interrupted-write: chunk not marked present
PASS failed-flush: flush/force failure surfaces as IOException
INFO failed-flush: chunk(3,0) present-on-disk=true (flush failure is an I/O error, not a claim of success)
PASS failed-close: close() failure surfaces as IOException (archive marked closed)
PASS failed-close: archive is closed after failed close
PASS failed-close: subsequent save on closed archive fails explicitly
PASS permission-denied: opening read-only target for WRITE fails (cannot silently succeed)
PASS failed-file-creation: create archive under file-as-directory fails explicitly
SUMMARY pass=12 fail=0
```

### Scenario detail

| Scenario | Fault | Observed | Invariant |
|---|---|---|---|
| ENOSPC | quota = base+64 B | `saveChunkCoW` throws `IOException` containing "ENOSPC" | no success claim; chunk absent in-memory and on disk |
| ENOSPC | same | pre-existing chunk (0,0) still on disk | no collateral loss |
| Interrupted write | 1st positional write throws | `saveChunkCoW` throws `IOException` | chunk not marked present |
| Failed flush/force | `force()` throws (fsync on) | `flush()`/`saveChunkCoW+flush` throws `IOException` | the flush error is surfaced, not swallowed |
| Failed close | `implCloseChannel()` throws | `close()` throws `IOException`, `isClosed()==true` | archive terminally closed; subsequent save throws `ClosedChannelException` (no silent success) |
| Permission denied | file set read-only | opening for WRITE throws | cannot silently "succeed" on a read-only target |
| Failed file creation | parent is a regular file | `createEmptyLiveArchive` throws `IOException` | creation failure surfaced |

**Note on failed-flush:** a `force()` (fsync) failure is an I/O error. The slab bytes may already be
in the OS page cache (the chunk was present on disk when read back), but the failure is **reported**
(IOException) — LeafAnvil does not claim the durability barrier succeeded. This is the correct
contract for an fsync failure.

---

## 3. Related coverage already in the repo (unit tests, executed in Phase 3/4)

`api/anvil-api/src/test/java/io/github/dailystruggle/anvil/LcaFaultInjectionAndEdgeCaseTest.java`
(passes as part of `:anvil-api:test`, 388 tests / 0 failures):

- Pillar 1 (ENOSPC Rollback): mid-write disk full during chunk slab & dictionary continuation rolls
  back cleanly, telemetry/file size rolled back, pre-existing chunks intact, recovers when space freed.
- Pillar 2 (Crash Consistency): missing footer canary, torn SEC-DED syndrome byte, Mode B slab
  reverse-scan recovery on open.
- Pillar 3 (Hot-Read SEC-DED & Tier-4 CoW fallback): live bit-flip self-healing.
- Pillar 4 (LRU Eviction Compaction).

---

## 4. Limitations

- Faults are injected at the `FileChannel` boundary in a standalone JVM; not a real full disk, not a
  kernel-level I/O error, not a power loss.
- `force()` failure semantics: the test confirms the error is surfaced; it cannot prove the OS did or
  did not persist the preceding write, because that is below the Java API.
- Not run against a live Folia server with a faulting disk; the server-level crash tests (Phase 4
  `CRASH_RECOVERY_REPORT.md`) cover abrupt termination without a failing disk.
- `permission-denied` is simulated by making the file read-only on Windows; Windows ACL semantics
  differ slightly from POSIX, but the open-for-write failure path is exercised.

---

**End of FAILURE_INJECTION_REPORT**