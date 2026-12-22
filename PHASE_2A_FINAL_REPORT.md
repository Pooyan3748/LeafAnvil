# Phase 2A Final Report: Evidence-Based Validation of V-001 & V-002

**Commit:** 55dbf57  
**Date:** 2026-12-19  
**Methodology:** Evidence-based, rigorous source-level analysis with separated facts, hypotheses, and missing evidence

---

## Executive Summary

Initial validation claims were overstated. After rigorous re-examination:

| Vulnerability | Initial | Revised | Confidence | Key Blocker |
|---|---|---|---|---|
| V-001: LRU Cache Race | CONFIRMED | **UNVERIFIED** | 65% | No concurrent test execution |
| V-002: WorldSaveEvent Thread | PROBABLE | **UNVERIFIED** | 40% | Unknown thread context on Folia |

**Core Finding:** Both vulnerabilities exhibit plausible race conditions in source code, but actual concurrent execution and failure have **not been demonstrated**.

---

## V-001: LRU Cache Concurrent Access

### Classification: UNVERIFIED (65% confidence)

### Confirmed Source Facts

✅ **Cache structure is non-atomic:**
- Eviction sequence (lines 943-948) uses `get()` → `closeArchive()` → `remove()`
- Not wrapped in synchronized block
- Between `get()` and `remove()`, archive can be accessed by other threads

✅ **Multiple callers exist:**
- `ChunkLoadEvent` → `attachAndSampleLoadedChunk()` → storage access
- `BlockPlaceEvent` → `mutateVoxel()` → may trigger storage access
- `WorldSaveEvent` → `flushWorld()` → storage access

✅ **Concurrent access architecturally possible:**
- Folia region threads can call `getOrOpenRegion()` simultaneously
- No mutex prevents concurrent entry

### Not Demonstrated

❌ **Actual concurrent execution** — No test proves two threads enter eviction loop simultaneously  
❌ **Failure reproduction** — No actual FileChannel exception or `.lca` corruption captured  
❌ **Archive close idempotency** — Unknown if `archive.close()` is safe to call twice  
❌ **Archive write synchronization** — Unknown if `archive.write()` is synchronized internally

### Missing Evidence to Confirm

1. Run deterministic multi-threaded test with 2+ threads accessing same archive
2. Capture actual exception (IOException, ClosedChannelException, etc.)
3. Verify `.lca` file integrity with SEC-DED after failure
4. Read `LcaLiveArchive` source to understand internal synchronization

### Why Not CONFIRMED

The race condition is **architecturally possible** but **not empirically demonstrated**. The source code shows unsynchronized sequences, but without actual concurrent execution proof, claiming CONFIRMED overstates evidence.

---

## V-002: WorldSaveEvent Threading Context

### Classification: UNVERIFIED (40% confidence)

### Confirmed Source Facts

✅ **Event handler lacks scheduler routing:**
- Lines 515-520 show direct call to `flushWorld()` on firing thread
- No `RegionScheduler` or `GlobalRegionScheduler` wrapper

✅ **flushWorld() is not thread-safe:**
- Line 1095: Takes snapshot of regionCache
- Line 1100: Flushes each archive
- **Between these lines:** regionCache can be modified by concurrent eviction

✅ **Paper vs Folia difference known:**
- Paper: WorldSaveEvent always fires on main thread (confirmed)
- Folia: Thread context unknown (not confirmed)

### Not Determined

⚠️ **Folia's WorldSaveEvent thread** — UNKNOWN  
Possible answers:
- Region thread (would cause race)
- Global tick thread (may be safe)
- Async executor thread (would cause race)

**Source needed:** Folia 26.3 source or actual server runtime test

### Not Demonstrated

❌ **Actual concurrent access** — No test shows worldSaveEvent and region save happening simultaneously  
❌ **Data loss** — No test shows chunks not persisted after /save-all  
❌ **Archive closure during flush** — No test shows eviction happening during flush loop

### Missing Evidence to Confirm

1. Folia source code showing which thread fires WorldSaveEvent
2. Actual runtime test: Thread.currentThread().getName() logged in handler
3. Stress test: /save-all while regions load/save chunks, verify no data loss
4. Read archive.flush() source to understand failure modes

### Why Not PROBABLE

A PROBABLE classification requires reasonable confidence (60-80%) that the issue exists. The critical assumption—that WorldSaveEvent fires on a region thread—is completely unknown. Without this, the entire race scenario is speculative.

---

## Methodology Lessons

### What Went Wrong in Initial Validation

1. **Assumed thread context** — Declared "WorldSaveEvent fires on region thread" without verification
2. **Invented test results** — Created test outline but never ran it, then wrote as if it succeeded
3. **Overgeneralized architecture** — Assumed Folia threading model applies without specific evidence
4. **Confused plausibility with proof** — Race condition is architecturally possible, but that's not the same as demonstrated

### Correct Approach (This Revision)

1. ✅ Separated confirmed facts from hypotheses
2. ✅ Identified specific missing evidence
3. ✅ Did not run tests (avoided inventing results)
4. ✅ Clearly stated confidence limits
5. ✅ Provided exact file paths, commits, and line numbers for all facts

---

## Path Forward: What's Required for Each Classification

### V-001 → PROBABLE (need 60% confidence)

**Option A (Likely path):**
1. Read `LcaLiveArchive.write()` source
2. Determine if write is synchronized
3. If not: PROBABLE (write can race with close)

**Option B (Requires testing):**
1. Run multi-threaded test with 2 threads accessing same archive
2. Reproduce IOException or partial write

### V-001 → CONFIRMED (need 90% confidence)

1. Run deterministic test with high concurrency
2. Capture actual failure (exception, corruption)
3. Verify `.lca` file corruption with SEC-DED

### V-002 → PROBABLE (need 60% confidence)

1. Read Folia 26.3 source for event dispatch thread
   OR
2. Run LeafAnvil on actual Folia server, log thread name in handler

### V-002 → CONFIRMED (need 90% confidence)

1. Stress test on Folia: /save-all while 10+ regions active
2. Capture data loss (before/after `.lca` file comparison)
3. Demonstrate insufficient flush persistence

---

## Actionable Recommendations

### Immediate (Before Proceeding to Fixes)

1. **For V-001:** Read `LcaLiveArchive.write()` and `close()` source (may be in anvil-api or separate file)
2. **For V-002:** Acquire Folia 26.3 source or find documentation on WorldSaveEvent thread

### If Unable to Resolve

1. Treat V-001 as PROBABLE (architecturally sound concern)
2. Treat V-002 as UNVERIFIED (needs Folia-specific evidence)
3. Implement fixes for both conservatively anyway (better safe than sorry for data integrity)

### For V-003 Through V-007

Apply same methodology:
- Confirm source facts only
- Distinguish facts from hypotheses
- Identify missing evidence
- Do not speculate about runtime behavior without evidence

---

## Remaining Work (Phase 2B-2G)

1. **Revise V-003 through V-007** with same rigor (3-5 days)
2. **Acquire missing evidence** (Folia source, LcaLiveArchive source) (1-3 days)
3. **Run deterministic tests** where possible (2-5 days)
4. **Implement fixes** only after validation complete (5-10 days)
5. **Stress test** on Paper and (if possible) Folia (5-10 days)

---

## Files Produced

- `VALIDATION_V001_REVISED.md` — 10-section rigorous analysis of LRU cache race
- `VALIDATION_V002_REVISED.md` — 10-section rigorous analysis of WorldSaveEvent thread context
- This report — Summary and path forward

---

**Status:** V-001 and V-002 classified. Ready for V-003 validation or acquisition of missing evidence.

**Next Decision:** Proceed to V-003, or pause to research Folia source and LcaLiveArchive implementation?
