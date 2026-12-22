# FINAL_DEPLOYMENT_RISK_ASSESSMENT.md

**Repository:** LeafCraftDev/LeafAnvil @ `55dbf574340280abb3f901d7baebf7fef7859bfe`  
**Target:** Folia 26.3 (build 31) / Java 25  
**Date:** 2026-12-19  
**Evidence basis:** PHASE_2C_VERIFICATION_REPORT.md, FOLIA_26_3_COMPATIBILITY_REPORT.md,
DATA_INTEGRITY_TEST_REPORT.md

---

## 1. Deployment Recommendation

**DO NOT DEPLOY TO PRODUCTION YET.**

A silent data-loss defect (**V-001, REPRODUCED**) exists in the LRU eviction / archive-closed
write path. It was not reproduced on a live Folia 26.3 server in this review, but it is a
deterministic defect at the storage API layer, directly on the path the plugin's save and
chunk-write code uses. Until it is fixed or definitively shown unreachable in production, the
plugin cannot be labeled production-ready (consistent with the stated priority
"Data integrity > Folia correctness > Security > Performance").

No Phase 3 fix has been implemented (per instruction: do not implement fixes without approval).

---

## 2. Verification Matrix (what is proven, what is not)

| Item | Source-level | Unit test | Integration (Folia 26.3 / Java 25) | Untested assumption |
|---|---|---|---|---|
| V-001 eviction vs write/close | **CONFIRMED** (close nulls channel; write silently returns) | **REPRODUCED** (2 tests, 3/3 runs) | NOT executed on live server | Trigger requires >128 open archives per folder or concurrent closeRegion/close |
| V-002 WorldSaveEvent thread | **CONFIRMED**: Folia 26.3 autosave passes `saveIncrementally(false)` on region thread ⇒ no event; event only from `ServerLevel.save()` (`/save-all` global tick thread, or `World.save()` caller) | N/A | Smoke boot only | Plugin-called `World.save()` from a region thread |
| V-003 coordinator thread-safety | CONFIRMED (concurrent maps, `dirtyCacheLock`, synchronized column/section) | Existing tests pass | NOT executed | Same-key concurrent `attachChunkColumn` (last-writer-wins) |
| V-004 `LcaPreEncodingOutputStream.close` | CONFIRMED (`AtomicBoolean` CAS guards whole body) | N/A | NOT executed | `buildGlobalStatePackedLightV1` vs dictionary rollback (theoretical) |
| V-005 / V-006 handlers | CONFIRMED (call thread-safe structures) | Existing tests pass | NOT executed (no clients) | — |
| V-007 reflection caches | CONFIRMED (ConcurrentHashMap.computeIfAbsent + volatile immutable caches) | N/A | Smoke boot | — |
| Folia 26.3 boot + plugin enable | — | — | **EXECUTED**: booted, enabled, attached 3 worlds, wrote `.lca` files | Long run, clients, autosave |
| Entity/POI/block-entity on populated world | — | unit-level only | NOT executed | — |
| Abrupt kill / restart recovery on Folia | — | unit-level Pillar 2 only | NOT executed | — |
| ENOSPC / failed-write on Folia | — | unit-level Pillar 1 only | NOT executed | — |
| MCA → LCA → MCA on real world | — | unit-level migration test only | NOT executed | — |

---

## 3. Risk Register (Phase 2C)

### R-1 — V-001 silent data loss on closed/evicted archive — **CRITICAL (REPRODUCED)**

- **Evidence:** `LcaRegionWriter.java:3255-3279` (`close()` sets `channel = null` at 3275),
  `1787-1790` (`writeChannelRange` silent return), `1818-1821` (`persistPointerAndSecDed` silent
  return), `3406-3487` (`commitPreEncodedChunkCoW` returns `payload.length` without channel check).
  Reproduction: `LcaEvictionUseAfterCloseTest` 2 tests fail deterministically; `saveChunkCoW`
  returned `193` while chunk (0,0) was absent after reopen.
- **Impact:** Chunk writes (voxel, entities, POI — all use the same `LcaRegionFileStorage`) can be
  silently dropped if the archive is evicted or closed while a writer holds its reference. The
  writer gets a success return and no exception.
- **Likelihood:** Depends on >128 simultaneously open region archives per storage folder (default
  `DEFAULT_MAX_OPEN_REGIONS=128`, configurable via `-Dleafanvil.storage.maxOpenRegions`) or any
  concurrent `closeRegion`/`storage.close()` (e.g. world unload/disable) racing an in-flight save.
- **Status:** Not fixed (Phase 3 not authorized). Not observed on live Folia 26.3.

### R-2 — Folia 26.3 console `/stop` NPE — **LOW (Folia upstream, not LeafAnvil)**

- Reproduced identically with and without the LeafAnvil plugin. Not a plugin defect.

### R-3 — `Unsafe::objectFieldOffset` terminal deprecation on JDK 25 — **LOW (forward compat)**

- `NmsRegionStorageInterceptor` uses `UNSAFE.allocateInstance`. Works on 25.0.2 (deprecation
  warning only). Future JDK removal risk.

### R-4 — No explicit Folia scheduler routing in event handlers — **LOW (design)**

- State touched is thread-safe per V-003/V-005/V-006 analysis. No data race demonstrated. Folia
  guidance would prefer `RegionScheduler`/`GlobalRegionScheduler` routing.

### R-5 — `api-version: '1.20'` / `'1.21'` against server 26.3 — **LOW (untested long-run)**

- Plugin loaded and enabled on Folia 26.3 build 31 in the smoke test; long-run behavior untested.

### R-6 — Theoretical concurrent dictionary rollback race in `LcaStreamingNbtEncoder` — **INFO**

- `archive.buildGlobalStatePackedLightV1()` iterates `idToBlockState` (synchronizedList) outside
  the archive monitor; a concurrent `rollbackDictionaryToBookmark` shrink could in theory cause
  `IndexOutOfBoundsException`. Not reproduced; no evidence it occurs.

### R-7 — Untested integration matrix — **UNKNOWN**

- All items in §2 not executed remain unverified (multiple regions concurrent saves; client
  events; autosave cycles; abrupt kill/recovery; entity/POI/block-entity; disk full on Folia;
  full MCA→LCA→MCA round trip).

---

## 4. Prior Report Corrections

| Report | Claim | Correction |
|---|---|---|
| `UPDATED_VALIDATION_V001.md` | V-001 FALSE POSITIVE (95%) | **WRONG.** V-001 is **REPRODUCED** silent data loss. The synchronized methods serialize but do not prevent use-after-close; `close()` nulls `channel`, writes silently no-op, `saveChunkCoW` returns success. |
| `PHASE_2B_FINAL_REPORT.md` | "LeafAnvil is SAFE for Folia 26.3 deployment from a threading perspective"; "5 FALSE POSITIVES, 1 PROBABLE, 1 UNVERIFIED" | **OVERSTATED.** V-001 is REPRODUCED; V-002 premise refuted by Folia 26.3 bytecode (autosave does not fire WorldSaveEvent); overall deployment recommendation is **DO NOT DEPLOY** pending V-001 fix. |
| `UPDATED_VALIDATION_V002.md` | PROBABLE (55%) | Revised: **UNVERIFIED** as data-integrity issue; Folia 26.3 source shows the assumed region-thread publication does not occur on autosave. |
| `VALIDATION_V004_V005_V006_V007.md` | V-007 UNVERIFIED | V-007 now **FALSE POSITIVE** (benign), inspected in full. |
| `CONSOLIDATED_RISK_MATRIX.md` | V-001 FALSE POSITIVE | Superseded by this assessment. |

---

## 5. Conditions to Revisit Deployment

1. Fix V-001 (Phase 3, requires approval): e.g. refuse/redirect writes on a closed archive (throw
   instead of silent return), or pin/lease archives held by callers, or re-open on closed channel,
   or make eviction check in-use references — design decision for Phase 3.
2. Add regression tests for the V-001 paths (the two new tests in `LcaEvictionUseAfterCloseTest`
   currently fail and serve as the target).
3. Execute the integration matrix in §2 items 1-9 on the isolated Folia 26.3 build 31 / Java 25
   environment (server is already downloaded and boots locally in `.folia-ref/server`).
4. Optional: add `GlobalRegionScheduler`/`RegionScheduler` routing and remove `Unsafe` usage.

---

**End of FINAL_DEPLOYMENT_RISK_ASSESSMENT**
