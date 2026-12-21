package io.github.dailystruggle.anvil;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.DeflaterOutputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * `.mca` -> `.lca` -> `.mca` section-origin (superblock `minSectionY` / chunk `yPos`) parity.
 *
 * <p>Regression guard for the Phase 4 finding that {@code transcodeFromReaderWithVersion} pinned the
 * origin to the Overworld floor (-4), shifting Nether/End chunks from {@code yPos=0} to {@code yPos=-4}.
 * The origin must come from the source chunk's own {@code yPos}, not from a hard-coded dimension.
 */
class LcaSectionOriginRoundTripTest {

    private static final int DATA_VERSION = 5023;

    // ---------------------------------------------------------------- dimensions

    @Test
    @DisplayName("Overworld MCA->LCA->MCA keeps minSectionY=-4 and every chunk yPos=-4")
    void overworldRoundTripKeepsOrigin() throws IOException {
        assertRoundTrip(overworldRegion(), "overworld");
    }

    @Test
    @DisplayName("Nether MCA->LCA->MCA keeps minSectionY=0 and every chunk yPos=0")
    void netherRoundTripKeepsOrigin() throws IOException {
        assertRoundTrip(netherRegion(), "nether");
    }

    @Test
    @DisplayName("End MCA->LCA->MCA keeps minSectionY=0 and every chunk yPos=0")
    void endRoundTripKeepsOrigin() throws IOException {
        assertRoundTrip(endRegion(), "end");
    }

    // ---------------------------------------------------------------- valid minimum section Y values

    @Test
    @DisplayName("Every valid 16-aligned origin (-4..3) round-trips without shifting yPos or sections")
    void allValidAlignedOriginsRoundTrip() throws IOException {
        for (int origin = -4; origin <= 3; origin++) {
            byte[] mca = regionOf(origin, 16);
            byte[] lca = LcaRegionWriter.transcodeFromMca(mca, 0, 0, false);
            assertEquals(origin, superblockMinSectionY(lca), "superblock minSectionY for origin " + origin);

            byte[] back = LcaRegionWriter.transcodeToMca(lca);
            Map<Integer, AnvilReader.ChunkEntry> before = chunksOf(mca);
            Map<Integer, AnvilReader.ChunkEntry> after = chunksOf(back);
            assertEquals(before.keySet(), after.keySet(), "chunk set for origin " + origin);
            for (Map.Entry<Integer, AnvilReader.ChunkEntry> e : before.entrySet()) {
                LinkedHashMap<String, Object> a = e.getValue().root;
                LinkedHashMap<String, Object> b = after.get(e.getKey()).root;
                assertEquals(a.get("yPos"), b.get("yPos"), "yPos for origin " + origin + " chunk " + e.getKey());
                assertEquals(
                        sectionYs(a), sectionYs(b), "section Y list for origin " + origin + " chunk " + e.getKey());
            }
        }
    }

    @Test
    @DisplayName("A source whose sections start above yPos (light-only boundary below) keeps both origin and below-origin section")
    void lightOnlyBoundaryBelowOriginSurvives() throws IOException {
        // Overworld chunk at yPos=-4 whose lowest serialized section is the light-only Y=-5.
        LinkedHashMap<String, Object> root = chunk(0, 0, -4, sections(-4, 20));
        Nbt.NbtList sections = (Nbt.NbtList) root.get("sections");
        sections.items.add(0, lightOnlySection(-5, (byte) 0, (byte) 0));
        byte[] mca = writeRegion(Map.of(0, root));

        byte[] lca = LcaRegionWriter.transcodeFromMca(mca, 0, 0, false);
        assertEquals(-4, superblockMinSectionY(lca), "origin must stay at the source yPos");

        byte[] back = LcaRegionWriter.transcodeToMca(lca);
        LinkedHashMap<String, Object> roundTripped = AnvilReader.INSTANCE.readChunk(back, 0, 0).root;
        assertEquals(-4, ((Number) roundTripped.get("yPos")).intValue());
        assertEquals(sectionYs(root), sectionYs(roundTripped), "light-only boundary section must be preserved");
        assertEquals(-5, sectionYs(roundTripped).get(0));
    }

    @Test
    @DisplayName("A source whose lowest section sits below yPos with blocks derives the origin from that section")
    void blockSectionBelowYPoshiftsOriginDown() throws IOException {
        // No vanilla dimension serializes blocks below its own yPos, so the code must not silently
        // drop them: the origin drops so the block data stays addressable.
        List<LinkedHashMap<String, Object>> sections = sections(0, 16);
        sections.add(0, blockSection(-1, "minecraft:stone"));
        LinkedHashMap<String, Object> root = chunk(0, 0, 0, sections);
        byte[] mca = writeRegion(Map.of(0, root));

        byte[] lca = LcaRegionWriter.transcodeFromMca(mca, 0, 0, false);
        assertEquals(-1, superblockMinSectionY(lca), "an unaddressable block section must lower the origin");

        byte[] back = LcaRegionWriter.transcodeToMca(lca);
        LinkedHashMap<String, Object> roundTripped = AnvilReader.INSTANCE.readChunk(back, 0, 0).root;
        assertEquals(sectionYs(root), sectionYs(roundTripped), "no block section may be dropped");
        AnvilChunkView view = AnvilReader.readChunkView(back, 0, 0);
        assertNotNull(view);
        assertEquals("minecraft:stone", view.blockIdAt(1, -16 + 1, 1), "block below the declared yPos must survive");
    }

    @Test
    @DisplayName("A section that omits biomes is normalized to the chunk's biome, and light is retained")
    void sectionWithoutBiomesGetsChunkBiome() throws IOException {
        // Vanilla writes `biomes` on every section, but a root may omit them. The codec stores one
        // chunk-level default biome and re-emits it per section; that normalization is content-preserving
        // (the biome of every voxel is unchanged) and must not disturb the section origin.
        List<LinkedHashMap<String, Object>> sections = sections(0, 16);
        sections.set(5, emptySection(5)); // no `biomes` key on this one
        LinkedHashMap<String, Object> root = chunk(0, 0, 0, sections);
        byte[] mca = writeRegion(Map.of(0, root));

        byte[] lca = LcaRegionWriter.transcodeFromMca(mca, 0, 0, false);
        assertEquals(0, superblockMinSectionY(lca));

        byte[] back = LcaRegionWriter.transcodeToMca(lca);
        LinkedHashMap<String, Object> roundTripped = AnvilReader.INSTANCE.readChunk(back, 0, 0).root;
        assertEquals(0, ((Number) roundTripped.get("yPos")).intValue());
        assertEquals(sectionYs(root), sectionYs(roundTripped));
        assertEquals(
                chunksBiomeName(root), chunksBiomeName(roundTripped), "section must carry the chunk's biome");
        AnvilChunkView view = AnvilReader.readChunkView(back, 0, 0);
        assertNotNull(view);
        assertEquals("minecraft:plains", view.getBiomeAt(1, 5 * 16 + 1, 1), "voxel biome must be unchanged");
    }

    private static String chunksBiomeName(LinkedHashMap<String, Object> root) {
        Map<Integer, List<String>> biomes = biomes(root);
        for (List<String> names : biomes.values()) {
            for (String name : names) return name;
        }
        return "none";
    }

    // ---------------------------------------------------------------- empty and partially populated sections

    @Test
    @DisplayName("Empty sections, an air-only section, and a block-bearing section all round-trip")
    void emptyAndPartiallyPopulatedSectionsRoundTrip() throws IOException {
        List<LinkedHashMap<String, Object>> sections = new ArrayList<>();
        sections.add(emptySection(0));
        sections.add(airOnlySection(1));
        sections.add(blockSection(2, "minecraft:stone"));
        sections.add(emptySection(3));
        LinkedHashMap<String, Object> root = chunk(0, 0, 0, sections);
        byte[] mca = writeRegion(Map.of(0, root));

        byte[] lca = LcaRegionWriter.transcodeFromMca(mca, 0, 0, false);
        assertEquals(0, superblockMinSectionY(lca));

        byte[] back = LcaRegionWriter.transcodeToMca(lca);
        LinkedHashMap<String, Object> roundTripped = AnvilReader.INSTANCE.readChunk(back, 0, 0).root;
        assertEquals(0, ((Number) roundTripped.get("yPos")).intValue());
        assertEquals(List.of(0, 1, 2, 3), sectionYs(roundTripped));

        AnvilChunkView view = AnvilReader.readChunkView(back, 0, 0);
        assertNotNull(view);
        assertEquals("minecraft:stone", view.blockIdAt(1, 32 + 1, 1), "populated section must keep its blocks");
        assertEquals("minecraft:air", view.blockIdAt(1, 0 + 1, 1), "empty section must read as air");
    }

    @Test
    @DisplayName("A region with only non-voxel/entity-style chunks keeps the default origin")
    void regionWithoutVoxelSectionsKeepsDefaultOrigin() throws IOException {
        LinkedHashMap<String, Object> entityRoot = new LinkedHashMap<>();
        entityRoot.put("DataVersion", DATA_VERSION);
        entityRoot.put("Position", new int[] {0, 0});
        byte[] mca = writeRegion(Map.of(0, entityRoot));

        byte[] lca = LcaRegionWriter.transcodeFromMca(mca, 0, 0, false);
        assertEquals(-4, superblockMinSectionY(lca), "chunks without sections must not invent an origin");
        assertEquals(24, superblockSectionCount(lca));
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Full `.mca` -> `.lca` -> `.mca` round trip asserting the archive origin and every chunk's
     * `yPos`, `xPos`/`zPos`, section list, block content, biome, light and block-entity payload.
     */
    private static void assertRoundTrip(byte[] mca, String dimension) throws IOException {
        int expectedOrigin = chunksOf(mca).values().iterator().next().root.get("yPos") instanceof Number n
                ? n.intValue()
                : -4;
        Map<Integer, AnvilReader.ChunkEntry> source = chunksOf(mca);
        int highestSectionY = source.values().stream()
                .flatMap(entry -> sectionYs(entry.root).stream())
                .max(Integer::compareTo)
                .orElse(expectedOrigin);

        byte[] lca = LcaRegionWriter.transcodeFromMca(mca, 0, 0, false);
        assertEquals(expectedOrigin, superblockMinSectionY(lca), dimension + ": superblock minSectionY");
        assertEquals(
                highestSectionY - expectedOrigin + 1,
                superblockSectionCount(lca),
                dimension + ": superblock span must cover the highest source section");

        byte[] back = LcaRegionWriter.transcodeToMca(lca);
        Map<Integer, AnvilReader.ChunkEntry> before = chunksOf(mca);
        Map<Integer, AnvilReader.ChunkEntry> after = chunksOf(back);
        assertEquals(before.keySet(), after.keySet(), dimension + ": chunk set");

        for (Map.Entry<Integer, AnvilReader.ChunkEntry> e : before.entrySet()) {
            LinkedHashMap<String, Object> expected = e.getValue().root;
            LinkedHashMap<String, Object> actual = after.get(e.getKey()).root;
            assertEquals(expected.get("xPos"), actual.get("xPos"), dimension + ": xPos");
            assertEquals(expected.get("zPos"), actual.get("zPos"), dimension + ": zPos");
            assertEquals(expected.get("yPos"), actual.get("yPos"), dimension + ": yPos");
            assertEquals(expected.get("Status"), actual.get("Status"), dimension + ": Status");
            assertEquals(expected.get("DataVersion"), actual.get("DataVersion"), dimension + ": DataVersion");
            assertEquals(sectionYs(expected), sectionYs(actual), dimension + ": section Y list");
            assertEquals(blocks(expected), blocks(actual), dimension + ": block content");
            // The codec stores one chunk-level default biome and re-emits it for every section, which
            // is why an input section that omits `biomes` gains the chunk biome. Compare the biome each
            // absolute Y resolves to rather than the raw per-section tag layout.
            assertEquals(
                    effectiveBiomes(expected), effectiveBiomes(actual), dimension + ": effective biome per section Y");
            assertEquals(blockEntities(expected), blockEntities(actual), dimension + ": block entities");
            assertEquals(lightKeys(expected), lightKeys(actual), dimension + ": light arrays");
        }
    }

    private static byte[] overworldRegion() throws IOException {
        List<LinkedHashMap<String, Object>> sections = sections(-4, 20);
        sections.add(0, lightOnlySection(-5, (byte) 2, (byte) 2)); // below-origin boundary, as vanilla writes it
        sections.add(lightOnlySection(20, (byte) 2, (byte) 2));    // above-top boundary
        return writeRegion(Map.of(
                0, chunk(0, 0, -4, sections),
                1, chunk(1, 0, -4, sections(-4, 20)),
                33, chunk(1, 1, -4, sections(-4, 20))));
    }

    private static byte[] netherRegion() throws IOException {
        // Vanilla Nether: yPos=0, sections 0..15, one chunk carrying the light-only Y=-1 boundary.
        List<LinkedHashMap<String, Object>> withBoundary = sections(0, 16);
        withBoundary.add(0, lightOnlySection(-1, (byte) 0, (byte) 1));
        return writeRegion(Map.of(
                0, chunk(0, 0, 0, withBoundary),
                1, chunk(1, 0, 0, sections(0, 16)),
                33, chunk(1, 1, 0, sections(0, 16))));
    }

    private static byte[] endRegion() throws IOException {
        return writeRegion(Map.of(
                0, chunk(0, 0, 0, sections(0, 16)),
                1, chunk(1, 0, 0, sections(0, 16)),
                33, chunk(1, 1, 0, sections(0, 16))));
    }

    private static byte[] regionOf(int originSectionY, int span) throws IOException {
        return writeRegion(Map.of(
                0, chunk(0, 0, originSectionY, sections(originSectionY, span)),
                1, chunk(1, 0, originSectionY, sections(originSectionY, span))));
    }

    private static LinkedHashMap<String, Object> chunk(
            int x, int z, int yPos, List<LinkedHashMap<String, Object>> sections) {
        LinkedHashMap<String, Object> root = new LinkedHashMap<>();
        root.put("DataVersion", DATA_VERSION);
        root.put("xPos", x);
        root.put("zPos", z);
        root.put("yPos", yPos);
        root.put("Status", "minecraft:full");
        root.put("LastUpdate", 1_234_567L);
        root.put("InhabitedTime", 42L);
        root.put("sections", new Nbt.NbtList(Nbt.TAG_COMPOUND, new ArrayList<>(sections)));

        List<Object> blockEntities = new ArrayList<>();
        LinkedHashMap<String, Object> chest = new LinkedHashMap<>();
        chest.put("id", "minecraft:chest");
        chest.put("x", (x << 4) + 2);
        chest.put("y", (yPos << 4) + 1);
        chest.put("z", (z << 4) + 2);
        chest.put("Items", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of()));
        blockEntities.add(chest);
        root.put("block_entities", new Nbt.NbtList(Nbt.TAG_COMPOUND, blockEntities));
        return root;
    }

    private static List<LinkedHashMap<String, Object>> sections(int originSectionY, int span) {
        List<LinkedHashMap<String, Object>> out = new ArrayList<>(span);
        for (int i = 0; i < span; i++) {
            int sy = originSectionY + i;
            // Vary content so the encoder cannot treat the region as uniform.
            if (sy == originSectionY + 1 || sy == originSectionY + 2) {
                out.add(blockSection(sy, sy == originSectionY + 1 ? "minecraft:stone" : "minecraft:oak_planks"));
            } else {
                out.add(emptySection(sy));
            }
        }
        return out;
    }

    private static LinkedHashMap<String, Object> emptySection(int sectionY) {
        LinkedHashMap<String, Object> sec = new LinkedHashMap<>();
        sec.put("Y", (byte) sectionY);
        sec.put("block_states", new LinkedHashMap<>(Map.of(
                "palette", new Nbt.NbtList(Nbt.TAG_COMPOUND,
                        List.of(paletteEntry("minecraft:air"))))));
        sec.put("SkyLight", fullLight((byte) 0xFF));
        sec.put("BlockLight", fullLight((byte) 0x00));
        return sec;
    }

    private static LinkedHashMap<String, Object> airOnlySection(int sectionY) {
        return emptySection(sectionY);
    }

    private static LinkedHashMap<String, Object> blockSection(int sectionY, String block) {
        LinkedHashMap<String, Object> sec = new LinkedHashMap<>();
        sec.put("Y", (byte) sectionY);
        // Single-entry palette: every voxel in the section is `block`, so no `data` array is emitted.
        sec.put("block_states", new LinkedHashMap<>(Map.of(
                "palette", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(paletteEntry(block))))));
        LinkedHashMap<String, Object> biomes = new LinkedHashMap<>();
        biomes.put("palette", new Nbt.NbtList(Nbt.TAG_STRING, List.of("minecraft:plains")));
        sec.put("biomes", biomes);
        sec.put("SkyLight", fullLight((byte) 0xFF));
        sec.put("BlockLight", fullLight((byte) 0x00));
        return sec;
    }

    private static LinkedHashMap<String, Object> lightOnlySection(int sectionY, byte sky, byte block) {
        LinkedHashMap<String, Object> sec = new LinkedHashMap<>();
        sec.put("Y", (byte) sectionY);
        sec.put("SkyLight", fullLight(sky));
        sec.put("BlockLight", fullLight(block));
        return sec;
    }

    private static byte[] fullLight(byte value) {
        byte[] out = new byte[2048];
        Arrays.fill(out, value);
        return out;
    }

    private static LinkedHashMap<String, Object> paletteEntry(String name) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        m.put("Name", name);
        return m;
    }

    // ---------------------------------------------------------------- assertions helpers

    private static List<Integer> sectionYs(LinkedHashMap<String, Object> root) {
        Nbt.NbtList sections = AnvilReader.getSections(root);
        if (sections == null) return List.of();
        List<Integer> out = new ArrayList<>();
        for (Object raw : sections.items) {
            if (raw instanceof Map<?, ?> m && m.get("Y") instanceof Number n) out.add(n.intValue());
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    private static Map<Integer, List<String>> blocks(LinkedHashMap<String, Object> root) {
        Map<Integer, List<String>> out = new TreeMap<>();
        Nbt.NbtList sections = AnvilReader.getSections(root);
        if (sections == null) return out;
        for (Object raw : sections.items) {
            if (!(raw instanceof Map<?, ?> m) || !(m.get("Y") instanceof Number y)) continue;
            if (!(m.get("block_states") instanceof Map<?, ?> bs)) continue;
            List<String> names = new ArrayList<>();
            if (bs.get("palette") instanceof Nbt.NbtList palette) {
                for (Object entry : palette.items) names.add(paletteName(entry));
            }
            out.put(y.intValue(), names);
        }
        return out;
    }

    /**
     * Biome identifier each absolute section Y resolves to, with the chunk-level default applied to
     * sections that carry no `biomes` container of their own.
     */
    private static Map<Integer, String> effectiveBiomes(LinkedHashMap<String, Object> root) {
        Map<Integer, List<String>> declared = biomes(root);
        String chunkDefault = "none";
        for (List<String> names : declared.values()) {
            for (String name : names) {
                chunkDefault = name;
                break;
            }
            if (!"none".equals(chunkDefault)) break;
        }
        Map<Integer, String> out = new TreeMap<>();
        for (Integer sy : sectionYs(root)) {
            List<String> names = declared.get(sy);
            out.put(sy, names == null || names.isEmpty() ? chunkDefault : names.get(0));
        }
        return out;
    }

    private static Map<Integer, List<String>> biomes(LinkedHashMap<String, Object> root) {
        Map<Integer, List<String>> out = new TreeMap<>();
        Nbt.NbtList sections = AnvilReader.getSections(root);
        if (sections == null) return out;
        for (Object raw : sections.items) {
            if (!(raw instanceof Map<?, ?> m) || !(m.get("Y") instanceof Number y)) continue;
            if (!(m.get("biomes") instanceof Map<?, ?> bm) || !(bm.get("palette") instanceof Nbt.NbtList palette)) {
                continue;
            }
            List<String> names = new ArrayList<>();
            for (Object entry : palette.items) names.add(String.valueOf(entry));
            out.put(y.intValue(), names);
        }
        return out;
    }

    private static List<String> blockEntities(LinkedHashMap<String, Object> root) {
        if (!(root.get("block_entities") instanceof Nbt.NbtList list)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object raw : list.items) {
            if (raw instanceof Map<?, ?> m) {
                out.add(m.get("id") + "@" + m.get("x") + "," + m.get("y") + "," + m.get("z"));
            }
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    private static Map<Integer, String> lightKeys(LinkedHashMap<String, Object> root) {
        Map<Integer, String> out = new TreeMap<>();
        Nbt.NbtList sections = AnvilReader.getSections(root);
        if (sections == null) return out;
        for (Object raw : sections.items) {
            if (!(raw instanceof Map<?, ?> m) || !(m.get("Y") instanceof Number y)) continue;
            // Only the uniform (absent vs all-0x00 vs all-0xFF) distinction is stable across the codec;
            // the codec legitimately normalizes an all-zero array to an absent tag.
            out.put(y.intValue(), uniformLight(m.get("SkyLight")) + "/" + uniformLight(m.get("BlockLight")));
        }
        return out;
    }

    private static String uniformLight(Object value) {
        // An absent array and an all-zero array are the same light (Minecraft treats absent as 0),
        // and the codec normalizes all-zero arrays to the absent tag.
        if (!(value instanceof byte[] bytes)) return "zero";
        boolean allZero = true;
        boolean allMax = true;
        for (byte b : bytes) {
            if (b != 0) allZero = false;
            if (b != (byte) 0xFF) allMax = false;
        }
        if (allZero) return "zero";
        if (allMax) return "max";
        return "mixed";
    }

    private static String paletteName(Object entry) {
        if (entry instanceof Map<?, ?> m) {
            Object name = m.get("Name");
            if (name == null) name = m.get("id");
            if (name != null) return String.valueOf(name);
        }
        return String.valueOf(entry);
    }

    private static int superblockMinSectionY(byte[] lca) {
        return readInt(regionHeader(lca), 0x14);
    }

    private static int superblockSectionCount(byte[] lca) {
        byte[] header = regionHeader(lca);
        return ((header[0x18] & 0xFF) << 8) | (header[0x19] & 0xFF);
    }

    private static byte[] regionHeader(byte[] lca) {
        return Arrays.copyOfRange(lca, 0, LcaRegionReader.SUPERBLOCK_SIZE);
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    // ---------------------------------------------------------------- .mca writer

    private static Map<Integer, AnvilReader.ChunkEntry> chunksOf(byte[] regionBytes) throws IOException {
        Map<Integer, AnvilReader.ChunkEntry> out = new TreeMap<>();
        for (int rz = 0; rz < 32; rz++) {
            for (int rx = 0; rx < 32; rx++) {
                if (!AnvilReader.INSTANCE.isChunkGenerated(regionBytes, rx, rz)) continue;
                AnvilReader.ChunkEntry entry = AnvilReader.INSTANCE.readChunk(regionBytes, rx, rz);
                if (entry != null && entry.root != null) out.put((rz << 5) | rx, entry);
            }
        }
        return out;
    }

    /** Builds a vanilla `.mca` region buffer from `localIndex -> chunk root` (index = x | z << 5). */
    private static byte[] writeRegion(Map<Integer, LinkedHashMap<String, Object>> chunks) throws IOException {
        byte[][] payloads = new byte[1024][];
        int totalSectors = 2;
        for (Map.Entry<Integer, LinkedHashMap<String, Object>> e : chunks.entrySet()) {
            byte[] nbt = Nbt.writeNamedRoot("", e.getValue());
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(512, nbt.length >>> 1));
            try (DeflaterOutputStream deflater = new DeflaterOutputStream(baos)) {
                deflater.write(nbt);
            }
            byte[] zlib = baos.toByteArray();
            payloads[e.getKey()] = zlib;
            totalSectors += (5 + zlib.length + 4095) >>> 12;
        }
        byte[] mca = new byte[totalSectors << 12];
        int sector = 2;
        for (int idx = 0; idx < 1024; idx++) {
            byte[] zlib = payloads[idx];
            if (zlib == null) continue;
            int sectors = (5 + zlib.length + 4095) >>> 12;
            int locations = (sector << 8) | sectors;
            mca[idx << 2] = (byte) (locations >>> 24);
            mca[(idx << 2) + 1] = (byte) (locations >>> 16);
            mca[(idx << 2) + 2] = (byte) (locations >>> 8);
            mca[(idx << 2) + 3] = (byte) locations;
            int byteOffset = sector << 12;
            int declared = zlib.length + 1;
            mca[byteOffset] = (byte) (declared >>> 24);
            mca[byteOffset + 1] = (byte) (declared >>> 16);
            mca[byteOffset + 2] = (byte) (declared >>> 8);
            mca[byteOffset + 3] = (byte) declared;
            mca[byteOffset + 4] = 2; // zlib
            System.arraycopy(zlib, 0, mca, byteOffset + 5, zlib.length);
            sector += sectors;
        }
        return mca;
    }
}