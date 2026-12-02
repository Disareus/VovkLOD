package com.disareus.vovklod.producer;

import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.core.model.VoxelSection;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ProducerAndDebouncerTest {

    @Test
    void ordersUncapturedChunksFarthestFirstAndTracksBurstUnloadDrops() {
        var pool = Executors.newSingleThreadExecutor();
        try {
            LiveChunkSnapshotExtractor extractor = new LiveChunkSnapshotExtractor(pool, snap -> {});
            extractor.onChunkLoaded(1, 0);
            extractor.onChunkLoaded(12, 0);
            extractor.onChunkLoaded(-5, 3);
            assertEquals(3, extractor.pendingCount());

            long[] ordered = extractor.drainOrderedSnapshot(0, 0);
            assertEquals(3, ordered.length);
            assertEquals(12, ChunkPos.getX(ordered[0]));
            assertEquals(-5, ChunkPos.getX(ordered[1]));
            assertEquals(1, ChunkPos.getX(ordered[2]));

            extractor.onChunkLoaded(20, 20);
            extractor.onChunkUnloaded(20, 20);
            assertEquals(1L, extractor.burstUnloadDrops());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void extracts3dWaterSnowLeavesQuartBiomesAndSkyExposure() {
        LiveChunkSnapshotExtractor.SectionSource secNeg4 = new TestSection(-4, (lx, ly, lz) -> {
            if (lx == 0 && lz == 0) {
                if (ly == 0) {
                    return "minecraft:stone"; // y = -64
                }
                if (ly == 1) {
                    return "minecraft:oak_leaves"; // y = -63 (OPAQUE_TERRAIN)
                }
                if (ly == 5) {
                    return "minecraft:snow"; // y = -59 (OPAQUE_TERRAIN above air gap)
                }
                if (ly == 6) {
                    return "minecraft:kelp"; // y = -58 WATER
                }
            }
            return "minecraft:air";
        }, (lx, ly, lz) -> {
            if (lx == 0 && lz == 0 && ly == 6) {
                return LiveChunkSnapshotExtractor.BlockCategory.OPAQUE_WATER;
            }
            if (lx == 0 && lz == 0 && (ly == 0 || ly == 1 || ly == 5)) {
                return LiveChunkSnapshotExtractor.BlockCategory.OPAQUE_TERRAIN;
            }
            return LiveChunkSnapshotExtractor.BlockCategory.IGNORED_NON_SOLID;
        }, (qx, qy, qz) -> "biome_q_" + qx + "_" + qy + "_" + qz);

        VoxelChunkSnapshot snap = LiveChunkSnapshotExtractor.extractSnapshot(2, -3, List.of(secNeg4));
        assertEquals(2, snap.chunkX());
        assertEquals(-3, snap.chunkZ());

        int vStone = snap.voxelAtWorldY(0, -64, 0);
        assertTrue(VoxelSection.isOpaque(vStone));
        assertEquals("minecraft:stone", snap.blockPalette().getKey(VoxelSection.blockId(vStone)));
        assertFalse(VoxelSection.isSkyExposed(vStone));
        assertFalse(VoxelSection.isWater(vStone));

        int vLeaves = snap.voxelAtWorldY(0, -63, 0);
        assertEquals("minecraft:oak_leaves", snap.blockPalette().getKey(VoxelSection.blockId(vLeaves)));
        assertTrue(VoxelSection.isFoliageOrSurface(vLeaves));
        assertFalse(VoxelSection.isSkyExposed(vLeaves));
        assertEquals(13, VoxelSection.skyLight(vLeaves),
                "Exposed tree trunk/leaves next to air must get fallback skyLight=13 when rawSky < 0");

        assertTrue(VoxelSection.isAir(snap.voxelAtWorldY(0, -61, 0)));

        int vSnow = snap.voxelAtWorldY(0, -59, 0);
        assertEquals("minecraft:snow", snap.blockPalette().getKey(VoxelSection.blockId(vSnow)));
        assertTrue(VoxelSection.isSkyExposed(vSnow));
        assertFalse(VoxelSection.isWater(vSnow));

        int vWater = snap.voxelAtWorldY(0, -58, 0);
        assertEquals("minecraft:kelp", snap.blockPalette().getKey(VoxelSection.blockId(vWater)));
        assertTrue(VoxelSection.isWater(vWater));
        assertTrue(VoxelSection.isSkyExposed(vWater));
        assertEquals("biome_q_0_1_0", snap.biomePalette().getKey(VoxelSection.biomeId(vWater)));
    }

    @Test
    void debouncerCoalescesThrottlesAndDrainsSynchronously() {
        AtomicLong clock = new AtomicLong(1_000L);
        DirtyChunkDebouncer debouncer = new DirtyChunkDebouncer(clock::get, 1000L, 16);

        debouncer.markDirty(1, 2);
        clock.addAndGet(500L);
        debouncer.markDirty(1, 2);

        List<String> flushed = new ArrayList<>();
        assertEquals(0, debouncer.tickFlush((cx, cz) -> flushed.add(cx + "," + cz), null));

        clock.set(2500L);
        assertEquals(1, debouncer.tickFlush((cx, cz) -> flushed.add(cx + "," + cz), null));
        assertEquals(List.of("1,2"), flushed);

        for (int i = 0; i < 20; i++) {
            debouncer.markDirty(i, 0);
        }
        clock.addAndGet(1000L);
        flushed.clear();
        assertEquals(16, debouncer.tickFlush((cx, cz) -> flushed.add(cx + "," + cz), null));
        assertEquals(4, debouncer.pendingCount());

        assertEquals(4, debouncer.flushAllSync((cx, cz) -> flushed.add(cx + "," + cz)));
        assertEquals(0, debouncer.pendingCount());
        assertEquals(20, flushed.size());
    }

    @Test
    void turboPreloaderSpiralOrdersNearestRingsInsideCircle() {
        long[] spiral = TurboLodPreloader.buildSpiralOffsets(4, 8);
        assertTrue(spiral.length > 0);
        int prevRing = 0;
        for (long off : spiral) {
            int dx = ChunkPos.getX(off);
            int dz = ChunkPos.getZ(off);
            int cheb = Math.max(Math.abs(dx), Math.abs(dz));
            assertTrue(cheb >= 4 && cheb <= 8);
            assertTrue(dx * dx + dz * dz <= 64, "Offsets must stay within circular Euclidean radius");
            assertTrue(cheb >= prevRing, "Spiral must expand strictly outward ring-by-ring");
            prevRing = cheb;
        }

        long[] tileSpiral = TurboLodPreloader.buildTileSpiralOffsets(0, 8);
        assertEquals(0, ChunkPos.getX(tileSpiral[0]));
        assertEquals(0, ChunkPos.getZ(tileSpiral[0]));
        int prevTileRing = 0;
        for (long off : tileSpiral) {
            int dx = ChunkPos.getX(off);
            int dz = ChunkPos.getZ(off);
            int cheb = Math.max(Math.abs(dx), Math.abs(dz));
            assertTrue(dx * dx + dz * dz <= 64);
            assertTrue(cheb >= prevTileRing);
            prevTileRing = cheb;
        }

        // Flight-safe spiral puts visible rings [1..2] first, then backfills inner ring 0, then expands outward
        long[] flightSpiral = TurboLodPreloader.buildFlightSafeTileSpiral(1, 4);
        assertEquals(1, Math.max(Math.abs(ChunkPos.getX(flightSpiral[0])), Math.abs(ChunkPos.getZ(flightSpiral[0]))));
        boolean foundOrigin = false;
        for (long off : flightSpiral) {
            if (ChunkPos.getX(off) == 0 && ChunkPos.getZ(off) == 0) {
                foundOrigin = true;
                break;
            }
        }
        assertTrue(foundOrigin, "Flight-safe spiral must backfill origin tile (0,0) behind fast Elytra flights");
    }

    @Test
    void sealsDarkUndergroundCavesWhilePreservingSunlitSkyIslandGaps() {
        // Section 4 (y = 64..79): solid grass roof at y = 78; Section 3 (y = 48..63): dark cave at y = 55 (airSky=0)
        // Column (1, 0): sunlit floating island at y = 78 with sunlit air gap at y = 55 (airSky=15)
        LiveChunkSnapshotExtractor.SectionSource topSec = new LiveChunkSnapshotExtractor.SectionSource() {
            @Override public int sectionY() { return 4; }
            @Override public String blockKey(int lx, int ly, int lz) {
                return (ly == 14 && (lx == 0 || lx == 1) && lz == 0) ? "minecraft:grass_block" : "minecraft:air";
            }
            @Override public LiveChunkSnapshotExtractor.BlockCategory classify(int lx, int ly, int lz) {
                return (ly == 14 && (lx == 0 || lx == 1) && lz == 0)
                        ? LiveChunkSnapshotExtractor.BlockCategory.OPAQUE_TERRAIN
                        : LiveChunkSnapshotExtractor.BlockCategory.IGNORED_NON_SOLID;
            }
            @Override public String biomeKeyQuart(int qx, int qy, int qz) { return "minecraft:plains"; }
            @Override public int airSkyLight(int lx, int ly, int lz) { return (lx == 0 && lz == 0 && ly < 14) ? 0 : 15; }
        };
        LiveChunkSnapshotExtractor.SectionSource caveSec = new LiveChunkSnapshotExtractor.SectionSource() {
            @Override public int sectionY() { return 3; }
            @Override public String blockKey(int lx, int ly, int lz) { return "minecraft:air"; }
            @Override public LiveChunkSnapshotExtractor.BlockCategory classify(int lx, int ly, int lz) {
                return LiveChunkSnapshotExtractor.BlockCategory.IGNORED_NON_SOLID;
            }
            @Override public String biomeKeyQuart(int qx, int qy, int qz) { return "minecraft:plains"; }
            @Override public int airSkyLight(int lx, int ly, int lz) { return (lx == 0 && lz == 0) ? 0 : 15; }
        };

        VoxelChunkSnapshot snap = LiveChunkSnapshotExtractor.extractSnapshot(0, 0, 3, 2, List.of(caveSec, topSec));
        int sealedCave = snap.voxelAtWorldY(0, 55, 0);
        assertTrue(VoxelSection.isOpaque(sealedCave), "Dark underground cave (skyLight=0) must be sealed solid");
        assertEquals("minecraft:stone", snap.blockPalette().getKey(VoxelSection.blockId(sealedCave)));

        int openIslandGap = snap.voxelAtWorldY(1, 55, 0);
        assertTrue(VoxelSection.isAir(openIslandGap), "Sunlit air gap beneath floating island (skyLight=15) must remain air");
    }

    @Test
    void noiseColumnSurfaceClassifierMapsBiomesAndUnderwaterDepthAccurately() {
        var forest = NoiseColumnLodGenerator.classifySurface("minecraft:forest", 70, 63, false);
        assertEquals("minecraft:grass_block", forest.topBlock());
        assertEquals("minecraft:dirt", forest.subBlock());
        assertEquals("minecraft:water", forest.waterTopBlock());

        var desert = NoiseColumnLodGenerator.classifySurface("minecraft:desert", 68, 63, false);
        assertEquals("minecraft:sand", desert.topBlock());
        assertEquals("minecraft:sandstone", desert.subBlock());

        var peaks = NoiseColumnLodGenerator.classifySurface("minecraft:jagged_peaks", 180, 63, false);
        assertEquals("minecraft:snow_block", peaks.topBlock());
        assertEquals("minecraft:stone", peaks.subBlock());

        var badlands = NoiseColumnLodGenerator.classifySurface("terralith:bryce_canyon", 90, 63, false);
        assertEquals("minecraft:red_sand", badlands.topBlock());
        assertTrue(badlands.subBlock().contains("terracotta"));

        var frozenOcean = NoiseColumnLodGenerator.classifySurface("minecraft:frozen_ocean", 40, 63, true);
        assertEquals("minecraft:gravel", frozenOcean.topBlock());
        assertEquals("minecraft:ice", frozenOcean.waterTopBlock());

        var shallowBeachFloor = NoiseColumnLodGenerator.classifySurface("minecraft:ocean", 60, 63, true);
        assertEquals("minecraft:sand", shallowBeachFloor.topBlock());
    }

    @Test
    void tileSynthesisInterpolatesSlopesCollapsesUndergroundAndPreservesFloatingIslands() {
        assertEquals(64, NoiseColumnLodGenerator.bilinearInt(64, 80, 64, 80, 0.0f, 0.0f));
        assertEquals(72, NoiseColumnLodGenerator.bilinearInt(64, 80, 64, 80, 0.5f, 0.5f));
        assertEquals(80, NoiseColumnLodGenerator.bilinearInt(64, 80, 64, 80, 1.0f, 1.0f));

        // 5x5 anchor grid (anchorStep = 16) over a 4x4-chunk tile (64x64 blocks)
        // Left side (ax <= 1): ocean floor y=40 with a floating island y=[140..160]
        // Right side (ax >= 2): rising grassy hill y=68 -> 92
        int gridSide = 5;
        NoiseColumnLodGenerator.AnchorSample[] anchors = new NoiseColumnLodGenerator.AnchorSample[gridSide * gridSide];
        for (int az = 0; az < gridSide; az++) {
            for (int ax = 0; ax < gridSide; ax++) {
                if (ax <= 1) {
                    anchors[az * gridSide + ax] = new NoiseColumnLodGenerator.AnchorSample(40, 140, 160, "minecraft:ocean");
                } else {
                    int hillY = 68 + (ax - 2) * 12;
                    anchors[az * gridSide + ax] = new NoiseColumnLodGenerator.AnchorSample(
                            hillY, Integer.MIN_VALUE, hillY, "minecraft:plains");
                }
            }
        }

        boolean[] mask = new boolean[16];
        mask[0] = true; // chunk (0, 0): ocean + floating island
        mask[3] = true; // chunk (3, 0): hill

        VoxelChunkSnapshot[] tile = NoiseColumnLodGenerator.synthesizeTileFromAnchors(
                0, 0, -4, 24, -64, 320, 63, 16, 4, anchors, mask);
        assertNotNull(tile[0]);
        assertNull(tile[1], "Unrequested chunks in mask must remain null");
        assertNotNull(tile[3]);

        // Verify ocean floor, water fill, air gap, and floating island in chunk (0, 0)
        VoxelChunkSnapshot oceanChunk = tile[0];
        assertTrue(oceanChunk.section(0).isUniform(), "Deep underground section y=-64..-49 must collapse to uniform");
        int vFloor = oceanChunk.voxelAtWorldY(0, 40, 0);
        assertEquals("minecraft:gravel", oceanChunk.blockPalette().getKey(VoxelSection.blockId(vFloor)));
        assertFalse(VoxelSection.isWater(vFloor));

        int vWaterTop = oceanChunk.voxelAtWorldY(0, 62, 0);
        assertTrue(VoxelSection.isWater(vWaterTop));
        assertEquals("minecraft:water", oceanChunk.blockPalette().getKey(VoxelSection.blockId(vWaterTop)));

        assertTrue(VoxelSection.isAir(oceanChunk.voxelAtWorldY(0, 100, 0)), "Air gap beneath floating island must remain empty");

        int vIslandTop = oceanChunk.voxelAtWorldY(0, 160, 0);
        assertTrue(VoxelSection.isOpaque(vIslandTop));
        assertTrue(VoxelSection.isSkyExposed(vIslandTop));
        assertEquals(15, VoxelSection.skyLight(vIslandTop));

        // Verify smooth rising hill slope in chunk (3, 0)
        VoxelChunkSnapshot hillChunk = tile[3];
        int vSlopeWest = hillChunk.voxelAtWorldY(2, 82, 2);
        int vSlopeEast = hillChunk.voxelAtWorldY(14, 90, 2);
        assertTrue(VoxelSection.isOpaque(vSlopeWest), "Interpolated west side of chunk 3 must be solid near y=82");
        assertTrue(VoxelSection.isOpaque(vSlopeEast), "Interpolated east side of chunk 3 must be solid near y=90");
        assertTrue(VoxelSection.isAir(hillChunk.voxelAtWorldY(2, 90, 2)), "West side must be lower than east side along slope");
    }

    @Test
    void turboTreeCanopiesSynthesizeBiomeAppropriateTreesOnlyInForestedBiomes() {
        assertNull(NoiseColumnLodGenerator.classifyTreeCanopy("minecraft:plains"));
        assertNull(NoiseColumnLodGenerator.classifyTreeCanopy("minecraft:desert"));
        assertNull(NoiseColumnLodGenerator.classifyTreeCanopy("minecraft:ocean"));
        assertNull(NoiseColumnLodGenerator.classifyTreeCanopy("minecraft:jagged_peaks"));

        var taiga = NoiseColumnLodGenerator.classifyTreeCanopy("minecraft:snowy_taiga");
        assertNotNull(taiga);
        assertEquals("minecraft:spruce_leaves", taiga.leafBlock());
        assertTrue(taiga.conical());
        assertTrue(taiga.snowyTop());

        var cherry = NoiseColumnLodGenerator.classifyTreeCanopy("minecraft:cherry_grove");
        assertNotNull(cherry);
        assertEquals("minecraft:cherry_leaves", cherry.leafBlock());

        // Synthesize a dark_forest tile at fillStep=1 (3D trees) and verify leaves & logs are placed above ground y=70
        int gridSide = 5;
        NoiseColumnLodGenerator.AnchorSample[] forestAnchors = new NoiseColumnLodGenerator.AnchorSample[gridSide * gridSide];
        for (int i = 0; i < forestAnchors.length; i++) {
            forestAnchors[i] = new NoiseColumnLodGenerator.AnchorSample(70, Integer.MIN_VALUE, 70, "minecraft:dark_forest");
        }
        boolean[] mask = new boolean[16];
        mask[0] = true;
        VoxelChunkSnapshot[] tile = NoiseColumnLodGenerator.synthesizeTileFromAnchors(
                0, 0, -4, 24, -64, 320, 63, 16, 1, forestAnchors, mask);
        VoxelChunkSnapshot chunk = tile[0];
        assertNotNull(chunk);

        int leafBlocks = 0;
        int logBlocks = 0;
        for (int wy = 71; wy <= 82; wy++) {
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    int v = chunk.voxelAtWorldY(lx, wy, lz);
                    if (!VoxelSection.isAir(v)) {
                        String key = chunk.blockPalette().getKey(VoxelSection.blockId(v));
                        if ("minecraft:dark_oak_leaves".equals(key)) {
                            leafBlocks++;
                        } else if ("minecraft:dark_oak_log".equals(key)) {
                            logBlocks++;
                        }
                    }
                }
            }
        }
        assertTrue(leafBlocks > 20, "Dark forest Turbo chunk must synthesize 3D procedural leaf canopies");
        assertTrue(logBlocks > 0, "Dark forest Turbo chunk must synthesize tree trunks");
    }

    @FunctionalInterface
    interface BlockKeyFn {
        String get(int lx, int ly, int lz);
    }

    @FunctionalInterface
    interface ClassifyFn {
        LiveChunkSnapshotExtractor.BlockCategory get(int lx, int ly, int lz);
    }

    @FunctionalInterface
    interface BiomeFn {
        String get(int qx, int qy, int qz);
    }

    private record TestSection(
            int sectionY,
            BlockKeyFn blockFn,
            ClassifyFn classifyFn,
            BiomeFn biomeFn) implements LiveChunkSnapshotExtractor.SectionSource {
        @Override
        public String blockKey(int lx, int ly, int lz) {
            return blockFn.get(lx, ly, lz);
        }

        @Override
        public LiveChunkSnapshotExtractor.BlockCategory classify(int lx, int ly, int lz) {
            return classifyFn.get(lx, ly, lz);
        }

        @Override
        public String biomeKeyQuart(int qx, int qy, int qz) {
            return biomeFn.get(qx, qy, qz);
        }
    }
}
