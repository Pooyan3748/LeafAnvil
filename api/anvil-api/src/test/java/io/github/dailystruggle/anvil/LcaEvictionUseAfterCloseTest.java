package io.github.dailystruggle.anvil;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 2C verification test: does a writer that holds an archive reference across LRU
 * eviction silently lose its write?
 *
 * Scenario (single-threaded, deterministic):
 *  1. Open storage with maxOpenRegions = 1.
 *  2. Obtain a chunk DataOutputStream for region (0,0) (holds a reference to archive 0,0).
 *  3. Trigger LRU eviction of region (0,0) by opening region (1,0) and (2,0).
 *  4. Close the stream -> saveChunkNbtBytes() on the evicted (closed) archive.
 *  5. Reopen region (0,0) and check whether the chunk was persisted.
 */
class LcaEvictionUseAfterCloseTest {

    private static LinkedHashMap<String, Object> buildChunkNbt(int chunkX, int chunkZ, String blockName) {
        LinkedHashMap<String, Object> root = new LinkedHashMap<>();
        root.put("DataVersion", 4671);
        root.put("xPos", chunkX);
        root.put("yPos", -4);
        root.put("zPos", chunkZ);
        root.put("Status", "minecraft:full");
        root.put("LastUpdate", 42L);
        root.put("InhabitedTime", 7L);

        LinkedHashMap<String, Object> sec = new LinkedHashMap<>();
        sec.put("Y", (byte) 0);
        LinkedHashMap<String, Object> blockStates = new LinkedHashMap<>();
        List<Object> palette = new ArrayList<>();
        LinkedHashMap<String, Object> p0 = new LinkedHashMap<>();
        p0.put("Name", blockName);
        palette.add(p0);
        blockStates.put("palette", palette);
        sec.put("block_states", blockStates);

        LinkedHashMap<String, Object> biomes = new LinkedHashMap<>();
        biomes.put("palette", List.of("minecraft:plains"));
        sec.put("biomes", biomes);

        root.put("sections", List.of(sec));
        return root;
    }

    @Test
    @DisplayName("Two threads: eviction thread closes archive while writer thread saves into it")
    void concurrentEvictionAndWriterOnSameArchive(@TempDir Path tempDir) throws Exception {
        Path regionDir = tempDir.resolve("region");
        Files.createDirectories(regionDir);

        java.util.concurrent.CountDownLatch writerHasArchive = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch evictionDone = new java.util.concurrent.CountDownLatch(1);
        int[] writerSaveReturn = { -1 };
        Throwable[] writerError = { null };

        try (LcaRegionFileStorage storage = new LcaRegionFileStorage(
                regionDir,
                LcaRegionReader.STORAGE_KIND_REGION_VOXEL,
                -4,
                24,
                4671,
                1,
                false,
                true,
                1,
                0.35)) {
            Thread writer = new Thread(() -> {
                try {
                    LcaRegionWriter.LcaLiveArchive archive = storage.getOrOpenRegion(0, 0, true);
                    writerHasArchive.countDown();
                    evictionDone.await();
                    writerSaveReturn[0] = archive.saveChunkCoW(0, 0, buildChunkNbt(0, 0, "minecraft:diamond_block"));
                } catch (Throwable t) {
                    writerError[0] = t;
                }
            }, "test-writer");
            writer.start();
            writerHasArchive.await();

            // Eviction thread (this test thread): opening regions (1,0) and (2,0) evicts (0,0)
            storage.getOrOpenRegion(1, 0, true).saveChunkCoW(0, 0, buildChunkNbt(32, 0, "minecraft:dirt"));
            storage.getOrOpenRegion(2, 0, true).saveChunkCoW(0, 0, buildChunkNbt(64, 0, "minecraft:cobblestone"));
            evictionDone.countDown();
            writer.join(10_000);
        }

        System.out.println("[LcaEvictionUseAfterCloseTest] concurrent writer saveChunkCoW returned: "
                + writerSaveReturn[0] + ", error: " + writerError[0]);
        try (LcaRegionFileStorage verify = new LcaRegionFileStorage(
                regionDir,
                LcaRegionReader.STORAGE_KIND_REGION_VOXEL,
                -4,
                24,
                4671,
                1,
                false,
                true,
                16,
                0.35)) {
            boolean exists = verify.doesChunkExist(0, 0);
            System.out.println("[LcaEvictionUseAfterCloseTest] chunk (0,0) exists after concurrent eviction+save: " + exists);
            assertNull(writerError[0], "Writer thread must not fail: " + writerError[0]);
            assertTrue(writerSaveReturn[0] > 0,
                    "saveChunkCoW returned success on the evicted archive (positive return value)");
            assertTrue(exists,
                    "Concurrent eviction thread closed the archive while the writer thread saved a chunk; "
                            + "saveChunkCoW returned success but the chunk was silently lost");
        }
    }

    @Test
    @DisplayName("Stream held across LRU eviction: does close() persist the chunk?")
    void streamHeldAcrossLruEviction(@TempDir Path tempDir) throws Exception {
        Path regionDir = tempDir.resolve("region");
        Files.createDirectories(regionDir);

        try (LcaRegionFileStorage storage = new LcaRegionFileStorage(
                regionDir,
                LcaRegionReader.STORAGE_KIND_REGION_VOXEL,
                -4,
                24,
                4671,
                1,
                false,
                true,
                1,
                0.35)) {
            byte[] rawNbt = Nbt.writeNamedRoot("", buildChunkNbt(0, 0, "minecraft:diamond_block"));

            // 1. Get a stream for region (0,0) -- this holds a reference to archive (0,0).
            DataOutputStream out = storage.getChunkDataOutputStream(0, 0);
            out.write(rawNbt);
            out.flush();

            // 2. Evict region (0,0) by opening regions (1,0) and (2,0) with maxOpenRegions=1.
            LcaRegionWriter.LcaLiveArchive r1 = storage.getOrOpenRegion(1, 0, true);
            r1.saveChunkCoW(0, 0, buildChunkNbt(32, 0, "minecraft:dirt"));
            LcaRegionWriter.LcaLiveArchive r2 = storage.getOrOpenRegion(2, 0, true);
            r2.saveChunkCoW(0, 0, buildChunkNbt(64, 0, "minecraft:cobblestone"));

            // 3. Close the stream AFTER eviction -> invokes saveChunkNbtBytes on the closed archive.
            out.close();
        }

        // 4. Reopen region (0,0) from disk (new storage instance) and check persistence.
        try (LcaRegionFileStorage verify = new LcaRegionFileStorage(
                regionDir,
                LcaRegionReader.STORAGE_KIND_REGION_VOXEL,
                -4,
                24,
                4671,
                1,
                false,
                true,
                16,
                0.35)) {
            boolean exists = verify.doesChunkExist(0, 0);
            System.out.println("[LcaEvictionUseAfterCloseTest] chunk (0,0) exists after stream-close post-eviction: " + exists);
            System.out.println("[LcaEvictionUseAfterCloseTest] file r.0.0.lca size: "
                    + Files.size(regionDir.resolve("r.0.0.lca")));
            assertTrue(exists,
                    "Chunk written through a stream that was closed after the archive was evicted "
                            + "must not be silently lost");
        }
    }

    private static LcaRegionFileStorage newStorage(Path regionDir, int maxOpenRegions) {
        return new LcaRegionFileStorage(
                regionDir,
                LcaRegionReader.STORAGE_KIND_REGION_VOXEL,
                -4,
                24,
                4671,
                1,
                false,
                true,
                maxOpenRegions,
                0.35);
    }

    private static int xPosOf(LcaRegionFileStorage storage, int chunkX, int chunkZ) throws Exception {
        Map<String, Object> loaded = storage.readChunkCompound(chunkX, chunkZ);
        assertNotNull(loaded, "Chunk (" + chunkX + "," + chunkZ + ") must be readable from reopened storage");
        return ((Number) loaded.get("xPos")).intValue();
    }

    private static String firstBlockNameOf(LcaRegionFileStorage storage, int chunkX, int chunkZ) throws Exception {
        Map<String, Object> loaded = storage.readChunkCompound(chunkX, chunkZ);
        assertNotNull(loaded);
        Object sectionsObj = loaded.get("sections");
        List<?> sections = (sectionsObj instanceof Nbt.NbtList nl) ? nl.items : (List<?>) sectionsObj;
        assertNotNull(sections);
        @SuppressWarnings("unchecked")
        Map<String, Object> sec = (Map<String, Object>) sections.get(0);
        @SuppressWarnings("unchecked")
        Map<String, Object> blockStates = (Map<String, Object>) sec.get("block_states");
        Object paletteObj = blockStates.get("palette");
        List<?> palette = (paletteObj instanceof Nbt.NbtList nl) ? nl.items : (List<?>) paletteObj;
        @SuppressWarnings("unchecked")
        Map<String, Object> p0 = (Map<String, Object>) palette.get(0);
        return String.valueOf(p0.get("Name"));
    }

    // -------------------------------------------------------------------------
    // Phase 3 regression matrix
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Writer starts before eviction and finishes after eviction is requested (in-flight save)")
    void writerStartsBeforeEvictionFinishesAfter(@TempDir Path tempDir) throws Exception {
        Path regionDir = tempDir.resolve("region");
        Files.createDirectories(regionDir);

        java.util.concurrent.CountDownLatch writerInsideSave = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch allowWriterToFinish = new java.util.concurrent.CountDownLatch(1);
        int[] saveReturn = { -1 };
        Throwable[] writerError = { null };

        try (LcaRegionFileStorage storage = newStorage(regionDir, 1)) {
            LcaRegionWriter.LcaLiveArchive archive = storage.getOrOpenRegion(0, 0, true);

            // A Map whose get() blocks once inside encodeChunkPayload so the writer is genuinely in-flight
            // (inside the synchronized save) while the eviction thread requests eviction.
            LinkedHashMap<String, Object> blockingChunk = new LinkedHashMap<String, Object>() {
                private static final long serialVersionUID = 1L;
                private boolean blocked = false;

                @Override
                public Object get(Object key) {
                    if (!blocked && "LastUpdate".equals(key)) {
                        blocked = true;
                        writerInsideSave.countDown();
                        try {
                            allowWriterToFinish.await(10, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return super.get(key);
                }
            };
            blockingChunk.putAll(buildChunkNbt(0, 0, "minecraft:diamond_block"));

            Thread writer = new Thread(() -> {
                try {
                    saveReturn[0] = archive.saveChunkCoW(0, 0, blockingChunk);
                } catch (Throwable t) {
                    writerError[0] = t;
                }
            }, "in-flight-writer");
            writer.start();
            assertTrue(writerInsideSave.await(10, java.util.concurrent.TimeUnit.SECONDS),
                    "Writer must enter saveChunkCoW");

            // Eviction requested while the writer is in-flight: this must block (synchronized) or defer,
            // never close the archive underneath the writer.
            Thread evictor = new Thread(() -> {
                try {
                    storage.getOrOpenRegion(1, 0, true).saveChunkCoW(0, 0, buildChunkNbt(32, 0, "minecraft:dirt"));
                    storage.getOrOpenRegion(2, 0, true).saveChunkCoW(0, 0, buildChunkNbt(64, 0, "minecraft:cobblestone"));
                } catch (Throwable ignored) {
                }
            }, "evictor");
            evictor.start();
            Thread.sleep(100); // let evictor request eviction while writer is in-flight
            allowWriterToFinish.countDown();
            writer.join(10_000);
            evictor.join(10_000);
        }

        assertNull(writerError[0], "In-flight writer must not fail: " + writerError[0]);
        assertTrue(saveReturn[0] > 0, "In-flight writer must report success");
        try (LcaRegionFileStorage verify = newStorage(regionDir, 16)) {
            assertTrue(verify.doesChunkExist(0, 0));
            assertEquals(0, xPosOf(verify, 0, 0));
            assertEquals("minecraft:diamond_block", firstBlockNameOf(verify, 0, 0));
        }
    }

    @Test
    @DisplayName("Multiple writers sharing the same archive persist all chunks")
    void multipleWritersShareSameArchive(@TempDir Path tempDir) throws Exception {
        Path regionDir = tempDir.resolve("region");
        Files.createDirectories(regionDir);

        int writers = 8;
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        Throwable[] errors = new Throwable[writers];
        int[] returns = new int[writers];

        try (LcaRegionFileStorage storage = newStorage(regionDir, 16)) {
            LcaRegionWriter.LcaLiveArchive shared = storage.getOrOpenRegion(0, 0, true);
            Thread[] threads = new Thread[writers];
            for (int i = 0; i < writers; i++) {
                final int idx = i;
                threads[i] = new Thread(() -> {
                    try {
                        start.await();
                        returns[idx] = shared.saveChunkCoW(idx, 0,
                                buildChunkNbt(idx, 0, "minecraft:stone_" + (idx % 3 == 0 ? "x" : "y")));
                    } catch (Throwable t) {
                        errors[idx] = t;
                    }
                }, "shared-writer-" + i);
                threads[i].start();
            }
            start.countDown();
            for (Thread t : threads) {
                t.join(15_000);
            }
        }

        for (int i = 0; i < writers; i++) {
            assertNull(errors[i], "Writer " + i + " failed: " + errors[i]);
            assertTrue(returns[i] > 0, "Writer " + i + " must report success");
        }
        try (LcaRegionFileStorage verify = newStorage(regionDir, 16)) {
            for (int i = 0; i < writers; i++) {
                assertTrue(verify.doesChunkExist(i, 0), "Chunk (" + i + ",0) from writer " + i + " must persist");
                assertEquals(i, xPosOf(verify, i, 0));
            }
        }
    }

    @Test
    @DisplayName("Concurrent eviction and chunk saving across many regions persist every chunk")
    void concurrentEvictionAndChunkSaving(@TempDir Path tempDir) throws Exception {
        Path regionDir = tempDir.resolve("region");
        Files.createDirectories(regionDir);

        int regions = 24; // far above maxOpenRegions=2 so eviction is continuous
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        Throwable[] errors = new Throwable[regions];
        int[] returns = new int[regions];

        try (LcaRegionFileStorage storage = newStorage(regionDir, 2)) {
            Thread[] threads = new Thread[regions];
            for (int i = 0; i < regions; i++) {
                final int r = i;
                threads[i] = new Thread(() -> {
                    try {
                        start.await();
                        // world chunk (r*32, 0) => region (r, 0), local (0,0)
                        returns[r] = storage.writeChunkCompound(r * 32, 0,
                                buildChunkNbt(r * 32, 0, "minecraft:emerald_block"));
                    } catch (Throwable t) {
                        errors[r] = t;
                    }
                }, "evict-save-" + i);
                threads[i].start();
            }
            start.countDown();
            for (Thread t : threads) {
                t.join(20_000);
            }
        }

        try (LcaRegionFileStorage verify = newStorage(regionDir, 16)) {
            for (int r = 0; r < regions; r++) {
                assertNull(errors[r], "Region " + r + " writer failed: " + errors[r]);
                assertTrue(returns[r] > 0, "Region " + r + " writer must report success");
                assertTrue(verify.doesChunkExist(r * 32, 0),
                        "Chunk in region " + r + " must persist despite concurrent eviction");
                assertEquals(r * 32, xPosOf(verify, r * 32, 0));
            }
        }
    }

    @Test
    @DisplayName("Flush during active writes: all writes persist")
    void flushDuringActiveWrites(@TempDir Path tempDir) throws Exception {
        Path regionDir = tempDir.resolve("region");
        Files.createDirectories(regionDir);

        int writers = 8;
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean stopFlusher = new java.util.concurrent.atomic.AtomicBoolean(false);
        Throwable[] errors = new Throwable[writers];
        int[] returns = new int[writers];

        try (LcaRegionFileStorage storage = newStorage(regionDir, 16)) {
            Thread flusher = new Thread(() -> {
                try {
                    start.await();
                    while (!stopFlusher.get()) {
                        storage.flush();
                        storage.flushRegion(0, 0);
                        Thread.onSpinWait();
                    }
                } catch (Throwable t) {
                    errors[0] = t;
                }
            }, "flusher");
            flusher.start();
            Thread[] threads = new Thread[writers];
            for (int i = 0; i < writers; i++) {
                final int idx = i;
                threads[i] = new Thread(() -> {
                    try {
                        start.await();
                        for (int round = 0; round < 10; round++) {
                            returns[idx] += storage.writeChunkCompound(idx, 0,
                                    buildChunkNbt(idx, 0, "minecraft:iron_block"));
                        }
                    } catch (Throwable t) {
                        errors[idx] = t;
                    }
                }, "flush-writer-" + i);
                threads[i].start();
            }
            start.countDown();
            for (Thread t : threads) {
                t.join(20_000);
            }
            stopFlusher.set(true);
            flusher.join(10_000);
        }

        for (int i = 0; i < writers; i++) {
            assertNull(errors[i], "Writer " + i + " failed: " + errors[i]);
            assertTrue(returns[i] > 0);
        }
        try (LcaRegionFileStorage verify = newStorage(regionDir, 16)) {
            for (int i = 0; i < writers; i++) {
                assertTrue(verify.doesChunkExist(i, 0));
                assertEquals(i, xPosOf(verify, i, 0));
            }
        }
    }

    @Test
    @DisplayName("Archive close during active writes: explicit close either persists or fails, never silent success")
    void archiveCloseDuringActiveWrites(@TempDir Path tempDir) throws Exception {
        Path regionDir = tempDir.resolve("region");
        Files.createDirectories(regionDir);

        int writers = 8;
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        Object[] outcomes = new Object[writers]; // Integer success return or Throwable
        int[] persisted = new int[writers];

        try (LcaRegionFileStorage storage = newStorage(regionDir, 16)) {
            Thread[] threads = new Thread[writers];
            for (int i = 0; i < writers; i++) {
                final int idx = i;
                threads[i] = new Thread(() -> {
                    try {
                        start.await();
                        for (int round = 0; round < 5; round++) {
                            outcomes[idx] = storage.writeChunkCompound(idx, 0,
                                    buildChunkNbt(idx, 0, "minecraft:gold_block"));
                        }
                    } catch (Throwable t) {
                        outcomes[idx] = t;
                    }
                }, "close-writer-" + i);
                threads[i].start();
            }
            start.countDown();
            Thread.sleep(1);
            // Explicit close of region (0,0) mid-write; storage remains open for retries through live archive.
            try {
                storage.closeRegion(0, 0);
            } catch (Throwable ignored) {
            }
            for (Thread t : threads) {
                t.join(20_000);
            }
        }

        try (LcaRegionFileStorage verify = newStorage(regionDir, 16)) {
            for (int i = 0; i < writers; i++) {
                Object outcome = outcomes[i];
                if (outcome instanceof Integer ret) {
                    assertTrue(ret > 0, "Writer " + i + " returned success but <=0");
                    assertTrue(verify.doesChunkExist(i, 0),
                            "Writer " + i + " reported success but chunk is NOT persisted (silent loss)");
                    persisted[i]++;
                } else if (outcome instanceof Throwable t) {
                    // Explicit failure is acceptable (closed archive could not be redirected), but must not be
                    // a false success. Ensure any chunk that does exist is intact.
                    if (verify.doesChunkExist(i, 0)) {
                        assertEquals(i, xPosOf(verify, i, 0));
                    }
                } else {
                    fail("Writer " + i + " neither returned a value nor threw");
                }
            }
        }
    }

    @Test
    @DisplayName("Reopening an evicted archive verifies persisted chunk content")
    void reopenEvictedArchiveVerifiesPersistedData(@TempDir Path tempDir) throws Exception {
        Path regionDir = tempDir.resolve("region");
        Files.createDirectories(regionDir);

        LcaRegionWriter.LcaLiveArchive evicted;
        try (LcaRegionFileStorage storage = newStorage(regionDir, 1)) {
            evicted = storage.getOrOpenRegion(0, 0, true);
            evicted.saveChunkCoW(0, 0, buildChunkNbt(0, 0, "minecraft:diamond_block"));
            // Evict (0,0) via opening (1,0) and (2,0)
            storage.getOrOpenRegion(1, 0, true).saveChunkCoW(0, 0, buildChunkNbt(32, 0, "minecraft:dirt"));
            storage.getOrOpenRegion(2, 0, true).saveChunkCoW(0, 0, buildChunkNbt(64, 0, "minecraft:cobblestone"));
            assertFalse(evicted.isChannelOpen(), "Archive (0,0) must have been evicted/closed");
        }

        // Reopen fresh from disk
        try (LcaRegionFileStorage verify = newStorage(regionDir, 16)) {
            assertTrue(verify.doesChunkExist(0, 0));
            assertEquals(0, xPosOf(verify, 0, 0));
            assertEquals("minecraft:diamond_block", firstBlockNameOf(verify, 0, 0));
            // Other regions persisted too
            assertTrue(verify.doesChunkExist(32, 0));
            assertTrue(verify.doesChunkExist(64, 0));
        }
    }

    @Test
    @DisplayName("Failed writes never return success: closed standalone archive throws")
    void failedWriteNeverReturnsSuccess(@TempDir Path tempDir) throws Exception {
        Path lcaFile = tempDir.resolve("r.0.0.lca");
        LcaRegionWriter.LcaLiveArchive archive = LcaRegionWriter.createEmptyLiveArchive(
                lcaFile, 0, 0, -4, 24, 4671, false);
        archive.saveChunkCoW(0, 0, buildChunkNbt(0, 0, "minecraft:stone"));
        archive.close();

        assertThrows(java.io.IOException.class,
                () -> archive.saveChunkCoW(1, 0, buildChunkNbt(1, 0, "minecraft:diamond_block")),
                "Closed standalone archive saveChunkCoW must fail explicitly");
        assertThrows(java.io.IOException.class,
                () -> archive.saveChunkNbtBytes(1, 0, Nbt.writeNamedRoot("", buildChunkNbt(1, 0, "minecraft:diamond_block"))),
                "Closed standalone archive saveChunkNbtBytes must fail explicitly");
        assertThrows(java.io.IOException.class,
                () -> archive.commitPreEncodedChunkCoW(1, 0, new byte[64]),
                "Closed standalone archive commitPreEncodedChunkCoW must fail explicitly");
        assertThrows(java.io.IOException.class, () -> archive.compact(),
                "Closed standalone archive compact must fail explicitly");
        assertThrows(RuntimeException.class, () -> archive.getChunkDataOutputStream(1, 0),
                "Closed standalone archive getChunkDataOutputStream must fail explicitly");

        // Verify nothing was silently persisted
        try (LcaRegionWriter.LcaLiveArchive reopened = LcaRegionWriter.openLiveArchive(lcaFile)) {
            assertFalse(reopened.hasChunk(1, 0));
            assertTrue(reopened.hasChunk(0, 0));
        }
    }

    @Test
    @DisplayName("Repeated concurrent eviction + save loop (intermittent failure detection)")
    void repeatedConcurrentExecution(@TempDir Path tempDir) throws Exception {
        for (int iter = 0; iter < 25; iter++) {
            Path regionDir = tempDir.resolve("iter-" + iter);
            Files.createDirectories(regionDir);

            try (LcaRegionFileStorage storage = newStorage(regionDir, 1)) {
                LcaRegionWriter.LcaLiveArchive archive = storage.getOrOpenRegion(0, 0, true);
                java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
                Throwable[] err = { null };
                int[] ret = { -1 };
                Thread w = new Thread(() -> {
                    try {
                        go.await();
                        ret[0] = archive.saveChunkCoW(0, 0, buildChunkNbt(0, 0, "minecraft:diamond_block"));
                    } catch (Throwable t) {
                        err[0] = t;
                    }
                });
                w.start();
                go.countDown();
                storage.getOrOpenRegion(1, 0, true).saveChunkCoW(0, 0, buildChunkNbt(32, 0, "minecraft:dirt"));
                storage.getOrOpenRegion(2, 0, true).saveChunkCoW(0, 0, buildChunkNbt(64, 0, "minecraft:cobblestone"));
                w.join(10_000);

                assertNull(err[0], "Iteration " + iter + " writer failed: " + err[0]);
                assertTrue(ret[0] > 0, "Iteration " + iter + " writer must report success");
            }
            try (LcaRegionFileStorage verify = newStorage(regionDir, 16)) {
                assertTrue(verify.doesChunkExist(0, 0), "Iteration " + iter + ": chunk must persist");
                assertEquals(0, xPosOf(verify, 0, 0));
            }
        }
    }
}
