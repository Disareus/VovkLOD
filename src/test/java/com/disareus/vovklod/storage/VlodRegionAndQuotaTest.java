package com.disareus.vovklod.storage;

import com.disareus.vovklod.core.model.CanonicalPalette;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.core.model.VoxelSection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class VlodRegionAndQuotaTest {

    @Test
    void roundTripsNegativeRegionMergesSiblingsAndRejectsCorruptOrLegacyChunks(@TempDir Path tempDir) throws Exception {
        Path regionPath = tempDir.resolve(VlodRegionFile.regionFileName(-1, -2));

        VoxelChunkSnapshot c1 = createSampleSnapshot(-32, -64, "minecraft:stone", "minecraft:plains");
        VoxelChunkSnapshot c2 = createSampleSnapshot(-1, -33, "mod:basalt_tile", "mod:volcanic");
        int s1 = VlodRegionFile.chunkSlotIndex(c1.chunkX(), c1.chunkZ());
        int s2 = VlodRegionFile.chunkSlotIndex(c2.chunkX(), c2.chunkZ());

        VlodRegionFile.writeRegion(regionPath, Map.of(s1, c1, s2, c2), null);
        assertTrue(Files.exists(regionPath));

        Map<Integer, VoxelChunkSnapshot> readBack = VlodRegionFile.readAllChunks(regionPath, -1, -2, null);
        assertEquals(2, readBack.size());
        int v1 = readBack.get(s1).voxelAtWorldY(0, 0, 0);
        int v2 = readBack.get(s2).voxelAtWorldY(5, 3, 7);
        assertEquals("minecraft:stone", readBack.get(s1).blockPalette().getKey(VoxelSection.blockId(v1)));
        assertEquals("mod:basalt_tile", readBack.get(s2).blockPalette().getKey(VoxelSection.blockId(v2)));
        assertEquals("mod:volcanic", readBack.get(s2).biomePalette().getKey(VoxelSection.biomeId(v2)));

        // Corrupt chunk 2 payload CRC / bytes without touching chunk 1 -> chunk 1 survives, chunk 2 discarded
        AtomicInteger warnings = new AtomicInteger();
        corruptChunkDataInPlace(regionPath, s2);
        Map<Integer, VoxelChunkSnapshot> partial = VlodRegionFile.readAllChunks(
                regionPath, -1, -2, msg -> warnings.incrementAndGet());
        assertTrue(warnings.get() >= 1);
        assertTrue(partial.containsKey(s1));
        assertFalse(partial.containsKey(s2));

        // Forged uncompressedLength > MAX_UNCOMPRESSED_CHUNK_BYTES (1_048_576) must be rejected before allocating
        forgeUncompressedLen(regionPath, s1, 2_000_000);
        Optional<VoxelChunkSnapshot> forged = VlodRegionFile.readSingleChunk(
                regionPath, c1.chunkX(), c1.chunkZ(), msg -> warnings.incrementAndGet());
        assertTrue(forged.isEmpty());

        // Legacy schema v1 and unknown v99 files are rejected cleanly
        forgeSchemaVersion(regionPath, 1);
        assertTrue(VlodRegionFile.readAllChunks(regionPath, -1, -2, msg -> warnings.incrementAndGet()).isEmpty());
        forgeSchemaVersion(regionPath, 99);
        assertTrue(VlodRegionFile.readAllChunks(regionPath, -1, -2, msg -> warnings.incrementAndGet()).isEmpty());
    }

    @Test
    void storeMergesDirtyChunksPurgesAndPrunesOldestOutsideLodRadius(@TempDir Path tempDir) throws Exception {
        AtomicInteger softCapAlerts = new AtomicInteger();
        try (LodRegionStore store = new LodRegionStore(
                tempDir, 1, null, null, msg -> softCapAlerts.incrementAndGet())) {

            VoxelChunkSnapshot c0 = createSampleSnapshot(0, 0, "minecraft:grass_block", "minecraft:forest");
            assertFalse(store.hasChunk(0, 0));
            store.putDirtyChunk(c0);

            assertTrue(store.hasChunk(0, 0), "Dirty chunk must report hasChunk=true");
            assertTrue(store.loadChunk(0, 0).get().isPresent());
            assertEquals(1, store.flushDirty(4));
            assertEquals(0, store.dirtyChunkCount());
            assertTrue(store.hasChunk(0, 0), "Flushed chunk must report hasChunk=true via TOC BitSet");

            Path reg00 = tempDir.resolve(VlodRegionFile.regionFileName(0, 0));
            assertTrue(VlodRegionFile.readOccupiedSlots(reg00).get(VlodRegionFile.chunkSlotIndex(0, 0)));
            assertFalse(VlodRegionFile.readOccupiedSlots(reg00).get(VlodRegionFile.chunkSlotIndex(1, 0)));

            VoxelChunkSnapshot c1 = createSampleSnapshot(5, 5, "minecraft:sand", "minecraft:desert");
            store.putDirtyChunk(c1);
            assertEquals(1, store.flushDirty(4));
            assertTrue(store.loadChunk(0, 0).get().isPresent());
            assertTrue(store.loadChunk(5, 5).get().isPresent());

            Path farOld = tempDir.resolve(VlodRegionFile.regionFileName(100, 100));
            Path nearActive = tempDir.resolve(VlodRegionFile.regionFileName(0, 1));
            Files.write(farOld, new byte[700 * 1024]);
            Files.write(nearActive, new byte[700 * 1024]);
            Files.setLastModifiedTime(farOld, FileTime.fromMillis(1_000_000L));
            Files.setLastModifiedTime(nearActive, FileTime.fromMillis(2_000_000L));

            store.updateActiveRadius(0, 0, 64);
            store.pruneOutsideActiveRadius();
            assertFalse(Files.exists(farOld), "Distant oldest-modified file must be pruned");
            assertTrue(Files.exists(nearActive), "Active-radius region must be preserved");

            Path nearActive2 = tempDir.resolve(VlodRegionFile.regionFileName(-1, 0));
            Files.write(nearActive2, new byte[700 * 1024]);
            store.pruneOutsideActiveRadius();
            assertEquals(1, softCapAlerts.get());

            store.putDirtyChunk(createSampleSnapshot(2, 2, "minecraft:dirt", "minecraft:plains"));
            store.purgeAll().get();
            assertEquals(0, store.dirtyChunkCount());
            assertFalse(store.hasChunk(0, 0), "Purge must clear TOC occupancy cache");
            assertTrue(store.loadChunk(0, 0).get().isEmpty());
        }
    }

    @Test
    void enforcesPureJavaImportBoundariesForCoreAndStorage() throws IOException {
        Path projectRoot = findProjectRoot();
        List<Path> checkedRoots = List.of(
                projectRoot.resolve("src/main/java/com/disareus/vovklod/core"),
                projectRoot.resolve("src/main/java/com/disareus/vovklod/storage"));

        List<String> forbiddenPrefixes = List.of(
                "import net.minecraft.",
                "import com.mojang.",
                "import org.lwjgl.",
                "import net.neoforged.");

        List<String> violations = new ArrayList<>();
        for (Path root : checkedRoots) {
            assertTrue(Files.isDirectory(root), "Missing expected source directory: " + root);
            try (Stream<Path> walk = Files.walk(root)) {
                for (Path file : (Iterable<Path>) walk.filter(p -> p.toString().endsWith(".java"))::iterator) {
                    for (String line : Files.readAllLines(file)) {
                        String trimmed = line.trim();
                        for (String forbidden : forbiddenPrefixes) {
                            if (trimmed.startsWith(forbidden)) {
                                violations.add(file.getFileName() + ": " + trimmed);
                            }
                        }
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(), "Forbidden non-pure-Java imports found: " + violations);
    }

    @Test
    void incrementalPatchRegionPreservesUnchangedChunksAndAppendsNewPalettes(@TempDir Path tempDir) throws Exception {
        Path regionPath = tempDir.resolve(VlodRegionFile.regionFileName(0, 0));
        VoxelChunkSnapshot c1 = createSampleSnapshot(0, 0, "minecraft:stone", "minecraft:plains");
        VoxelChunkSnapshot c2 = createSampleSnapshot(5, 7, "minecraft:sand", "minecraft:desert");
        int s1 = VlodRegionFile.chunkSlotIndex(c1.chunkX(), c1.chunkZ());
        int s2 = VlodRegionFile.chunkSlotIndex(c2.chunkX(), c2.chunkZ());

        VlodRegionFile.writeRegion(regionPath, Map.of(s1, c1), null);
        VlodRegionFile.patchRegion(regionPath, Map.of(s2, c2), null);

        VoxelChunkSnapshot r1 = VlodRegionFile.readSingleChunk(regionPath, c1.chunkX(), c1.chunkZ(), null).orElseThrow();
        VoxelChunkSnapshot r2 = VlodRegionFile.readSingleChunk(regionPath, c2.chunkX(), c2.chunkZ(), null).orElseThrow();

        assertEquals("minecraft:stone", r1.blockPalette().getKey(VoxelSection.blockId(r1.voxelAtWorldY(0, 0, 0))));
        assertEquals("minecraft:plains", r1.biomePalette().getKey(VoxelSection.biomeId(r1.voxelAtWorldY(0, 0, 0))));
        assertEquals("minecraft:sand", r2.blockPalette().getKey(VoxelSection.blockId(r2.voxelAtWorldY(0, 0, 0))));
        assertEquals("minecraft:desert", r2.biomePalette().getKey(VoxelSection.biomeId(r2.voxelAtWorldY(0, 0, 0))));
    }

    @Test
    void concurrentReadsWritesAndPrunesDoNotDeadlock(@TempDir Path tempDir) throws Exception {
        LodRegionStore store = new LodRegionStore(tempDir, 256, null, msg -> {}, null);
        store.updateActiveRadius(0, 0, 16);
        ExecutorService exec = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                final int worker = t;
                futures.add(exec.submit(() -> {
                    for (int i = 0; i < 40; i++) {
                        int cx = (worker * 4 + (i % 4)) * 8;
                        int cz = (i % 5) * 8;
                        if ((i & 1) == 0) {
                            store.putDirtyChunk(createSampleSnapshot(cx, cz, "minecraft:stone", "minecraft:plains"));
                        }
                        store.hasChunk(cx, cz);
                        store.loadChunk(cx, cz).join();
                        if (i % 10 == 0) {
                            store.flushDirty(8);
                        }
                        if (i % 15 == 0) {
                            store.pruneOutsideActiveRadius();
                        }
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            exec.shutdownNow();
            store.closeAsync().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void canonicalPaletteEnforcesBlockAndBiomeBitfieldLimits() {
        AtomicInteger biomeOverflows = new AtomicInteger();
        CanonicalPalette biomes = CanonicalPalette.forBiomes("minecraft:plains", msg -> biomeOverflows.incrementAndGet());
        for (int i = 0; i < 300; i++) {
            int id = biomes.getOrRegister("mod:biome_" + i);
            assertTrue(id >= 0 && id < CanonicalPalette.MAX_BIOME_ENTRIES, "Biome ID must fit in 8 bits: " + id);
        }
        assertEquals(CanonicalPalette.MAX_BIOME_ENTRIES, biomes.size());
        assertEquals(1, biomeOverflows.get());

        AtomicInteger blockOverflows = new AtomicInteger();
        CanonicalPalette blocks = CanonicalPalette.forBlocks("minecraft:air", msg -> blockOverflows.incrementAndGet());
        for (int i = 0; i < 4150; i++) {
            int id = blocks.getOrRegister("mod:block_" + i);
            assertTrue(id >= 0 && id < CanonicalPalette.MAX_BLOCK_ENTRIES, "Block ID must fit in 12 bits: " + id);
        }
        assertEquals(CanonicalPalette.MAX_BLOCK_ENTRIES, blocks.size());
        assertEquals(1, blockOverflows.get());
    }

    private static Path findProjectRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            if (Files.exists(dir.resolve("settings.gradle"))
                    && Files.isDirectory(dir.resolve("src/main/java/com/disareus/vovklod/core"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("Could not locate project root from " + Path.of("").toAbsolutePath());
    }

    private static VoxelChunkSnapshot createSampleSnapshot(int cx, int cz, String block, String biome) {
        CanonicalPalette blocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette biomes = new CanonicalPalette("minecraft:plains");
        int blkId = blocks.getOrRegister(block);
        int bioId = biomes.getOrRegister(biome);

        int[] mixed = new int[VoxelSection.VOLUME];
        for (int i = 0; i < mixed.length; i++) {
            int ly = i >>> 8;
            mixed[i] = VoxelSection.pack(blkId, bioId, ly == 15 ? 15 : 0, 0, false, ly == 15);
        }

        VoxelSection[] sections = new VoxelSection[8];
        for (int i = 0; i < 4; i++) {
            sections[i] = VoxelSection.ofUniform(VoxelSection.pack(blkId, bioId, 0, 0, false, false));
        }
        sections[4] = VoxelSection.of(mixed);
        for (int i = 5; i < 8; i++) {
            sections[i] = VoxelSection.EMPTY;
        }
        return new VoxelChunkSnapshot(cx, cz, -4, 8, blocks, biomes, sections);
    }

    private static void corruptChunkDataInPlace(Path path, int slot) throws IOException {
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer h = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN);
            ch.read(h, 0L);
            h.flip();
            long tocOffset = Integer.toUnsignedLong(h.getInt(12));

            ByteBuffer entry = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN);
            ch.read(entry, tocOffset + ((long) slot * 16L));
            entry.flip();
            long dataOffset = Integer.toUnsignedLong(entry.getInt(0));

            ByteBuffer flip = ByteBuffer.allocate(4);
            ch.read(flip, dataOffset);
            flip.flip();
            flip.put(0, (byte) (flip.get(0) ^ 0xFF));
            flip.position(0);
            ch.write(flip, dataOffset);
        }
    }

    private static void forgeUncompressedLen(Path path, int slot, int forgedLen) throws IOException {
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer h = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN);
            ch.read(h, 0L);
            h.flip();
            long tocOffset = Integer.toUnsignedLong(h.getInt(12));
            long paletteLen = Integer.toUnsignedLong(h.getInt(8));

            ByteBuffer val = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(forgedLen);
            val.flip();
            ch.write(val, tocOffset + ((long) slot * 16L) + 8L);

            recomputeHeaderCrc(ch, paletteLen, tocOffset);
        }
    }

    private static void forgeSchemaVersion(Path path, int version) throws IOException {
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer ver = ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort((short) version);
            ver.flip();
            ch.write(ver, 4L);
        }
    }

    private static void recomputeHeaderCrc(FileChannel ch, long paletteLen, long tocOffset) throws IOException {
        ByteBuffer all = ByteBuffer.allocate((int) (tocOffset + VlodRegionFile.TOC_TOTAL_BYTES))
                .order(ByteOrder.BIG_ENDIAN);
        ch.read(all, 0L);
        byte[] bytes = all.array();

        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(bytes, 0, 16);
        crc.update(bytes, 20, (int) (paletteLen + VlodRegionFile.TOC_TOTAL_BYTES));
        ByteBuffer crcBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt((int) crc.getValue());
        crcBuf.flip();
        ch.write(crcBuf, 16L);
    }
}
