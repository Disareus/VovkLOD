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

        var badlandsValley = NoiseColumnLodGenerator.classifySurface("minecraft:badlands", 68, 63, false);
        assertEquals("minecraft:red_sand", badlandsValley.topBlock());
        assertTrue(badlandsValley.subBlock().contains("terracotta"));

        var badlandsMountain = NoiseColumnLodGenerator.classifySurface("terralith:bryce_canyon", 90, 63, false);
        assertTrue(badlandsMountain.topBlock().contains("terracotta"),
                "Badlands plateaus & ceramic mountains above Y=74 must be terracotta, not red_sand: " + badlandsMountain.topBlock());
        assertTrue(badlandsMountain.subBlock().contains("terracotta"));

        var volcanicPeak = NoiseColumnLodGenerator.classifySurface("terralith:volcanic_peaks", 140, 63, false, 1.5f);
        assertEquals("minecraft:blackstone", volcanicPeak.topBlock(),
                "Volcanic mountains must expose blackstone instead of plain stone");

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

        var woodedBadlands = NoiseColumnLodGenerator.classifyTreeCanopy("minecraft:wooded_badlands");
        assertNotNull(woodedBadlands, "Wooded badlands must synthesize oak canopies instead of returning null");
        assertEquals("minecraft:oak_leaves", woodedBadlands.leafBlock());

        var mangrove = NoiseColumnLodGenerator.classifyTreeCanopy("minecraft:mangrove_swamp");
        assertNotNull(mangrove);
        assertEquals("minecraft:mangrove_leaves", mangrove.leafBlock(),
                "Mangrove swamp must never misclassify 'grove' substring as snowy spruce!");

        var tropicalGrove = NoiseColumnLodGenerator.classifyTreeCanopy("terralith:tropical_grove");
        assertNotNull(tropicalGrove);
        assertEquals("minecraft:jungle_leaves", tropicalGrove.leafBlock(),
                "Tropical/jungle groves must synthesize jungle canopies instead of spruce!");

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

        // Verify visible surface structure filter skips underground mineshafts/trial chambers while keeping villages & castles
        assertTrue(TurboLodPreloader.isVisibleSurfaceStructureKey("minecraft:villages"));
        assertTrue(TurboLodPreloader.isVisibleSurfaceStructureKey("minecraft:woodland_mansions"));
        assertTrue(TurboLodPreloader.isVisibleSurfaceStructureKey("minecraft:pillager_outposts"));
        assertTrue(TurboLodPreloader.isVisibleSurfaceStructureKey("modded:sky_castle"));
        assertFalse(TurboLodPreloader.isVisibleSurfaceStructureKey("minecraft:mineshafts"));
        assertFalse(TurboLodPreloader.isVisibleSurfaceStructureKey("minecraft:trial_chambers"));
        assertFalse(TurboLodPreloader.isVisibleSurfaceStructureKey("minecraft:ancient_cities"));
        assertFalse(TurboLodPreloader.isVisibleSurfaceStructureKey("minecraft:buried_treasures"));

        // Verify procedural ground flora places wildflowers/grass in meadows & flower forests while skipping deserts
        int flowerHits = 0;
        for (int x = 0; x < 32; x++) {
            for (int z = 0; z < 32; z++) {
                if (NoiseColumnLodGenerator.pickProceduralGroundFlora("minecraft:flower_forest", x, z, 72, 63) != null) {
                    flowerHits++;
                }
                assertNull(NoiseColumnLodGenerator.pickProceduralGroundFlora("minecraft:desert", x, z, 72, 63));
            }
        }
        assertTrue(flowerHits > 100, "Flower forest must synthesize rich procedural wildflower & grass patches");
    }

    @Test
    void startupPrewarmerRespectsStrictTimeBudgetAndSelectsFastSteps() {
        var near = StartupLodPrewarmer.selectStartupSteps(16);
        assertEquals(4, near.anchorStep());
        assertEquals(1, near.fillStep());

        var midNear = StartupLodPrewarmer.selectStartupSteps(48);
        assertEquals(8, midNear.anchorStep());
        assertEquals(2, midNear.fillStep());

        var outer = StartupLodPrewarmer.selectStartupSteps(88);
        assertEquals(16, outer.anchorStep());
        assertEquals(2, outer.fillStep());

        var frozenCliff = NoiseColumnLodGenerator.classifySurface("minecraft:frozen_peaks", 130, 63, false, 2.0f);
        assertEquals("minecraft:packed_ice", frozenCliff.topBlock(), "Steep frozen cliffs must expose packed_ice instead of stone");

        // Under generous budget, work-stealing loop processes every tile exactly once
        long[] spiral = TurboLodPreloader.buildFlightSafeTileSpiral(2, 6);
        java.util.concurrent.atomic.AtomicInteger cursor = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicInteger visited = new java.util.concurrent.atomic.AtomicInteger(0);
        int processed = StartupLodPrewarmer.runWorkerLoop(
                spiral, cursor, stop, System.nanoTime() + 5_000_000_000L, idx -> visited.incrementAndGet());
        assertEquals(spiral.length, processed);
        assertEquals(spiral.length, visited.get());

        // With an already-expired deadline, loop exits immediately with 0 tiles processed (never blocks!)
        cursor.set(0);
        visited.set(0);
        int expired = StartupLodPrewarmer.runWorkerLoop(
                spiral, cursor, stop, System.nanoTime() - 1L, idx -> visited.incrementAndGet());
        assertEquals(0, expired);
        assertEquals(0, visited.get());

        // With stop flag set mid-flight, loop halts immediately
        cursor.set(0);
        int stopped = StartupLodPrewarmer.runWorkerLoop(
                spiral, cursor, stop, System.nanoTime() + 5_000_000_000L, idx -> {
                    if (idx >= 4) {
                        stop.set(true);
                    }
                });
        assertEquals(5, stopped);
    }

    @Test
    void fastDensityCompilerMemoizes2DAndFlatNodesAcrossVerticalColumnProbes() {
        java.util.concurrent.atomic.AtomicInteger evalCount2D = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger evalCountFlat = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger evalCountOnce = new java.util.concurrent.atomic.AtomicInteger();

        net.minecraft.world.level.levelgen.DensityFunction expensive2D =
                new net.minecraft.world.level.levelgen.DensityFunction.SimpleFunction() {
                    @Override
                    public double compute(FunctionContext ctx) {
                        evalCount2D.incrementAndGet();
                        return ctx.blockX() * 0.1 + ctx.blockZ() * 0.2;
                    }

                    @Override
                    public double minValue() {
                        return -1000.0;
                    }

                    @Override
                    public double maxValue() {
                        return 1000.0;
                    }

                    @Override
                    public net.minecraft.util.KeyDispatchDataCodec<? extends net.minecraft.world.level.levelgen.DensityFunction> codec() {
                        return null;
                    }
                };

        net.minecraft.world.level.levelgen.DensityFunction expensiveFlat =
                new net.minecraft.world.level.levelgen.DensityFunction.SimpleFunction() {
                    @Override
                    public double compute(FunctionContext ctx) {
                        evalCountFlat.incrementAndGet();
                        return (ctx.blockX() >> 2) + (ctx.blockZ() >> 2);
                    }

                    @Override
                    public double minValue() {
                        return -1000.0;
                    }

                    @Override
                    public double maxValue() {
                        return 1000.0;
                    }

                    @Override
                    public net.minecraft.util.KeyDispatchDataCodec<? extends net.minecraft.world.level.levelgen.DensityFunction> codec() {
                        return null;
                    }
                };

        net.minecraft.world.level.levelgen.DensityFunction expensive3D =
                new net.minecraft.world.level.levelgen.DensityFunction.SimpleFunction() {
                    @Override
                    public double compute(FunctionContext ctx) {
                        evalCountOnce.incrementAndGet();
                        return ctx.blockY() * 0.5;
                    }

                    @Override
                    public double minValue() {
                        return -1000.0;
                    }

                    @Override
                    public double maxValue() {
                        return 1000.0;
                    }

                    @Override
                    public net.minecraft.util.KeyDispatchDataCodec<? extends net.minecraft.world.level.levelgen.DensityFunction> codec() {
                        return null;
                    }
                };

        net.minecraft.world.level.levelgen.DensityFunction rawGraph =
                net.minecraft.world.level.levelgen.DensityFunctions.add(
                        net.minecraft.world.level.levelgen.DensityFunctions.add(
                                net.minecraft.world.level.levelgen.DensityFunctions.cache2d(expensive2D),
                                net.minecraft.world.level.levelgen.DensityFunctions.flatCache(expensiveFlat)),
                        net.minecraft.world.level.levelgen.DensityFunctions.add(
                                net.minecraft.world.level.levelgen.DensityFunctions.cacheOnce(expensive3D),
                                net.minecraft.world.level.levelgen.DensityFunctions.cacheOnce(expensive3D)));

        net.minecraft.world.level.levelgen.DensityFunction compiled = FastDensityCompiler.compileFunction(rawGraph);
        // Probe 16 different Y values at the SAME (x=32, z=48)
        for (int y = 0; y < 16; y++) {
            double v = compiled.compute(new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(32, y * 8, 48));
            double expected = (32 * 0.1 + 48 * 0.2) + ((32 >> 2) + (48 >> 2)) + (y * 8 * 0.5) * 2.0;
            assertEquals(expected, v, 1e-6);
        }
        assertEquals(1, evalCount2D.get(), "Cache2D node must evaluate ONCE across all 16 vertical probes!");
        assertEquals(1, evalCountFlat.get(), "FlatCache node must evaluate ONCE across all 16 vertical probes!");
        assertEquals(16, evalCountOnce.get(), "Shared CacheOnce diamond must evaluate ONCE per (x,y,z) instead of twice!");
    }

    @Test
    void directCoarseVolumeSynthesisBuildsExactSeaLevel63OceanAndPrebuiltMeshes() {
        int gridSide = 5; // anchorStep = 16
        NoiseColumnLodGenerator.AnchorSample[] anchors = new NoiseColumnLodGenerator.AnchorSample[gridSide * gridSide];
        for (int az = 0; az < gridSide; az++) {
            for (int ax = 0; ax < gridSide; ax++) {
                // Half ocean (groundY=42), half mountain (groundY=96)
                if (ax < 2) {
                    anchors[az * gridSide + ax] = new NoiseColumnLodGenerator.AnchorSample(42, Integer.MIN_VALUE, 42, "minecraft:ocean");
                } else {
                    anchors[az * gridSide + ax] = new NoiseColumnLodGenerator.AnchorSample(96, Integer.MIN_VALUE, 96, "minecraft:forest");
                }
            }
        }

        com.disareus.vovklod.core.model.CanonicalPalette blocks = new com.disareus.vovklod.core.model.CanonicalPalette("minecraft:air");
        com.disareus.vovklod.core.model.CanonicalPalette biomes = new com.disareus.vovklod.core.model.CanonicalPalette("minecraft:plains");
        var coarse = NoiseColumnLodGenerator.synthesizeCoarseVolumeFromAnchors(
                0, 0, -64, 320, 63, 8, 16, anchors, blocks, biomes);
        assertNotNull(coarse);
        assertEquals(8, coarse.volume().stride());
        assertEquals(8, coarse.volume().sizeX());
        assertEquals(8, coarse.volume().sizeZ());

        java.nio.ByteBuffer vBuf = java.nio.ByteBuffer.allocateDirect(128 * 1024).order(java.nio.ByteOrder.nativeOrder());
        com.disareus.vovklod.core.mesh.ColorResolver resolver = (blk, bio, flags, top) -> 0x558844;
        var res = com.disareus.vovklod.core.mesh.VoxelGreedyMesher.buildTileMeshFromGrid(
                coarse.volume(), coarse.waterTopDrops(), blocks, biomes, resolver, -64, null, true, vBuf, null);
        assertFalse(res.overflowed());
        assertTrue(res.opaqueIndexCount() > 0, "Mountain half must emit opaque terrain quads");
        assertTrue(res.indexCount() > res.opaqueIndexCount(), "Ocean half must emit water quads");

        // Verify PrebuiltTileMesh ingestion and Frame-1 drain path
        byte[] packed = new byte[vBuf.position()];
        vBuf.flip();
        vBuf.get(packed);
        var prebuilt = new com.disareus.vovklod.render.LodTileMeshCoordinator.PrebuiltTileMesh(
                3, -2, 8, packed, res.indexCount(), res.opaqueIndexCount(),
                res.minWorldY(), res.maxWorldY(), res.opaqueDirQuads(), res.waterDirQuads());
        try (var staging = new com.disareus.vovklod.render.memory.DirectStagingPool(2, 64 * 1024, 4 * 1024);
             var coord = new com.disareus.vovklod.render.LodTileMeshCoordinator(
                     (cx, cz) -> java.util.concurrent.CompletableFuture.completedFuture(java.util.Optional.empty()),
                     staging, resolver, java.util.concurrent.Executors.newSingleThreadExecutor())) {
            coord.ingestPrebuiltMeshes(java.util.List.of(prebuilt));
            assertEquals(com.disareus.vovklod.render.LodTileMeshCoordinator.TileState.READY, coord.getTileState(3, -2));
            assertEquals(1, coord.pendingUploadCount());

            java.util.concurrent.atomic.AtomicInteger drainedBytes = new java.util.concurrent.atomic.AtomicInteger();
            int uploaded = coord.drainPrebuiltUploads(64, (tx, tz, st, vb, ib, ic, oic, minY, maxY, od, wd) -> {
                assertEquals(3, tx);
                assertEquals(-2, tz);
                assertEquals(8, st);
                drainedBytes.set(vb.remaining());
                return true;
            });
            assertEquals(1, uploaded);
            assertEquals(packed.length, drainedBytes.get());
            assertEquals(0, coord.pendingUploadCount());
        }
    }

    @Test
    void turboServerHealthGovernorDetectsSingleTickSpikesAndPendingTaskBacklog() {
        long[] healthyTicks = new long[100];
        java.util.Arrays.fill(healthyTicks, 12_000_000L); // 12 ms ticks
        var healthy = TurboLodPreloader.evaluateServerHealth(12.0f, healthyTicks, 50, 0, 40);
        assertFalse(healthy.overloaded(), "12ms server with 0 pending tasks must not be overloaded");
        assertFalse(healthy.moderateLoad(), "12ms server with 0 pending tasks must not be moderate load");

        // Single 65ms spike in the last 10 ticks must immediately flag overloaded even when smoothed MSPT is still 15ms!
        long[] spikedTicks = healthyTicks.clone();
        spikedTicks[48] = 65_000_000L;
        var spiked = TurboLodPreloader.evaluateServerHealth(15.0f, spikedTicks, 50, 0, 40);
        assertTrue(spiked.overloaded(), "Single 65ms recent tick spike must trigger immediate overload protection");
        assertTrue(spiked.recentPeakMs() >= 64.9f);

        // Scheduled-task backlog (>12 queued server.execute tasks) must immediately flag overloaded even at low MSPT!
        var taskBacklog = TurboLodPreloader.evaluateServerHealth(14.0f, healthyTicks, 50, 14, 40);
        assertTrue(taskBacklog.overloaded(), "Queued server scheduled-task backlog must trigger immediate backpressure");

        // Moderate load: 1 pending task or ~28ms ticks should throttle without full pause
        long[] warmTicks = new long[100];
        java.util.Arrays.fill(warmTicks, 26_000_000L);
        var moderate = TurboLodPreloader.evaluateServerHealth(25.0f, warmTicks, 50, 1, 40);
        assertFalse(moderate.overloaded());
        assertTrue(moderate.moderateLoad(), "26ms server with 1 pending task must enter moderate throttle tier");
    }

    @Test
    void badlandsAndVolcanicCliffsPreserveStrataWithoutGrayStone() {
        int gridSide = 5;
        NoiseColumnLodGenerator.AnchorSample[] mesaAnchors = new NoiseColumnLodGenerator.AnchorSample[gridSide * gridSide];
        for (int az = 0; az < gridSide; az++) {
            for (int ax = 0; ax < gridSide; ax++) {
                // Steep ceramic cliff: ax <= 1 valley at Y=66, ax >= 2 high mesa plateau at Y=118
                int y = (ax <= 1) ? 66 : 118;
                mesaAnchors[az * gridSide + ax] = new NoiseColumnLodGenerator.AnchorSample(y, Integer.MIN_VALUE, y, "minecraft:badlands");
            }
        }
        boolean[] mask = new boolean[16];
        mask[0] = true; // valley chunk
        mask[1] = true; // steep cliff ramp chunk (Y=66 -> Y=118)
        mask[2] = true; // plateau chunk (Y=118)
        VoxelChunkSnapshot[] mesaTile = NoiseColumnLodGenerator.synthesizeTileFromAnchors(
                0, 0, -4, 24, -64, 320, 63, 16, 2, mesaAnchors, mask);

        VoxelChunkSnapshot valley = mesaTile[0];
        assertNotNull(valley);
        int vValley = valley.voxelAtWorldY(0, 66, 0);
        assertEquals("minecraft:red_sand", valley.blockPalette().getKey(VoxelSection.blockId(vValley)));

        VoxelChunkSnapshot ramp = mesaTile[1];
        assertNotNull(ramp);
        // Check exposed cliff face 12 blocks down inside the ramp (lx=14 has gY~115, adjacent to lower valley)
        int vRampCliff = ramp.voxelAtWorldY(14, 102, 8);
        assertFalse(VoxelSection.isAir(vRampCliff));
        assertTrue(ramp.blockPalette().getKey(VoxelSection.blockId(vRampCliff)).contains("terracotta"),
                "Exposed Badlands cliff wall must stay terracotta strata instead of reverting to gray stone");

        VoxelChunkSnapshot plateau = mesaTile[2];
        assertNotNull(plateau);
        int vTop = plateau.voxelAtWorldY(14, 118, 8);
        assertTrue(plateau.blockPalette().getKey(VoxelSection.blockId(vTop)).contains("terracotta"),
                "Mesa plateau top at Y=118 must be terracotta, not red_sand");
        // Chunk-border cliff face at lx=0, Y=106 (depth=12) must also stay terracotta!
        int vBorderCliff = plateau.voxelAtWorldY(0, 106, 8);
        assertFalse(VoxelSection.isAir(vBorderCliff));
        assertTrue(plateau.blockPalette().getKey(VoxelSection.blockId(vBorderCliff)).contains("terracotta"),
                "Chunk-border Badlands cliff edge must stay terracotta instead of gray stone");

        // Volcanic peak cliff: must expose blackstone/basalt/deepslate rather than plain minecraft:stone
        NoiseColumnLodGenerator.AnchorSample[] volcanicAnchors = new NoiseColumnLodGenerator.AnchorSample[gridSide * gridSide];
        for (int az = 0; az < gridSide; az++) {
            for (int ax = 0; ax < gridSide; ax++) {
                int y = 76 + ax * 18;
                volcanicAnchors[az * gridSide + ax] = new NoiseColumnLodGenerator.AnchorSample(
                        y, Integer.MIN_VALUE, y, "terralith:volcanic_peaks");
            }
        }
        VoxelChunkSnapshot[] volcanicTile = NoiseColumnLodGenerator.synthesizeTileFromAnchors(
                0, 0, -4, 24, -64, 320, 63, 16, 2, volcanicAnchors, mask);
        VoxelChunkSnapshot peak = volcanicTile[2];
        assertNotNull(peak);
        int vPeak = peak.voxelAtWorldY(8, 121, 8);
        assertFalse(VoxelSection.isAir(vPeak));
        String peakKey = peak.blockPalette().getKey(VoxelSection.blockId(vPeak));
        assertNotEquals("minecraft:stone", peakKey, "Volcanic peaks must not default to plain minecraft:stone");
        assertTrue(peakKey.equals("minecraft:blackstone") || peakKey.equals("minecraft:basalt")
                || peakKey.equals("minecraft:deepslate"), "Expected volcanic rock, got " + peakKey);
    }

    @Test
    void topDownSurfaceProbeAnd3dClimateCachePreventMissingMountainsAndBiomeBleeding() {
        // Mountain / coastal island rising to Y=128 above a hollow sea-level cave (Y=36..74 air, Y<=35 seafloor)
        net.minecraft.world.level.levelgen.DensityFunction islandOverCave =
                new net.minecraft.world.level.levelgen.DensityFunction.SimpleFunction() {
                    @Override
                    public double compute(FunctionContext ctx) {
                        int y = ctx.blockY();
                        if (y <= 35) {
                            return 1.0; // seafloor below cave
                        }
                        if (y >= 75 && y <= 128) {
                            return 1.0; // coastal mountain / island above cave!
                        }
                        return -1.0; // air (cave at 36..74 and sky > 128)
                    }

                    @Override
                    public double minValue() {
                        return -1.0;
                    }

                    @Override
                    public double maxValue() {
                        return 1.0;
                    }

                    @Override
                    public net.minecraft.util.KeyDispatchDataCodec<? extends net.minecraft.world.level.levelgen.DensityFunction> codec() {
                        return null;
                    }
                };

        // Even when previous ocean anchor gave hintY = 35 (inside/below the cave!), top-down scan MUST find Y = 128!
        int foundTopY = NoiseColumnLodGenerator.findHighestSolidSurfaceTopDown(
                islandOverCave, 100, 200, -64, 319, 63, 35, 1);
        assertEquals(128, foundTopY,
                "Top-down surface probe must never get trapped in caves beneath islands or mountains");

        // 3D climate sampler memoization: probing high altitude (y=220, freezing -0.8) must NOT pollute ground (y=68, warm +0.95 jungle)!
        net.minecraft.world.level.levelgen.DensityFunction yDependentTemp =
                new net.minecraft.world.level.levelgen.DensityFunction.SimpleFunction() {
                    @Override
                    public double compute(FunctionContext ctx) {
                        return ctx.blockY() > 150 ? -0.80 : 0.95;
                    }

                    @Override
                    public double minValue() {
                        return -1.0;
                    }

                    @Override
                    public double maxValue() {
                        return 1.0;
                    }

                    @Override
                    public net.minecraft.util.KeyDispatchDataCodec<? extends net.minecraft.world.level.levelgen.DensityFunction> codec() {
                        return null;
                    }
                };
        net.minecraft.world.level.levelgen.DensityFunction zeroFn = net.minecraft.world.level.levelgen.DensityFunctions.zero();
        net.minecraft.world.level.biome.Climate.Sampler rawSampler = new net.minecraft.world.level.biome.Climate.Sampler(
                yDependentTemp, zeroFn, zeroFn, zeroFn, zeroFn, zeroFn, java.util.List.of());
        net.minecraft.world.level.biome.Climate.Sampler compiledSampler =
                FastDensityCompiler.compileClimateSampler(rawSampler);

        double highSkyTemp = compiledSampler.temperature().compute(
                new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(64, 220, 64));
        double jungleGroundTemp = compiledSampler.temperature().compute(
                new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(64, 68, 64));
        assertEquals(-0.80, highSkyTemp, 1e-6);
        assertEquals(0.95, jungleGroundTemp, 1e-6,
                "3D climate cache must preserve warm ground temperature after high-altitude sky probes at same (X,Z)");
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

    @Test
    void netherAndEndExtractionPreservesOpenCavernsAndSetsAmbientSkyLight() {
        // Roof at y=15 (netherrack) + floor at y=0 (netherrack) + open cavern air at y=1..14
        TestSection cavernSec = new TestSection(
                0,
                (lx, ly, lz) -> (ly == 0 || ly == 15) ? "minecraft:netherrack" : "minecraft:air",
                (lx, ly, lz) -> (ly == 0 || ly == 15)
                        ? LiveChunkSnapshotExtractor.BlockCategory.OPAQUE_TERRAIN
                        : LiveChunkSnapshotExtractor.BlockCategory.IGNORED_NON_SOLID,
                (qx, qy, qz) -> "minecraft:nether_wastes");

        var snap = LiveChunkSnapshotExtractor.extractSnapshot(0, 0, 0, 1, java.util.List.of(cavernSec), false, false);
        var sec = snap.section(0);
        // Cavern air at y=2 (below roof y=15) MUST remain air (never sealed as stone!)
        assertTrue(com.disareus.vovklod.core.model.VoxelSection.isAir(sec.get(8, 2, 8)),
                "Nether cavern air beneath roof must never be sealed as underground stone");
        // Floor netherrack must receive ambient skyLight=12 when hasSkyLight=false so Nether/End never render pitch black
        int floorVox = sec.get(8, 0, 8);
        assertFalse(com.disareus.vovklod.core.model.VoxelSection.isAir(floorVox));
        assertEquals(12, com.disareus.vovklod.core.model.VoxelSection.skyLight(floorVox));
    }
}
