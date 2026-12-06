package com.disareus.vovklod.core;

import com.disareus.vovklod.core.downsample.VoxelMipDownsampler;
import com.disareus.vovklod.core.mesh.ColorResolver;
import com.disareus.vovklod.core.mesh.LodBlockQuality;
import com.disareus.vovklod.core.mesh.VoxelGreedyMesher;
import com.disareus.vovklod.core.model.CanonicalPalette;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.core.model.VoxelSection;
import com.disareus.vovklod.producer.NoiseColumnLodGenerator;
import com.disareus.vovklod.render.color.ClientColorLookup;
import com.disareus.vovklod.render.gl.BlockTextureArray;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.*;

class VoxelDownsamplerAndMesherTest {

    @Test
    void mergesSolid16CubeIntoSixQuadsViaSixFaceGreedyMesher() {
        CanonicalPalette blocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette biomes = new CanonicalPalette("minecraft:plains");
        int stone = blocks.getOrRegister("minecraft:stone");
        int plains = biomes.getOrRegister("minecraft:plains");

        // Place solid uniform 16x16x16 cube at section y=0 (worldY = 0..15) inside chunk (0,0) of a 4x4 tile.
        // minSectionY = -4 (minBuildHeight = -64), so y=0 is well above -64 -> all 6 exterior faces emit!
        int secCount = 8; // y = -64..63
        VoxelSection[] sections = new VoxelSection[secCount];
        for (int i = 0; i < secCount; i++) {
            sections[i] = VoxelSection.EMPTY;
        }
        sections[4] = VoxelSection.ofUniform(VoxelSection.pack(stone, plains, 15, 0, false, false));

        VoxelChunkSnapshot[] tileChunks = new VoxelChunkSnapshot[16];
        tileChunks[0] = new VoxelChunkSnapshot(0, 0, -4, secCount, blocks, biomes, sections);

        CanonicalPalette unifiedBlocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette unifiedBiomes = new CanonicalPalette("minecraft:plains");
        VoxelMipDownsampler.VoxelVolume volume1x =
                VoxelGreedyMesher.buildTileVolume(tileChunks, unifiedBlocks, unifiedBiomes);
        assertNotNull(volume1x);

        ByteBuffer vOut = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder());
        ByteBuffer iOut = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder());
        ColorResolver resolver = (blk, bio, flags, top) -> 0x7F7F7F;

        VoxelGreedyMesher.MeshResult res = VoxelGreedyMesher.buildTileMesh(
                volume1x, unifiedBlocks, unifiedBiomes, resolver, -64, 1, vOut, iOut);

        assertFalse(res.overflowed());
        assertEquals(16, VoxelGreedyMesher.QUAD_STRIDE_BYTES);
        assertEquals(6, res.quadCount(), "16x16x16 uniform cube must greedy-merge to 6 quads");
        assertEquals(24, res.vertexCount(), "16x16x16 uniform cube must greedy-merge to 6 quads = 24 vertices");
        assertEquals(36, res.indexCount(), "6 quads = 36 indices");
        assertEquals(36, res.opaqueIndexCount());
        assertEquals(6 * VoxelGreedyMesher.QUAD_STRIDE_BYTES, vOut.position(), "6 quads must occupy exactly 96 bytes (16B/quad)");
        assertArrayEquals(new int[]{1, 1, 1, 1, 1, 1}, res.opaqueDirQuads(),
                "Each of the 6 directional buckets (+Y,+Z,+X,-Z,-X,-Y) must contain exactly 1 quad");
        assertArrayEquals(new int[]{0, 0, 0, 0, 0}, res.waterDirQuads());
    }

    @Test
    void isotropic3dDownsamplerPreservesFloatingIslandStrataFoliageAndAirGap() {
        CanonicalPalette blocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette biomes = new CanonicalPalette("minecraft:taiga");
        int stone = blocks.getOrRegister("minecraft:stone");
        int log = blocks.getOrRegister("minecraft:spruce_log");
        int leaves = blocks.getOrRegister("minecraft:spruce_leaves");
        int snow = blocks.getOrRegister("minecraft:snow_block");
        int taiga = biomes.getOrRegister("minecraft:taiga");

        int size = 16; // 16x16x16 volume for unit MIP verification
        int[] vox = new int[size * size * size];
        // Island slab at y=8..9 (stone at y=8, snow/leaves/log at y=9..13), empty air at y=0..7 underneath!
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                vox[(8 * size + z) * size + x] = VoxelSection.pack(stone, taiga, 4, 0, false, false, false);
                vox[(9 * size + z) * size + x] = VoxelSection.pack(stone, taiga, 4, 0, false, false, false);
            }
        }
        // Spruce tree & snow on top of island (x=0..3, z=0..3, y=10..13)
        for (int y = 10; y <= 11; y++) {
            for (int z = 0; z < 2; z++) {
                for (int x = 0; x < 2; x++) {
                    vox[(y * size + z) * size + x] = VoxelSection.pack(log, taiga, 8, 0, false, false, true);
                }
            }
        }
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                vox[(12 * size + z) * size + x] = VoxelSection.pack(leaves, taiga, 12, 0, false, false, true);
                vox[(13 * size + z) * size + x] = VoxelSection.pack(snow, taiga, 15, 0, false, true, true);
            }
        }

        VoxelMipDownsampler.VoxelVolume vol1x = new VoxelMipDownsampler.VoxelVolume(size, size, size, 0, 1, vox);
        VoxelMipDownsampler.VoxelVolume vol2x = VoxelMipDownsampler.downsample(vol1x, 2);

        // Air underneath island at y=0..3 (MIP2 y=0..3) MUST remain AIR (no stalactite column merging)
        for (int py = 0; py < 4; py++) {
            assertTrue(VoxelSection.isAir(vol2x.get(0, py, 0)), "Expected empty air beneath floating island at py=" + py);
        }
        // MIP2 y=4 covers world y=8..9 (stone)
        assertEquals(stone, VoxelSection.blockId(vol2x.get(0, 4, 0)));
        // MIP2 y=5 covers world y=10..11 (spruce log)
        assertEquals(log, VoxelSection.blockId(vol2x.get(0, 5, 0)));
        // MIP2 y=6 covers world y=12..13 -> sky-exposed upper snow must beat lower leaves!
        assertEquals(snow, VoxelSection.blockId(vol2x.get(0, 6, 0)));

        // Even at stride=4, island underside y=0..1 remains air and terrain exists above y=2..3
        VoxelMipDownsampler.VoxelVolume vol4x = VoxelMipDownsampler.downsample(vol1x, 4);
        assertTrue(VoxelSection.isAir(vol4x.get(0, 0, 0)));
        assertTrue(VoxelSection.isAir(vol4x.get(0, 1, 0)));
        assertTrue(VoxelSection.isOpaque(vol4x.get(0, 2, 0)));
        assertEquals(snow, VoxelSection.blockId(vol4x.get(0, 3, 0)));
    }

    @Test
    void computesSmooth3dAoAndSplitsTwoPassWaterWithDepth() {
        CanonicalPalette blocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette biomes = new CanonicalPalette("minecraft:ocean");
        int stone = blocks.getOrRegister("minecraft:stone");
        int water = blocks.getOrRegister("minecraft:water");
        int ocean = biomes.getOrRegister("minecraft:ocean");

        // Build 64x16x64 volume (stride 1): stone floor at y=0, step block at (1,1,1) for AO, and water pool at (10..11, 1..5, 10..11)
        int sx = 64, sy = 16, sz = 64;
        int[] voxels = new int[sx * sy * sz];
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                voxels[(0 * sz + z) * sx + x] = VoxelSection.pack(stone, ocean, 15, 0, false, true);
            }
        }
        // Raised stone neighbor at (1,1,1) creating corner AO on top faces of (0,0,0), (1,0,0), (0,0,1)
        voxels[(1 * sz + 1) * sx + 1] = VoxelSection.pack(stone, ocean, 15, 0, false, true);

        // Submerged stone seafloor at (10,0,10) and 4 blocks of water above y=1..4
        voxels[(0 * sz + 10) * sx + 10] = VoxelSection.pack(stone, ocean, 8, 0, false, false);
        for (int y = 1; y <= 4; y++) {
            voxels[(y * sz + 10) * sx + 10] = VoxelSection.pack(water, ocean, 15, 0, true, y == 4);
        }

        VoxelMipDownsampler.VoxelVolume vol = new VoxelMipDownsampler.VoxelVolume(sx, sy, sz, 0, 1, voxels);
        ByteBuffer vOut = ByteBuffer.allocateDirect(512 * 1024).order(ByteOrder.nativeOrder());
        ByteBuffer iOut = ByteBuffer.allocateDirect(512 * 1024).order(ByteOrder.nativeOrder());
        ColorResolver resolver = (blk, bio, flags, top) -> 0x4080C0;

        VoxelGreedyMesher.MeshResult res = VoxelGreedyMesher.buildTileMesh(
                vol, blocks, biomes, resolver, 0, 1, vOut, iOut);

        assertFalse(res.overflowed());
        assertTrue(res.opaqueIndexCount() > 0);
        assertTrue(res.indexCount() > res.opaqueIndexCount(), "Water quads must be emitted after opaqueIndexCount");

        vOut.flip();
        boolean sawOccludedVertex = false;
        boolean sawWaterDepth4 = false;
        boolean sawWaterSubBlockDrop = false;
        int quadCount = res.quadCount();
        for (int q = 0; q < quadCount; q++) {
            vOut.position(q * VoxelGreedyMesher.QUAD_STRIDE_BYTES);
            vOut.getInt(); // word0: pos/normal/flip
            int word1 = vOut.getInt(); // word1: rgb24 | ao4
            int flags = vOut.getInt(); // word2: tex/sec/extra5/lights/water/grass/foliage
            int word3 = vOut.getInt(); // word3: spanU | spanV | waterDropSub
            boolean isWater = (flags & (1 << 29)) != 0;
            int ao4 = (word1 >>> 24) & 0xFF;
            if (!isWater && ao4 != 0) {
                sawOccludedVertex = true;
            }
            if (isWater) {
                int waterDepth = (flags >>> 16) & 0x1F;
                if (waterDepth == 4) {
                    sawWaterDepth4 = true;
                }
                int subDrop = (word3 >>> 15) & 0xF;
                if (subDrop == VoxelGreedyMesher.WATER_SUBBLOCK_DROP_16THS) {
                    sawWaterSubBlockDrop = true;
                }
            }
        }
        assertTrue(sawOccludedVertex, "3D Smooth AO must pack non-zero occluder bits adjacent to raised stone block");
        assertTrue(sawWaterDepth4, "Top water face must encode 4-block water depth");
        assertTrue(sawWaterSubBlockDrop, "Water top face must encode exact 2/16 (14/16 height) sub-block surface drop");
    }

    @Test
    void enforcesLodBlockQualityStrideAndHysteresisBands() {
        // LOW: (20, 64, 160, 320), HIGH: (64, 176, 352, 512), ULTRA: (96, 256, 512, 512)
        assertEquals(1, VoxelGreedyMesher.selectStride(0, 0, LodBlockQuality.LOW));
        assertEquals(2, VoxelGreedyMesher.selectStride(24, 0, LodBlockQuality.LOW));
        assertEquals(1, VoxelGreedyMesher.selectStride(0, 0, LodBlockQuality.HIGH));
        assertEquals(1, VoxelGreedyMesher.selectStride(63, 0, LodBlockQuality.HIGH));
        // Hysteresis keeps stride 1 until 64 + 4 = 68
        assertEquals(1, VoxelGreedyMesher.selectStride(66, 1, LodBlockQuality.HIGH));
        assertEquals(2, VoxelGreedyMesher.selectStride(68, 1, LodBlockQuality.HIGH));
        assertEquals(2, VoxelGreedyMesher.selectStride(62, 2, LodBlockQuality.HIGH));
        assertEquals(1, VoxelGreedyMesher.selectStride(59, 2, LodBlockQuality.HIGH));
        assertEquals(8, VoxelGreedyMesher.selectStride(400, 0, LodBlockQuality.HIGH));
        assertEquals(8, VoxelGreedyMesher.selectStride(511, 0, LodBlockQuality.HIGH));
        assertEquals(16, VoxelGreedyMesher.selectStride(520, 0, LodBlockQuality.HIGH));
        assertEquals(4, VoxelGreedyMesher.selectStride(511, 0, LodBlockQuality.ULTRA));
        // Screen-space scale (e.g. 1440p / zoom sseScale = 1.5) extends stride=1 proportionally!
        assertEquals(1, LodBlockQuality.HIGH.selectStride(90, 0, 1.5f));
    }

    @Test
    void realistic4x4TerrainTileMeshesUnderBudgetInLod0() {
        CanonicalPalette blocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette biomes = new CanonicalPalette("minecraft:forest");
        int stone = blocks.getOrRegister("minecraft:stone");
        int grass = blocks.getOrRegister("minecraft:grass_block");
        int leaves = blocks.getOrRegister("minecraft:oak_leaves");
        int forest = biomes.getOrRegister("minecraft:forest");

        int sx = 64, sy = 96, sz = 64;
        int[] voxels = new int[sx * sy * sz];
        for (int z = 0; z < sz; z++) {
            for (int x = 0; x < sx; x++) {
                int h = 48 + (int) Math.round(12.0 * Math.sin(x * 0.14) * Math.cos(z * 0.14));
                for (int y = 0; y < h; y++) {
                    int blk = (y == h - 1) ? grass : stone;
                    voxels[(y * sz + z) * sx + x] = VoxelSection.pack(blk, forest, y == h - 1 ? 15 : 0, 0, false, y == h - 1);
                }
                if ((x % 7 == 0) && (z % 7 == 0)) {
                    for (int dy = 0; dy < 3; dy++) {
                        int ly = h + dy;
                        voxels[(ly * sz + z) * sx + x] = VoxelSection.pack(leaves, forest, 15, 0, false, dy == 2, true);
                    }
                }
            }
        }

        VoxelMipDownsampler.VoxelVolume volume1x = new VoxelMipDownsampler.VoxelVolume(sx, sy, sz, -64, 1, voxels);
        ByteBuffer vOut = ByteBuffer.allocateDirect(4 * 1024 * 1024).order(ByteOrder.nativeOrder());
        ByteBuffer iOut = ByteBuffer.allocateDirect(1536 * 1024).order(ByteOrder.nativeOrder());
        ColorResolver resolver = (blk, bio, flags, top) -> 0x60A040;

        // Warmup so HotSpot C2 compiles the 6-face binary greedy loops cleanly
        for (int i = 0; i < 3; i++) {
            vOut.clear();
            iOut.clear();
            VoxelGreedyMesher.buildTileMesh(volume1x, blocks, biomes, resolver, -64, 1, vOut, iOut);
        }
        vOut.clear();
        iOut.clear();
        long startNs = System.nanoTime();
        VoxelGreedyMesher.MeshResult res = VoxelGreedyMesher.buildTileMesh(
                volume1x, blocks, biomes, resolver, -64, 1, vOut, iOut);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        assertFalse(res.overflowed(), "Realistic LOD0 tile must fit 4MB vertex / 1.5MB index buffers");
        assertTrue(res.indexCount() > 0);
        assertTrue(elapsedMs < 150L, "LOD0 greedy mesh build took " + elapsedMs + " ms");
    }

    @Test
    void tileBorderMasksCullInterTileBoundaryWallsAcrossAllFourSides() {
        CanonicalPalette blocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette biomes = new CanonicalPalette("minecraft:plains");
        int stone = blocks.getOrRegister("minecraft:stone");
        int plains = biomes.getOrRegister("minecraft:plains");
        int solidVoxel = VoxelSection.pack(stone, plains, 15, 0, false, true);

        // Fill all 16 interior chunks of 4x4 tile (0,0) with uniform stone at section y=0 (worldY = 0..15)
        VoxelChunkSnapshot[] interior = new VoxelChunkSnapshot[16];
        for (int i = 0; i < 16; i++) {
            VoxelSection[] secs = new VoxelSection[8];
            for (int s = 0; s < 8; s++) {
                secs[s] = (s == 4) ? VoxelSection.ofUniform(solidVoxel) : VoxelSection.EMPTY;
            }
            interior[i] = new VoxelChunkSnapshot(i & 3, i >>> 2, -4, 8, blocks, biomes, secs);
        }

        CanonicalPalette unifiedBlocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette unifiedBiomes = new CanonicalPalette("minecraft:plains");
        VoxelMipDownsampler.VoxelVolume volume1x =
                VoxelGreedyMesher.buildTileVolume(interior, unifiedBlocks, unifiedBiomes);
        assertNotNull(volume1x);

        ByteBuffer vOut = ByteBuffer.allocateDirect(256 * 1024).order(ByteOrder.nativeOrder());
        ByteBuffer iOut = ByteBuffer.allocateDirect(256 * 1024).order(ByteOrder.nativeOrder());
        ColorResolver resolver = (blk, bio, flags, top) -> 0x7F7F7F;

        // Without neighbor borders: entire 64x16x64 slab emits 6 faces * 16 chunks = 96 quads (384 vertices)
        VoxelGreedyMesher.MeshResult unculled = VoxelGreedyMesher.buildTileMesh(
                volume1x, unifiedBlocks, unifiedBiomes, resolver, -64, 1, null, vOut, iOut);

        // With solid neighbor strips on all 4 edges: +X/-X/+Z/-Z tile-boundary walls are culled cleanly
        VoxelChunkSnapshot[] solidEdge = new VoxelChunkSnapshot[]{interior[0], interior[0], interior[0], interior[0]};
        VoxelGreedyMesher.TileBorderMasks borderMasks = VoxelGreedyMesher.buildBorderMasks(
                solidEdge, solidEdge, solidEdge, solidEdge,
                volume1x.minWorldY(), volume1x.sizeY(), 1);

        vOut.clear();
        iOut.clear();
        VoxelGreedyMesher.MeshResult culled = VoxelGreedyMesher.buildTileMesh(
                volume1x, unifiedBlocks, unifiedBiomes, resolver, -64, 1, borderMasks, vOut, iOut);

        assertFalse(culled.overflowed());
        assertTrue(culled.indexCount() < unculled.indexCount(),
                "Border masks must cull exterior tile-seam faces (" + culled.indexCount() + " < " + unculled.indexCount() + ")");
        // Only +Y and -Y chunk quads remain: 16 chunks * 2 faces = 32 quads = 128 vertices
        assertEquals(128, culled.vertexCount());
        assertEquals(0, culled.minWorldY());
        assertEquals(16, culled.maxWorldY());
    }

    @Test
    void oceanTileBorderMasksCullUnderwaterSeamWallsAndGreedyMergeExposedWaterSides() {
        CanonicalPalette blocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette biomes = new CanonicalPalette("minecraft:ocean");
        int water = blocks.getOrRegister("minecraft:water");
        int ocean = biomes.getOrRegister("minecraft:ocean");
        int waterVoxel = VoxelSection.pack(water, ocean, 15, 0, true, true);

        // Fill all 16 chunks of a 4x4 ocean tile with uniform water at section y=0 (worldY = 0..15)
        VoxelChunkSnapshot[] interior = new VoxelChunkSnapshot[16];
        for (int i = 0; i < 16; i++) {
            VoxelSection[] secs = new VoxelSection[8];
            for (int s = 0; s < 8; s++) {
                secs[s] = (s == 4) ? VoxelSection.ofUniform(waterVoxel) : VoxelSection.EMPTY;
            }
            interior[i] = new VoxelChunkSnapshot(i & 3, i >>> 2, -4, 8, blocks, biomes, secs);
        }

        CanonicalPalette unifiedBlocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette unifiedBiomes = new CanonicalPalette("minecraft:plains");
        VoxelMipDownsampler.VoxelVolume volume1x =
                VoxelGreedyMesher.buildTileVolume(interior, unifiedBlocks, unifiedBiomes);
        assertNotNull(volume1x);

        ByteBuffer vOut = ByteBuffer.allocateDirect(512 * 1024).order(ByteOrder.nativeOrder());
        ByteBuffer iOut = ByteBuffer.allocateDirect(512 * 1024).order(ByteOrder.nativeOrder());
        ColorResolver resolver = (blk, bio, flags, top) -> 0x3F76E4;

        // Without neighbor water borders: top (16 chunk quads) + greedy-merged 4 sides (16 chunk quads) = 32 quads = 128 verts!
        VoxelGreedyMesher.MeshResult unculled = VoxelGreedyMesher.buildTileMesh(
                volume1x, unifiedBlocks, unifiedBiomes, resolver, -64, 1, null, vOut, iOut);
        assertFalse(unculled.overflowed());
        assertEquals(0, unculled.opaqueIndexCount());
        assertEquals(128, unculled.vertexCount(),
                "Exposed vertical water edges must greedy-merge to 16 side quads + 16 top quads = 128 vertices");

        // With neighboring ocean water strips on all 4 sides: ALL underwater seam walls must be culled!
        VoxelChunkSnapshot[] waterEdge = new VoxelChunkSnapshot[]{interior[0], interior[0], interior[0], interior[0]};
        VoxelGreedyMesher.TileBorderMasks borderMasks = VoxelGreedyMesher.buildBorderMasks(
                waterEdge, waterEdge, waterEdge, waterEdge,
                volume1x.minWorldY(), volume1x.sizeY(), 1);

        vOut.clear();
        iOut.clear();
        VoxelGreedyMesher.MeshResult culled = VoxelGreedyMesher.buildTileMesh(
                volume1x, unifiedBlocks, unifiedBiomes, resolver, -64, 1, borderMasks, vOut, iOut);
        assertFalse(culled.overflowed());
        assertEquals(0, culled.opaqueIndexCount());
        // Only the 16 top (+Y) water chunk quads remain = 64 vertices!
        assertEquals(64, culled.vertexCount(), "Adjacent ocean border masks must cull all underwater vertical seam walls");
        assertEquals(16, culled.minWorldY());
        assertEquals(16, culled.maxWorldY());
    }

    @Test
    void coarseStrideOceanSnapsToExactSeaLevel63WithZeroSeamWallsAndOpaqueRequiresFullCoverage() {
        CanonicalPalette blocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette biomes = new CanonicalPalette("minecraft:ocean");
        int water = blocks.getOrRegister("minecraft:water");
        int stone = blocks.getOrRegister("minecraft:stone");
        int ocean = biomes.getOrRegister("minecraft:ocean");
        int waterVoxel = VoxelSection.pack(water, ocean, 15, 0, true, true);
        int stoneVoxel = VoxelSection.pack(stone, ocean, 15, 0, false, true);

        // Build Overworld-style section y=3 (worldY = 48..63) where water fills y=48..62 and y=63 is AIR!
        int[] oceanArr = new int[VoxelSection.VOLUME];
        for (int ly = 0; ly <= 14; ly++) {
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    oceanArr[VoxelSection.index(lx, ly, lz)] = waterVoxel;
                }
            }
        }
        VoxelSection oceanSec = VoxelSection.of(oceanArr);
        VoxelChunkSnapshot[] oceanChunks = new VoxelChunkSnapshot[16];
        for (int i = 0; i < 16; i++) {
            VoxelSection[] secs = new VoxelSection[8];
            for (int s = 0; s < 8; s++) {
                secs[s] = (s == 7) ? oceanSec : VoxelSection.EMPTY; // minSectionY=-4 -> s=7 is secY=3 (worldY 48..63)
            }
            oceanChunks[i] = new VoxelChunkSnapshot(i & 3, i >>> 2, -4, 8, blocks, biomes, secs);
        }

        CanonicalPalette uBlocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette uBiomes = new CanonicalPalette("minecraft:plains");
        VoxelMipDownsampler.VoxelVolume vol1x = VoxelGreedyMesher.buildTileVolume(oceanChunks, uBlocks, uBiomes);
        assertNotNull(vol1x);

        VoxelChunkSnapshot[] edge = new VoxelChunkSnapshot[]{oceanChunks[0], oceanChunks[0], oceanChunks[0], oceanChunks[0]};
        ByteBuffer vOut = ByteBuffer.allocateDirect(512 * 1024).order(ByteOrder.nativeOrder());
        ByteBuffer iOut = ByteBuffer.allocateDirect(512 * 1024).order(ByteOrder.nativeOrder());
        ColorResolver resolver = (blk, bio, flags, top) -> 0x3F76E4;

        for (int stride : new int[]{1, 2, 4}) {
            vOut.clear();
            iOut.clear();
            VoxelGreedyMesher.TileBorderMasks masks = VoxelGreedyMesher.buildBorderMasks(
                    edge, edge, edge, edge, vol1x.minWorldY(), vol1x.sizeY() / stride, stride);
            VoxelGreedyMesher.MeshResult res = VoxelGreedyMesher.buildTileMesh(
                    vol1x, uBlocks, uBiomes, resolver, -64, stride, masks, vOut, iOut);
            assertFalse(res.overflowed());
            assertEquals(63, res.minWorldY(), "Stride " + stride + " ocean surface must sit flush at Y=63 (not Y=64)");
            assertEquals(63, res.maxWorldY(), "Stride " + stride + " ocean surface must sit flush at Y=63 (not Y=64)");
            assertEquals(64, res.vertexCount(), "Stride " + stride + " bordered ocean must emit only 16 top quads (zero seam walls)");
        }

        // Verify opaque border mask at stride=2 does NOT cull when neighbor only covers bottom half (y=62 stone, y=63 air)
        int[] halfHeightArr = new int[VoxelSection.VOLUME];
        for (int ly = 0; ly <= 14; ly++) {
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    halfHeightArr[VoxelSection.index(lx, ly, lz)] = stoneVoxel;
                }
            }
        }
        VoxelSection halfSec = VoxelSection.of(halfHeightArr);
        VoxelSection[] secs = new VoxelSection[8];
        for (int s = 0; s < 8; s++) {
            secs[s] = (s == 7) ? halfSec : VoxelSection.EMPTY;
        }
        VoxelChunkSnapshot halfChunk = new VoxelChunkSnapshot(0, 0, -4, 8, blocks, biomes, secs);
        VoxelChunkSnapshot[] halfEdge = new VoxelChunkSnapshot[]{halfChunk, halfChunk, halfChunk, halfChunk};
        VoxelGreedyMesher.TileBorderMasks halfMasks = VoxelGreedyMesher.buildBorderMasks(
                halfEdge, halfEdge, halfEdge, halfEdge, 48, 8, 2);
        // by=7 covers worldY=62..63 (only 50% opaque) -> must NOT set opaque cull bit!
        assertEquals(0L, halfMasks.posZ()[7], "50%-covered stride=2 cell must NOT cull opaque wall (prevents X-ray slits)");
        // by=6 covers worldY=60..61 (100% opaque) -> MUST set opaque cull bit!
        assertNotEquals(0L, halfMasks.posZ()[6], "100%-covered stride=2 cell must still cull opaque wall");
    }

    @Test
    void bitPackedVoxelSectionCompressesAllTiersLosslessly() {
        int[] uniqueCounts = {1, 2, 4, 12, 80, 300};
        int[] expectedBits = {0, 1, 2, 4, 8, 32};
        for (int t = 0; t < uniqueCounts.length; t++) {
            int unique = uniqueCounts[t];
            int[] raw = new int[VoxelSection.VOLUME];
            for (int i = 0; i < VoxelSection.VOLUME; i++) {
                int id = (i % unique) + 1;
                raw[i] = VoxelSection.pack(id, 0, 15, 0, false, true);
            }
            VoxelSection sec = VoxelSection.of(raw);
            assertEquals(expectedBits[t], sec.bitsPerEntry(), "Unexpected bitsPerEntry for unique=" + unique);
            if (unique <= 16 && unique > 1) {
                assertTrue(sec.estimatedStorageBytes() <= 2200,
                        "Paletted section with " + unique + " unique values must use <= ~2 KB, got " + sec.estimatedStorageBytes());
            }
            for (int i = 0; i < VoxelSection.VOLUME; i++) {
                assertEquals(raw[i], sec.getByIndex(i), "Mismatch at idx=" + i + " for unique=" + unique);
            }
            int[] unpacked = new int[VoxelSection.VOLUME];
            sec.unpackInto(unpacked);
            assertArrayEquals(raw, unpacked);
            assertEquals(sec, VoxelSection.of(unpacked));
            assertEquals(sec.hashCode(), VoxelSection.of(unpacked).hashCode());
        }
    }

    @Test
    void directPerSectionCoarseBuilderMatchesFull1xDownsampleAndSupportsNullIndexOut() {
        CanonicalPalette blocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette biomes = new CanonicalPalette("minecraft:ocean");
        int stone = blocks.getOrRegister("minecraft:stone");
        int grass = blocks.getOrRegister("minecraft:grass_block");
        int water = blocks.getOrRegister("minecraft:water");
        int ocean = biomes.getOrRegister("minecraft:ocean");

        // Build mixed ocean + island 4x4 tile across section y=2..4 (worldY 32..79)
        VoxelChunkSnapshot[] chunks = new VoxelChunkSnapshot[16];
        for (int i = 0; i < 16; i++) {
            int lcx = i & 3;
            int lcz = i >>> 2;
            VoxelSection[] secs = new VoxelSection[8];
            for (int s = 0; s < 8; s++) secs[s] = VoxelSection.EMPTY;
            secs[6] = VoxelSection.ofUniform(VoxelSection.pack(stone, ocean, 4, 0, false, false)); // secY=2 (32..47)
            int[] s7 = new int[VoxelSection.VOLUME]; // secY=3 (48..63)
            for (int ly = 0; ly < 16; ly++) {
                for (int lz = 0; lz < 16; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        boolean island = (lcx == 1 && lcz == 1);
                        if (island) {
                            int blk = (ly == 15) ? grass : stone;
                            s7[VoxelSection.index(lx, ly, lz)] = VoxelSection.pack(blk, ocean, ly == 15 ? 15 : 4, 0, false, ly == 15);
                        } else if (ly <= 14) { // Overworld ocean up to worldY=62 (surface Y=63)
                            s7[VoxelSection.index(lx, ly, lz)] = VoxelSection.pack(water, ocean, 15, 0, true, ly == 14);
                        }
                    }
                }
            }
            secs[7] = VoxelSection.of(s7);
            chunks[i] = new VoxelChunkSnapshot(lcx, lcz, -4, 8, blocks, biomes, secs);
        }

        ColorResolver resolver = (blk, bio, flags, top) -> 0x4080C0;
        ByteBuffer vRef = ByteBuffer.allocateDirect(512 * 1024).order(ByteOrder.nativeOrder());
        ByteBuffer iRef = ByteBuffer.allocateDirect(512 * 1024).order(ByteOrder.nativeOrder());
        ByteBuffer vFast = ByteBuffer.allocateDirect(512 * 1024).order(ByteOrder.nativeOrder());

        for (int stride : new int[]{2, 4, 8, 16}) {
            CanonicalPalette refBlocks = new CanonicalPalette("minecraft:air");
            CanonicalPalette refBiomes = new CanonicalPalette("minecraft:plains");
            VoxelMipDownsampler.VoxelVolume vol1x = VoxelGreedyMesher.buildTileVolume(chunks, refBlocks, refBiomes);
            VoxelMipDownsampler.VoxelVolume expectedGrid = VoxelMipDownsampler.downsample(vol1x, stride);

            CanonicalPalette fastBlocks = new CanonicalPalette("minecraft:air");
            CanonicalPalette fastBiomes = new CanonicalPalette("minecraft:plains");
            VoxelMipDownsampler.VolumeWithWaterDrops direct =
                    VoxelGreedyMesher.buildCoarseTileVolume(chunks, fastBlocks, fastBiomes, stride);
            assertNotNull(direct);
            assertArrayEquals(expectedGrid.voxels(), direct.volume().voxels(),
                    "Per-section coarse MIP voxels must match full 1x downsample bit-for-bit at stride=" + stride);

            vRef.clear();
            iRef.clear();
            vFast.clear();
            VoxelGreedyMesher.MeshResult resRef = VoxelGreedyMesher.buildTileMesh(
                    vol1x, refBlocks, refBiomes, resolver, -64, stride, null, vRef, iRef);
            VoxelGreedyMesher.MeshResult resFast = VoxelGreedyMesher.buildTileMeshFromGrid(
                    direct.volume(), direct.waterTopDrops(), fastBlocks, fastBiomes, resolver, -64, null, vFast, null);

            assertEquals(resRef.vertexCount(), resFast.vertexCount(), "Vertex count mismatch at stride=" + stride);
            assertEquals(resRef.indexCount(), resFast.indexCount(), "Index count mismatch at stride=" + stride);
            assertEquals(resRef.opaqueIndexCount(), resFast.opaqueIndexCount(), "Opaque index count mismatch at stride=" + stride);
            assertEquals(resRef.minWorldY(), resFast.minWorldY(), "minWorldY mismatch at stride=" + stride);
            assertEquals(resRef.maxWorldY(), resFast.maxWorldY(), "maxWorldY mismatch at stride=" + stride);
            assertArrayEquals(resRef.opaqueDirQuads(), resFast.opaqueDirQuads(), "opaqueDirQuads mismatch at stride=" + stride);
            assertArrayEquals(resRef.waterDirQuads(), resFast.waterDirQuads(), "waterDirQuads mismatch at stride=" + stride);
        }
    }

    @Test
    void directionalBucketsAndCrossChunkMergingCollapseDistantTileToSingleQuadPerFace() {
        CanonicalPalette blocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette biomes = new CanonicalPalette("minecraft:ocean");
        int stone = blocks.getOrRegister("minecraft:stone");
        int water = blocks.getOrRegister("minecraft:water");
        int ocean = biomes.getOrRegister("minecraft:ocean");
        int stoneVoxel = VoxelSection.pack(stone, ocean, 4, 0, false, false);
        int waterVoxel = VoxelSection.pack(water, ocean, 15, 0, true, true);

        // Uniform 4x4 ocean tile: stone slab at secY=2 (32..47) + ocean water at secY=3 (48..62, Y=63 air)
        int[] oceanArr = new int[VoxelSection.VOLUME];
        for (int ly = 0; ly <= 14; ly++) {
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    oceanArr[VoxelSection.index(lx, ly, lz)] = waterVoxel;
                }
            }
        }
        VoxelSection oceanSec = VoxelSection.of(oceanArr);
        VoxelSection stoneSec = VoxelSection.ofUniform(stoneVoxel);

        VoxelChunkSnapshot[] chunks = new VoxelChunkSnapshot[16];
        for (int i = 0; i < 16; i++) {
            VoxelSection[] secs = new VoxelSection[8];
            for (int s = 0; s < 8; s++) secs[s] = VoxelSection.EMPTY;
            secs[6] = stoneSec;
            secs[7] = oceanSec;
            chunks[i] = new VoxelChunkSnapshot(i & 3, i >>> 2, -4, 8, blocks, biomes, secs);
        }

        CanonicalPalette uBlocks = new CanonicalPalette("minecraft:air");
        CanonicalPalette uBiomes = new CanonicalPalette("minecraft:plains");
        VoxelMipDownsampler.VolumeWithWaterDrops coarse =
                VoxelGreedyMesher.buildCoarseTileVolume(chunks, uBlocks, uBiomes, 4);
        assertNotNull(coarse);

        VoxelChunkSnapshot[] edge = new VoxelChunkSnapshot[]{chunks[0], chunks[0], chunks[0], chunks[0]};
        VoxelGreedyMesher.TileBorderMasks masks = VoxelGreedyMesher.buildBorderMasks(
                edge, edge, edge, edge, coarse.volume().minWorldY(), coarse.volume().sizeY(), 4);

        ColorResolver resolver = (blk, bio, flags, top) -> 0x4080C0;
        ByteBuffer vPerChunk = ByteBuffer.allocateDirect(128 * 1024).order(ByteOrder.nativeOrder());
        ByteBuffer vMerged = ByteBuffer.allocateDirect(128 * 1024).order(ByteOrder.nativeOrder());

        VoxelGreedyMesher.MeshResult perChunk = VoxelGreedyMesher.buildTileMeshFromGrid(
                coarse.volume(), coarse.waterTopDrops(), uBlocks, uBiomes, resolver, -64, masks, false, vPerChunk, null);
        VoxelGreedyMesher.MeshResult crossMerged = VoxelGreedyMesher.buildTileMeshFromGrid(
                coarse.volume(), coarse.waterTopDrops(), uBlocks, uBiomes, resolver, -64, masks, true, vMerged, null);

        assertFalse(perChunk.overflowed());
        assertFalse(crossMerged.overflowed());
        // Per-chunk mode: 16 +Y stone, 16 -Y stone, 16 +Y water (all vertical seams culled)
        assertArrayEquals(new int[]{16, 0, 0, 0, 0, 16}, perChunk.opaqueDirQuads());
        assertArrayEquals(new int[]{16, 0, 0, 0, 0}, perChunk.waterDirQuads());
        assertEquals(192, perChunk.vertexCount());

        // Cross-chunk mode: 1 +Y stone, 1 -Y stone, 1 +Y water = 3 quads (48 bytes total, 16x triangle reduction!)
        assertArrayEquals(new int[]{1, 0, 0, 0, 0, 1}, crossMerged.opaqueDirQuads());
        assertArrayEquals(new int[]{1, 0, 0, 0, 0}, crossMerged.waterDirQuads());
        assertEquals(3, crossMerged.quadCount());
        assertEquals(12, crossMerged.vertexCount());
        assertEquals(18, crossMerged.indexCount());
        assertEquals(12, crossMerged.opaqueIndexCount());
        assertEquals(32, crossMerged.minWorldY());
        assertEquals(63, crossMerged.maxWorldY());
        assertEquals(44, crossMerged.solidHorizonY(), "Airtight stone seafloor (y=32..47 at stride=4) must expose solidHorizonY=44");

        // Verify 16-byte uvec4 quad bit-packing of the merged 64x64 water top quad (quad index 2) at exact Y=63
        vMerged.flip();
        assertEquals(3 * VoxelGreedyMesher.QUAD_STRIDE_BYTES, vMerged.remaining());
        vMerged.position(2 * VoxelGreedyMesher.QUAD_STRIDE_BYTES);
        int w0 = vMerged.getInt();
        vMerged.getInt(); // word1: rgb24 | ao4
        int w2 = vMerged.getInt();
        int w3 = vMerged.getInt();
        int px = w0 & 0x7F;
        int pz = (w0 >>> 7) & 0x7F;
        int wy = ((w0 >>> 14) & 0x3FF) + (-64);
        int norm = (w0 >>> 28) & 0x7;
        int spanU = (w3 & 0x7F) + 1;
        int spanV = ((w3 >>> 7) & 0xFF) + 1;
        int waterDrop = (w3 >>> 15) & 0xF;
        assertEquals(0, px);
        assertEquals(0, pz);
        assertEquals(63, wy, "Merged ocean surface quad must decode to exact Y=63");
        assertEquals(VoxelGreedyMesher.NORMAL_POS_Y, norm);
        assertNotEquals(0, w2 & (1 << 29), "Water quad must set bit 29 isWater");
        assertEquals(64, spanU, "Cross-chunk merged water quad must span full 64-block tile X width");
        assertEquals(64, spanV, "Cross-chunk merged water quad must span full 64-block tile Z width");
        assertEquals(VoxelGreedyMesher.WATER_SUBBLOCK_DROP_16THS, waterDrop);
    }

    @Test
    void linearSpaceMipmapPreservesGammaCorrectBrightnessAndCliffSlopesExposeRock() {
        // 2x2 black-and-white checkerboard: naive sRGB average is 128, gamma-correct linear average is ~186!
        byte[] checker2x2 = {
                (byte) 255, (byte) 255, (byte) 255, (byte) 255,
                0, 0, 0, (byte) 255,
                0, 0, 0, (byte) 255,
                (byte) 255, (byte) 255, (byte) 255, (byte) 255
        };
        byte[] mip1 = BlockTextureArray.downsampleMipLevelLinear(checker2x2, 2, 1);
        assertEquals(4, mip1.length);
        int r = mip1[0] & 0xFF;
        assertTrue(r >= 180 && r <= 192, "Linear-light 50% checkerboard mip must be ~186 sRGB (not dark 128), got " + r);
        assertEquals(255, mip1[3] & 0xFF);

        // Verify steep mountain cliffs expose stone/sandstone while flat ground stays grass/sand
        assertEquals("minecraft:grass_block",
                NoiseColumnLodGenerator.classifySurface("minecraft:plains", 90, 63, false, 0.3f).topBlock());
        assertEquals("minecraft:stone",
                NoiseColumnLodGenerator.classifySurface("minecraft:plains", 90, 63, false, 2.0f).topBlock());
        assertEquals("minecraft:sandstone",
                NoiseColumnLodGenerator.classifySurface("minecraft:desert", 90, 63, false, 2.0f).topBlock());
        assertEquals("minecraft:snow_block",
                NoiseColumnLodGenerator.classifySurface("minecraft:windswept_hills", 145, 63, false, 0.4f).topBlock());
    }

    @Test
    void waterUnderOpaqueOverhangStillMeshesAndDropsSubBlockCleanly() {
        CanonicalPalette blocks = CanonicalPalette.forBlocks("minecraft:air");
        CanonicalPalette biomes = CanonicalPalette.forBiomes("minecraft:plains");
        int stone = blocks.getOrRegister("minecraft:stone");
        int water = blocks.getOrRegister("minecraft:water");
        int plains = biomes.getOrRegister("minecraft:plains");

        // Build a 16x16x16 section: stone roof at y=10..15 covering the ENTIRE chunk, air at y=5..9,
        // and a cave water pool at y=2..4 (isSkyExposed = false because of the stone roof!)
        int[] arr = new int[VoxelSection.VOLUME];
        int stoneVox = VoxelSection.pack(stone, plains, 15, 0, false, true);
        int caveWaterVox = VoxelSection.pack(water, plains, 0, 0, true, false);
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                for (int ly = 10; ly <= 15; ly++) {
                    arr[VoxelSection.index(lx, ly, lz)] = stoneVox;
                }
                for (int ly = 2; ly <= 4; ly++) {
                    arr[VoxelSection.index(lx, ly, lz)] = caveWaterVox;
                }
            }
        }
        VoxelSection[] secs = new VoxelSection[]{VoxelSection.of(arr)};
        VoxelChunkSnapshot[] tile = new VoxelChunkSnapshot[16];
        tile[0] = new VoxelChunkSnapshot(0, 0, 0, 1, blocks, biomes, secs);

        CanonicalPalette uBlocks = CanonicalPalette.forBlocks("minecraft:air");
        CanonicalPalette uBiomes = CanonicalPalette.forBiomes("minecraft:plains");
        VoxelMipDownsampler.VoxelVolume vol = VoxelGreedyMesher.buildTileVolume(tile, uBlocks, uBiomes);
        assertNotNull(vol);

        ByteBuffer vOut = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder());
        ColorResolver resolver = (blk, bio, flags, top) -> 0x3F76E4;
        VoxelGreedyMesher.MeshResult res = VoxelGreedyMesher.buildTileMesh(
                vol, uBlocks, uBiomes, resolver, -64, 1, null, vOut, null);

        assertFalse(res.overflowed());
        assertTrue(res.waterDirQuads()[0] > 0, "Cave water under full opaque overhang MUST still emit +Y water quads");
        assertTrue(res.waterDirQuads()[1] > 0, "Cave water under opaque overhang MUST emit exposed vertical water sides");

        // Verify the +Z water side quad drops by WATER_SUBBLOCK_DROP_16THS because air sits directly above y=4
        int opaqueQuads = res.opaqueIndexCount() / 6;
        int firstWaterSideQuad = opaqueQuads + res.waterDirQuads()[0];
        vOut.flip();
        vOut.position(firstWaterSideQuad * VoxelGreedyMesher.QUAD_STRIDE_BYTES);
        vOut.getInt();
        vOut.getInt();
        vOut.getInt();
        int word3 = vOut.getInt();
        int subDrop = (word3 >>> 15) & 0xF;
        assertEquals(VoxelGreedyMesher.WATER_SUBBLOCK_DROP_16THS, subDrop,
                "Open-surface cave water side wall must drop 2/16 to match +Y water surface");
    }

    @Test
    void opaqueFacesMergeAcrossSkyExposedBoundary() {
        CanonicalPalette blocks = CanonicalPalette.forBlocks("minecraft:air");
        CanonicalPalette biomes = CanonicalPalette.forBiomes("minecraft:plains");
        int stone = blocks.getOrRegister("minecraft:stone");
        int plains = biomes.getOrRegister("minecraft:plains");

        // Half the floor has isSkyExposed=true, half has isSkyExposed=false (same light & block): must merge to 1 top quad!
        int[] arr = new int[VoxelSection.VOLUME];
        int skyStone = VoxelSection.pack(stone, plains, 15, 0, false, true);
        int shadedStone = VoxelSection.pack(stone, plains, 15, 0, false, false);
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                arr[VoxelSection.index(lx, 0, lz)] = (lx < 8) ? skyStone : shadedStone;
            }
        }
        VoxelSection[] secs = new VoxelSection[]{VoxelSection.of(arr)};
        VoxelChunkSnapshot[] tile = new VoxelChunkSnapshot[16];
        tile[0] = new VoxelChunkSnapshot(0, 0, 0, 1, blocks, biomes, secs);

        CanonicalPalette uBlocks = CanonicalPalette.forBlocks("minecraft:air");
        CanonicalPalette uBiomes = CanonicalPalette.forBiomes("minecraft:plains");
        VoxelMipDownsampler.VoxelVolume vol = VoxelGreedyMesher.buildTileVolume(tile, uBlocks, uBiomes);
        assertNotNull(vol);

        ByteBuffer vOut = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder());
        ColorResolver resolver = (blk, bio, flags, top) -> 0x808080;
        VoxelGreedyMesher.MeshResult res = VoxelGreedyMesher.buildTileMesh(
                vol, uBlocks, uBiomes, resolver, -64, 1, null, vOut, null);

        assertFalse(res.overflowed());
        assertEquals(1, res.opaqueDirQuads()[VoxelGreedyMesher.BUCKET_POS_Y],
                "Identical adjacent opaque faces must greedy-merge across FLAG_SKY_EXPOSED boundary");
    }

    @Test
    void downsamplerPreservesCliffRockAndStrataWithoutGrassSmearing() {
        CanonicalPalette blocks = CanonicalPalette.forBlocks("minecraft:air");
        CanonicalPalette biomes = CanonicalPalette.forBiomes("minecraft:plains");
        int grass = blocks.getOrRegister("minecraft:grass_block");
        int blackstone = blocks.getOrRegister("minecraft:blackstone");
        int orangeTerra = blocks.getOrRegister("minecraft:orange_terracotta");
        int redTerra = blocks.getOrRegister("minecraft:red_terracotta");
        int plains = biomes.getOrRegister("minecraft:plains");

        // 2x2x2 cliff octet: 1 sky-exposed grass block at (1,1,1) beside 5 exposed blackstone cliff voxels -> blackstone must win!
        int[] cliffVox = new int[8];
        int bs = VoxelSection.pack(blackstone, plains, 13, 0, false, false, false);
        int gr = VoxelSection.pack(grass, plains, 15, 0, false, true, true);
        cliffVox[0] = bs; // (0,0,0)
        cliffVox[1] = bs; // (1,0,0)
        cliffVox[2] = bs; // (0,0,1)
        cliffVox[3] = bs; // (1,0,1)
        cliffVox[4] = bs; // (0,1,0)
        cliffVox[7] = gr; // (1,1,1) single grass corner
        VoxelMipDownsampler.VoxelVolume cliffVol = new VoxelMipDownsampler.VoxelVolume(2, 2, 2, 0, 1, cliffVox);
        VoxelMipDownsampler.VoxelVolume cliffMip = VoxelMipDownsampler.downsampleStep(cliffVol);
        assertEquals(blackstone, VoxelSection.blockId(cliffMip.get(0, 0, 0)),
                "Single top-corner grass block must not smear over 5 exposed blackstone cliff blocks");

        // Equal-weight striped terracotta wall across X=0..3: spatial tie-breaker must preserve both colors instead of flat 1-color blob
        int[] wallVox = new int[4 * 2 * 2];
        int oT = VoxelSection.pack(orangeTerra, plains, 13, 0, false, false, false);
        int rT = VoxelSection.pack(redTerra, plains, 13, 0, false, false, false);
        for (int y = 0; y < 2; y++) {
            for (int z = 0; z < 2; z++) {
                for (int x = 0; x < 4; x++) {
                    wallVox[(y * 2 + z) * 4 + x] = ((x & 1) == 0) ? oT : rT;
                }
            }
        }
        VoxelMipDownsampler.VoxelVolume wallVol = new VoxelMipDownsampler.VoxelVolume(4, 2, 2, 0, 1, wallVox);
        VoxelMipDownsampler.VoxelVolume wallMip = VoxelMipDownsampler.downsampleStep(wallVol);
        int leftBlk = VoxelSection.blockId(wallMip.get(0, 0, 0));
        int rightBlk = VoxelSection.blockId(wallMip.get(1, 0, 0));
        assertNotEquals(leftBlk, rightBlk,
                "Spatial tie-breaker must preserve multi-band terracotta variety instead of collapsing to one uniform color");
    }

    @Test
    void lowProfileFloraMeshesWithSubBlockDropWithoutDarkAoOrGroundHoles() {
        CanonicalPalette blocks = CanonicalPalette.forBlocks("minecraft:air");
        CanonicalPalette biomes = CanonicalPalette.forBiomes("minecraft:plains");
        int grass = blocks.getOrRegister("minecraft:grass_block");
        int poppy = blocks.getOrRegister("minecraft:poppy");
        int plains = biomes.getOrRegister("minecraft:plains");

        int sx = 64, sy = 16, sz = 64;
        int[] voxels = new int[sx * sy * sz];
        // 4x4 grass floor at y=0, plus a 2x2 poppy patch on top at y=1 (x=1..2, z=1..2)
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                voxels[(0 * sz + z) * sx + x] = VoxelSection.pack(grass, plains, 15, 0, false, true, true);
            }
        }
        for (int z = 1; z <= 2; z++) {
            for (int x = 1; x <= 2; x++) {
                voxels[(1 * sz + z) * sx + x] = VoxelSection.pack(poppy, plains, 15, 0, false, true, true);
            }
        }

        ColorResolver floraResolver = new ColorResolver() {
            @Override
            public int resolveRgb(String blockId, String biomeId, byte spanFlags, boolean isTopFace) {
                return "minecraft:poppy".equals(blockId) ? 0xD62828 : 0x5EA832;
            }

            @Override
            public boolean isFoliage(String blockId) {
                return "minecraft:poppy".equals(blockId);
            }

            @Override
            public int resolveSubBlockDrop(String blockId) {
                return "minecraft:poppy".equals(blockId) ? 10 : 0;
            }
        };

        VoxelMipDownsampler.VoxelVolume vol = new VoxelMipDownsampler.VoxelVolume(sx, sy, sz, 0, 1, voxels);
        ByteBuffer vOut = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder());
        VoxelGreedyMesher.MeshResult res = VoxelGreedyMesher.buildTileMesh(
                vol, blocks, biomes, floraResolver, 0, 1, null, vOut, null);

        assertFalse(res.overflowed());
        // +Y bucket must contain BOTH the full 4x4 grass floor (1 quad, zero hole under poppies!) AND the 2x2 merged poppy top (1 quad)
        assertEquals(2, res.opaqueDirQuads()[VoxelGreedyMesher.BUCKET_POS_Y],
                "Grass floor under low-profile flora must stay intact and 2x2 poppy patch must greedy-merge to 1 quad");
        // Verify zero AO shadows cast onto grass floor and subBlockDrop=10 encoded on poppy quads
        vOut.flip();
        boolean sawFloraDrop10 = false;
        for (int q = 0; q < res.quadCount(); q++) {
            vOut.position(q * VoxelGreedyMesher.QUAD_STRIDE_BYTES);
            vOut.getInt();
            int w1 = vOut.getInt();
            vOut.getInt();
            int w3 = vOut.getInt();
            assertEquals(0, (w1 >>> 24) & 0xFF, "Low-profile flora must never cast dark 3D AO shadows onto adjacent grass");
            if (((w3 >>> 15) & 0xF) == 10) {
                sawFloraDrop10 = true;
            }
        }
        assertTrue(sawFloraDrop10, "Poppy quads must pack exact 10/16 sub-block drop into w3");
    }

    @Test
    void cutoutCrossFloraEmitsTwoCrossedQuadsAndAlphaWeightedMipmapsPreventBlackHalos() {
        CanonicalPalette blocks = CanonicalPalette.forBlocks("minecraft:air");
        CanonicalPalette biomes = CanonicalPalette.forBiomes("minecraft:plains");
        int grass = blocks.getOrRegister("minecraft:grass_block");
        int shortGrass = blocks.getOrRegister("minecraft:short_grass");
        int plains = biomes.getOrRegister("minecraft:plains");

        int sx = 64, sy = 16, sz = 64;
        int[] voxels = new int[sx * sy * sz];
        for (int z = 0; z < 4; z++) {
            for (int x = 0; x < 4; x++) {
                voxels[(0 * sz + z) * sx + x] = VoxelSection.pack(grass, plains, 15, 0, false, true, true);
            }
        }
        voxels[(1 * sz + 2) * sx + 2] = VoxelSection.pack(shortGrass, plains, 15, 0, false, true, true);

        ColorResolver crossResolver = new ColorResolver() {
            @Override
            public int resolveRgb(String blockId, String biomeId, byte spanFlags, boolean isTopFace) {
                return 0x5EA832;
            }

            @Override
            public boolean isFoliage(String blockId) {
                return "minecraft:short_grass".equals(blockId);
            }

            @Override
            public boolean isCutoutCross(String blockId) {
                return "minecraft:short_grass".equals(blockId);
            }

            @Override
            public int resolveSubBlockDrop(String blockId) {
                return "minecraft:short_grass".equals(blockId) ? 4 : 0;
            }
        };

        VoxelMipDownsampler.VoxelVolume vol = new VoxelMipDownsampler.VoxelVolume(sx, sy, sz, 0, 1, voxels);
        ByteBuffer vOut = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder());
        VoxelGreedyMesher.MeshResult res = VoxelGreedyMesher.buildTileMesh(
                vol, blocks, biomes, crossResolver, 0, 1, null, vOut, null);

        assertFalse(res.overflowed());
        assertEquals(1, res.opaqueDirQuads()[VoxelGreedyMesher.BUCKET_POS_Y],
                "Grass floor underneath crossed flora must remain a single airtight quad");
        assertEquals(12, res.cutoutIndexCount(),
                "1 crossed flora voxel must emit exactly 2 diagonal quads (12 indices) in the Cutout slice");
        // Verify the 2 cutout quads encode NORMAL_CROSS_A (6) and NORMAL_CROSS_B (7)
        vOut.flip();
        int opaqueQuads = res.opaqueIndexCount() / 6;
        vOut.position(opaqueQuads * VoxelGreedyMesher.QUAD_STRIDE_BYTES);
        int normA = (vOut.getInt() >>> 28) & 0x7;
        vOut.position((opaqueQuads + 1) * VoxelGreedyMesher.QUAD_STRIDE_BYTES);
        int normB = (vOut.getInt() >>> 28) & 0x7;
        assertEquals(VoxelGreedyMesher.NORMAL_CROSS_A, normA);
        assertEquals(VoxelGreedyMesher.NORMAL_CROSS_B, normB);

        // Alpha-weighted mipmap downsampling: 1 bright red opaque pixel + 3 transparent black pixels must keep pure red (zero black halo!)
        byte[] src2x2 = new byte[]{
                (byte) 220, (byte) 30, (byte) 30, (byte) 255,
                0, 0, 0, 0,
                0, 0, 0, 0,
                0, 0, 0, 0
        };
        byte[] mip1x1 = BlockTextureArray.downsampleMipLevelLinear(src2x2, 2, 1);
        int r = mip1x1[0] & 0xFF;
        int g = mip1x1[1] & 0xFF;
        int b = mip1x1[2] & 0xFF;
        int a = mip1x1[3] & 0xFF;
        assertTrue(r >= 215 && g <= 35 && b <= 35,
                "Alpha-weighted mipmap must preserve pure petal RGB without dark halo bleeding: rgb=(" + r + "," + g + "," + b + ")");
        assertTrue(a >= 60 && a <= 68, "Alpha must average cleanly (~64), got " + a);

        // Edge RGB dilation on 16x16 cutout layer: alpha==0 neighbor next to bright green grass blade must inherit green RGB (not black!)
        byte[] cutout16 = new byte[16 * 16 * 4];
        int bladeIdx = (8 * 16 + 8) * 4;
        cutout16[bladeIdx] = (byte) 70;
        cutout16[bladeIdx + 1] = (byte) 190;
        cutout16[bladeIdx + 2] = (byte) 55;
        cutout16[bladeIdx + 3] = (byte) 255;
        ClientColorLookup.dilateTransparentBorderColors(cutout16);
        int neighborIdx = (8 * 16 + 9) * 4;
        assertEquals(70, cutout16[neighborIdx] & 0xFF);
        assertEquals(190, cutout16[neighborIdx + 1] & 0xFF);
        assertEquals(55, cutout16[neighborIdx + 2] & 0xFF);
        assertEquals(0, cutout16[neighborIdx + 3] & 0xFF, "Dilated transparent border must keep alpha == 0");
    }

    @Test
    void cutoutCrossFloraDoesNotCullAdjacentSolidSubBlockSideFaces() {
        CanonicalPalette blocks = CanonicalPalette.forBlocks("minecraft:air");
        CanonicalPalette biomes = CanonicalPalette.forBiomes("minecraft:plains");
        int carpet = blocks.getOrRegister("minecraft:moss_carpet");
        int shortGrass = blocks.getOrRegister("minecraft:short_grass");
        int plains = biomes.getOrRegister("minecraft:plains");

        int sx = 64, sy = 16, sz = 64;
        int[] voxels = new int[sx * sy * sz];
        // Moss carpet at (2, 1, 2) surrounded by taller cutout-cross short_grass on +X (3, 1, 2) and +Z (2, 1, 3)
        voxels[(1 * sz + 2) * sx + 2] = VoxelSection.pack(carpet, plains, 15, 0, false, true, true);
        voxels[(1 * sz + 2) * sx + 3] = VoxelSection.pack(shortGrass, plains, 15, 0, false, true, true);
        voxels[(1 * sz + 3) * sx + 2] = VoxelSection.pack(shortGrass, plains, 15, 0, false, true, true);

        ColorResolver resolver = new ColorResolver() {
            @Override
            public int resolveRgb(String blockId, String biomeId, byte spanFlags, boolean isTopFace) {
                return 0x5EA832;
            }

            @Override
            public boolean isCutoutCross(String blockId) {
                return "minecraft:short_grass".equals(blockId);
            }

            @Override
            public int resolveSubBlockDrop(String blockId) {
                if ("minecraft:moss_carpet".equals(blockId)) return 14;
                if ("minecraft:short_grass".equals(blockId)) return 4;
                return 0;
            }
        };

        VoxelMipDownsampler.VoxelVolume vol = new VoxelMipDownsampler.VoxelVolume(sx, sy, sz, 0, 1, voxels);
        ByteBuffer vOut = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder());
        VoxelGreedyMesher.MeshResult res = VoxelGreedyMesher.buildTileMesh(
                vol, blocks, biomes, resolver, 0, 1, null, vOut, null);

        assertFalse(res.overflowed());
        assertEquals(1, res.opaqueDirQuads()[VoxelGreedyMesher.BUCKET_POS_X],
                "Cutout cross flora on +X must NOT cull adjacent solid moss_carpet +X side face");
        assertEquals(1, res.opaqueDirQuads()[VoxelGreedyMesher.BUCKET_POS_Z],
                "Cutout cross flora on +Z must NOT cull adjacent solid moss_carpet +Z side face");
        assertEquals(24, res.cutoutIndexCount(), "2 cutout cross flora voxels must emit 4 diagonal quads (24 indices)");
    }

    @Test
    void floatingIslandWithOpenAirGapUnderneathDoesNotSetSolidHorizonY() {
        CanonicalPalette blocks = CanonicalPalette.forBlocks("minecraft:air");
        CanonicalPalette biomes = CanonicalPalette.forBiomes("minecraft:plains");
        int stone = blocks.getOrRegister("minecraft:stone");
        int plains = biomes.getOrRegister("minecraft:plains");

        // 16x16x8 volume at stride=4 covering full 64x64 tile: air at y=0..3, solid floating sky island at y=4..6
        int sx = 16, sy = 8, sz = 16;
        int[] voxels = new int[sx * sy * sz];
        int stoneVox = VoxelSection.pack(stone, plains, 15, 0, false, true);
        for (int y = 4; y <= 6; y++) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    voxels[(y * sz + z) * sx + x] = stoneVox;
                }
            }
        }
        VoxelMipDownsampler.VoxelVolume vol = new VoxelMipDownsampler.VoxelVolume(sx, sy, sz, 64, 4, voxels);
        ByteBuffer vOut = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder());
        VoxelGreedyMesher.MeshResult res = VoxelGreedyMesher.buildTileMeshFromGrid(
                vol, null, blocks, biomes, (blk, bio, flags, top) -> 0x808080, -64, null, true, vOut, null);

        assertFalse(res.overflowed());
        assertEquals(Integer.MIN_VALUE, res.solidHorizonY(),
                "Floating island with open air underneath must NOT emit a solidHorizonY that would cull distant terrain below it");
    }
}
