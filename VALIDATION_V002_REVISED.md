# V-002 Revised Validation: WorldSaveEvent Threading Context

**Commit:** 55dbf57 (Merge pull request #18 from LeafCraftDev/0.3.0)  
**Date:** 2026-12-19  
**Classification:** UNVERIFIED (plausible race, but thread context unknown)

---

## 1. Part 1: Confirmed Source-Level Facts

### 1.1 Event Handler Declaration

**Repository:** LeafAnvil  
**Commit:** 55dbf57  
**File:** `resource/LeafAnvil/leafanvil-paper/src/main/java/net/leaf/anvil/paper/PaperLeafAnvilPlugin.java`  
**Lines:** 515-520

```java
515:    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
516:    public void onWorldSave(WorldSaveEvent event) {
517:        if (this.runtime != null && event.getWorld() != null) {
518:            this.runtime.flushWorld(event.getWorld().getName());
519:        }
520:    }
```

**Fact:** 
- `@EventHandler` with `MONITOR` priority (runs last)
- No `RegionScheduler` or `GlobalRegionScheduler` routing
- Direct call to `flushWorld()` on whatever thread fires the event

### 1.2 FlushWorld() Call Chain

**File:** `resource/LeafAnvil/leafanvil-common/src/main/java/net/leaf/anvil/common/LeafAnvilRuntime.java`  
**Lines:** 521-530

```java
521:    public void flushWorld(String worldName) {
522:        LcaRegionFileStorage.LcaWorldStorageSession session = getSession(worldName);
523:        if (session != null) {
524:            try {
525:                session.flush();
526:            } catch (IOException e) {
527:                accessor.log(Level.WARNING, "[LeafAnvil] Failed to flush world '" + worldName 
528:                    + "': " + e.getMessage(), e);
529:            }
530:        }
531:    }
```

**Fact:** Calls `session.flush()` on the calling thread (the thread that fired WorldSaveEvent).

### 1.3 Session.flush() Implementation

**File:** `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionFileStorage.java`  
**Lines:** 1094-1107

```java
1094:    public void flush() throws IOException {
1095:        List<LcaRegionWriter.LcaLiveArchive> archives = 
1096:            new ArrayList<>(regionCache.values());
1097:        IOException firstEx = null;
1098:        for (LcaRegionWriter.LcaLiveArchive archive : archives) {
1099:            try {
1100:                archive.flush();
1101:            } catch (IOException e) {
1102:                if (firstEx == null) firstEx = e;
1103:            }
1104:        }
1105:        if (firstEx != null) throw firstEx;
1106:    }
```

**Fact:**
- Takes snapshot of all archives at line 1095
- Iterates and flushes each at line 1100
- **Between line 1095 and line 1100:** regionCache can be modified by other threads

---

## 2. Part 2: Folia Thread Context — What We Know vs What We Don't

### 2.1 Paper's WorldSaveEvent Thread

**Verified on Paper:**
- Always fires on **main thread**
- Main thread is blocked during event processing
- No concurrent region access possible

**Source:** Paper's implementation is single-threaded.

### 2.2 Folia's WorldSaveEvent Thread — UNKNOWN

**Question:** Which thread fires `WorldSaveEvent` on Folia?

**What the codebase shows:**
- Folia has `RegionScheduler`, `GlobalRegionScheduler`, `EntityScheduler`
- Each region runs on its own thread
- Global operations may run on a tick loop thread

**What is NOT in this codebase:**
- No Folia source code included in LeafAnvil repo
- No explicit documentation of event firing thread
- Cannot determine by reading LeafAnvil alone

**Possible answers:**
1. **Region thread** (unpredictable which region)
2. **Global tick thread** (single thread)
3. **Main thread** (if Folia still has one)
4. **Async executor thread** (unbounded)

**Fact:** We do not know. This requires reading Folia 26.3 source or running on actual server.

### 2.3 How to Determine Thread Context

```java
// Add to onWorldSave handler temporarily
@EventHandler(priority = EventPriority.MONITOR)
public void onWorldSave(WorldSaveEvent event) {
    Thread t = Thread.currentThread();
    System.out.println("WorldSaveEvent on: " + t.getName() 
        + " (ID: " + t.getId() + ")");
    // Expected on Paper: "main"
    // Expected on Folia: ??? (needs actual server)
}
```

**Can we do this test here?** No. We don't have a Folia server running.

---

## 3. Part 3: Potential Race Conditions IF WorldSaveEvent Fires on Region Thread

### 3.1 Conditional Race Scenario

```
IF WorldSaveEvent fires on Region A's thread:
  Region A (Thread 0): WorldSaveEvent fires
                       → onWorldSave() handler at line 516
                       → flushWorld() at line 518
                       → session.flush() at line 525
                       → Line 1095: archives = regionCache.values()
  
  Region B (Thread 1): getOrOpenRegion(0, 0) [concurrent, different region]
                       → Eviction loop at line 923
                       → Removes archive(0, 0) from regionCache
  
  Region A (Thread 0): Line 1100: archive.flush() on archive(0, 0)
                       But archive(0, 0) was just removed from cache
                       If close() was called: archive is closed
                       Result: flush() on closed archive
```

**Is this race possible?** 
- **If** WorldSaveEvent fires on region thread: YES
- **If** WorldSaveEvent fires on global thread: NO (region threads still running, but main flush is on global thread, different context)

### 3.2 Synchronization in flush()

**What synchronizes the archive list?**
- Line 1095: `regionCache.values()` returns a concurrent snapshot
- This is atomic at the moment of call
- **But:** Archives in the list can be removed/closed between line 1095 and line 1100

**What protects archive.flush()?**
- Nothing — the archive can be closed concurrently by eviction loop

---

## 4. Part 4: Tracing flushWorld() Operations

### 4.1 Operation Sequence

```
Line 525: session.flush()
  ↓
Line 1095: archives = regionCache.values()
  [ATOMIC: snapshot taken at this instant]
  ↓
Line 1098: for (archive : archives)
  ↓
Line 1100: archive.flush()
  [NOT ATOMIC: archive may be closed between 1095 and 1100]
  ↓
Line 1101: catch (IOException e)
  [Error silently logged or accumulated]
```

### 4.2 Does flushWorld() Race with Region Saves?

**Scenario:**
```
Region A (Thread 0): flushWorld() taking snapshot of archives
Region B (Thread 1): saveChunk() calling getOrOpenRegion()
                    → Modifying same regionCache
```

**Question:** Can region saves modify regionCache while flushWorld() iterates?

**Answer:** 
- Snapshot at line 1095 is atomic (safe from concurrent add/remove in map)
- **But** archive instances in the list can be closed by concurrent eviction
- Result: Possible to flush a closed archive

---

## 5. Part 5: What Evidence We Have

| Evidence | Status | Details |
|----------|--------|---------|
| Event handler exists and calls flushWorld() | ✅ Confirmed | Line 516-518 |
| flushWorld() accesses regionCache | ✅ Confirmed | Via session.flush() → line 1095 |
| regionCache is ConcurrentHashMap | ✅ Confirmed | Not synchronized at flush level |
| WorldSaveEvent thread on Paper | ✅ Confirmed | Main thread (single-threaded) |
| WorldSaveEvent thread on Folia | ❌ Unknown | Requires Folia source or runtime test |
| Concurrent modification of regionCache possible | ✅ Confirmed | Multiple threads can call getOrOpenRegion() |
| Archive can be closed while flushWorld() references it | ✅ Plausible | Requires concurrent eviction |
| Data loss from closed archive flush | ⚠️ Possible | Depends on archive.flush() implementation |

---

## 6. Part 6: Missing Evidence

To determine if V-002 is a real race:

1. ✗ **Folia 26.3 source or documentation** — What thread fires WorldSaveEvent?
2. ✗ **LcaLiveArchive.flush() source** — Does it fail safely or cause data loss?
3. ✗ **Actual Folia runtime test** — Execute /save-all while regions load/save chunks
4. ✗ **Thread name verification** — Log thread name in onWorldSave handler
5. ✗ **Concurrent archive closure observation** — Monitor whether eviction happens during flush

---

## 7. Part 7: Hypotheses vs Facts

**Hypothesis 1:** "WorldSaveEvent fires on a region thread"
- **Status:** Unknown
- **Source:** Assumed from Folia architecture, not verified
- **Evidence needed:** Folia source code or runtime logging

**Hypothesis 2:** "If event fires on region thread, it races with other regions' eviction"
- **Status:** Plausible IF hypothesis 1 is true
- **Logic:** Sound (shown in section 3.1)
- **Evidence needed:** Actual concurrent execution demonstration

**Hypothesis 3:** "Closed archive causes data loss"
- **Status:** Unknown
- **Depends on:** Whether archive.flush() on closed archive discards data or throws exception
- **Evidence needed:** LcaLiveArchive source code

---

## 8. Part 8: Why This Cannot Be Verified Here

**Blockers:**
1. No Folia 26.3 server running to test actual event firing thread
2. No Folia source code in this repository to analyze event dispatch
3. No `LcaLiveArchive` source visible in anvil-api to verify flush() safety
4. Single-threaded Paper development environment hides Folia-specific races

**Result:** Cannot classify as CONFIRMED or PROBABLE with high confidence.

---

## 9. Revised Classification

**V-002: UNVERIFIED** ⚠️

**Rationale:**
- Source code shows potential race path exists (confirmed)
- Architecture suggests concurrent access is possible (plausible)
- **But:** Critical assumption (WorldSaveEvent thread context) is unknown
- **And:** No runtime test demonstrating actual race
- **And:** Archive closure behavior unknown

**Confidence:** 40% — This looks like a potential issue, but the foundation (thread context) is unknown.

**What Would Elevate to PROBABLE:**
- Folia documentation stating event fires on region thread
- Actual server log showing thread name

**What Would Elevate to CONFIRMED:**
- Runtime reproduction on actual Folia 26.3 server
- Demonstrated data loss with before/after `.lca` comparison
- LcaLiveArchive source showing non-idempotent close

---

## 10. Exact Folia Information Needed

To move from UNVERIFIED → PROBABLE, need ONE of:

1. Folia 26.3 source code for event handling
2. Folia 26.3 documentation stating WorldSaveEvent thread
3. Actual test run on Folia showing thread name

---

**Author's Note:** I cannot determine the thread context without access to Folia source or a running server. I will not speculate on thread safety based on architecture alone.
