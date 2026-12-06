package com.disareus.vovklod.core.mesh;

import com.disareus.vovklod.core.downsample.VoxelMipDownsampler;
import com.disareus.vovklod.core.model.CanonicalPalette;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.core.model.VoxelSection;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * Pure-Java 6-face 3D Binary Greedy Mesher emitting ultra-compact 16-byte {@code uvec4} quad descriptors
 * (4 bytes/vertex — 3x smaller than 12B vertices and zero index buffer reads via programmable quad pulling!)
 * partitioned into 6 contiguous directional buckets for CPU half-space backface culling, with 3D smooth AO,
 * exact 14/16 sub-block water height, foliage shading flags, conservative horizon height, and two-pass water.
 */
public final class VoxelGreedyMesher {
    public static final int TILE_CHUNK_SIDE = VoxelMipDownsampler.TILE_CHUNK_SIDE; // 4
    public static final int TILE_BLOCK_SIDE = VoxelMipDownsampler.TILE_BLOCK_SIDE; // 64
    public static final int QUAD_STRIDE_BYTES = 16; // 1 x uvec4 (128 bits) per full 4-vertex greedy quad!

    public static final int DIR_BUCKET_COUNT = 6;
    public static final int WATER_BUCKET_COUNT = 5;
    // Directional bucket order in opaque buffer: +Y, +Z, +X, -Z, -X, -Y (-Y last so visible buckets coalesce cleanly!)
    public static final int BUCKET_POS_Y = 0;
    public static final int BUCKET_POS_Z = 1;
    public static final int BUCKET_POS_X = 2;
    public static final int BUCKET_NEG_Z = 3;
    public static final int BUCKET_NEG_X = 4;
    public static final int BUCKET_NEG_Y = 5;
    // Directional bucket order in water buffer: +Y, +Z, -Z, +X, -X
    public static final int WATER_BUCKET_POS_Y = 0;
    public static final int WATER_BUCKET_POS_Z = 1;
    public static final int WATER_BUCKET_NEG_Z = 2;
    public static final int WATER_BUCKET_POS_X = 3;
    public static final int WATER_BUCKET_NEG_X = 4;

    public static final int FLAG_FOLIAGE = 0x01;
    public static final int FLAG_SKY_EXPOSED = 0x02;
    public static final int FLAG_WATER = ColorResolver.FLAG_WATER; // 0x04
    public static final int FLAG_GRASS_SIDE = 0x08;
    public static final int WATER_SUBBLOCK_DROP_16THS = 2; // Vanilla water sits at 14/16 (0.875) block height!

    public static final int NORMAL_POS_Y = ColorResolver.NORMAL_POS_Y; // 0
    public static final int NORMAL_NEG_Y = ColorResolver.NORMAL_NEG_Y; // 1
    public static final int NORMAL_POS_Z = ColorResolver.NORMAL_POS_Z; // 2
    public static final int NORMAL_NEG_Z = ColorResolver.NORMAL_NEG_Z; // 3
    public static final int NORMAL_POS_X = ColorResolver.NORMAL_POS_X; // 4
    public static final int NORMAL_NEG_X = ColorResolver.NORMAL_NEG_X; // 5
    public static final int NORMAL_CROSS_A = 6; // Diagonal cross plane A: (0,0) -> (spanU, spanU)
    public static final int NORMAL_CROSS_B = 7; // Diagonal cross plane B: (spanU,0) -> (0, spanU)

    private static final int[] EMPTY_OPAQUE_BUCKETS = new int[DIR_BUCKET_COUNT];
    private static final int[] EMPTY_WATER_BUCKETS = new int[WATER_BUCKET_COUNT];

    private static final ThreadLocal<MesherScratch> THREAD_SCRATCH = ThreadLocal.withInitial(MesherScratch::new);

    public record MeshResult(
            int vertexCount,
            int indexCount,
            int opaqueIndexCount,
            int cutoutIndexCount,
            boolean overflowed,
            int minWorldY,
            int maxWorldY,
            int solidHorizonY,
            int[] opaqueDirQuads,
            int[] waterDirQuads) {
        public MeshResult(
                int vertexCount,
                int indexCount,
                int opaqueIndexCount,
                boolean overflowed,
                int minWorldY,
                int maxWorldY,
                int solidHorizonY,
                int[] opaqueDirQuads,
                int[] waterDirQuads) {
            this(vertexCount, indexCount, opaqueIndexCount, 0, overflowed,
                    minWorldY, maxWorldY, solidHorizonY, opaqueDirQuads, waterDirQuads);
        }

        public MeshResult(int vertexCount, int indexCount, int opaqueIndexCount, boolean overflowed) {
            this(vertexCount, indexCount, opaqueIndexCount, 0, overflowed,
                    Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, EMPTY_OPAQUE_BUCKETS, EMPTY_WATER_BUCKETS);
        }

        public MeshResult(
                int vertexCount, int indexCount, int opaqueIndexCount, boolean overflowed, int minWorldY, int maxWorldY) {
            this(vertexCount, indexCount, opaqueIndexCount, 0, overflowed,
                    minWorldY, maxWorldY, Integer.MIN_VALUE, EMPTY_OPAQUE_BUCKETS, EMPTY_WATER_BUCKETS);
        }

        public MeshResult(
                int vertexCount,
                int indexCount,
                int opaqueIndexCount,
                boolean overflowed,
                int minWorldY,
                int maxWorldY,
                int[] opaqueDirQuads,
                int[] waterDirQuads) {
            this(vertexCount, indexCount, opaqueIndexCount, 0, overflowed,
                    minWorldY, maxWorldY, Integer.MIN_VALUE, opaqueDirQuads, waterDirQuads);
        }

        public int quadCount() {
            return vertexCount >>> 2;
        }
    }

    /**
     * Neighboring-tile 1-voxel opaque and non-air border bitmasks (length = {@code grid.sizeY()}).
     * When {@code stride > 1}, {@code *NonAirRows} stores the contiguous bottom-up non-air row count ({@code 0..stride})
     * per {@code (by, edgeCoord)} cell so lowered water surfaces cull cleanly without opening stride-seam slits.
     */
    public record TileBorderMasks(
            long[] negZ,
            long[] posZ,
            long[] negX,
            long[] posX,
            long[] negZNonAir,
            long[] posZNonAir,
            long[] negXNonAir,
            long[] posXNonAir,
            byte[] negZNonAirRows,
            byte[] posZNonAirRows,
            byte[] negXNonAirRows,
            byte[] posXNonAirRows,
            int sizeXZ) {
        public TileBorderMasks(long[] negZ, long[] posZ, long[] negX, long[] posX) {
            this(negZ, posZ, negX, posX, negZ, posZ, negX, posX, null, null, null, null, 0);
        }
    }

    private VoxelGreedyMesher() {
    }

    /**
     * Releases thread-local mesher scratch buffers for the current thread (call in worker thread {@code finally} blocks).
     */
    public static void clearThreadScratch() {
        THREAD_SCRATCH.remove();
    }

    /**
     * Computes Chebyshev distance in chunks from camera chunk to the nearest chunk inside {@code 4x4} tile {@code (tileX, tileZ)}.
     */
    public static int nearestChunkChebyshevDistance(int camChunkX, int camChunkZ, int tileX, int tileZ) {
        int minCx = tileX * TILE_CHUNK_SIDE;
        int maxCx = minCx + TILE_CHUNK_SIDE - 1;
        int minCz = tileZ * TILE_CHUNK_SIDE;
        int maxCz = minCz + TILE_CHUNK_SIDE - 1;

        int nearestX = clampInt(camChunkX, minCx, maxCx);
        int nearestZ = clampInt(camChunkZ, minCz, maxCz);
        return Math.max(Math.abs(camChunkX - nearestX), Math.abs(camChunkZ - nearestZ));
    }

    /**
     * Maps nearest-chunk Chebyshev distance to 3D voxel stride ({@code 1, 2, 4, 8, 16}) for the configured quality preset.
     */
    public static int selectStride(int nearestChunkDist, int currentStride, LodBlockQuality quality) {
        return (quality != null ? quality : LodBlockQuality.HIGH).selectStride(nearestChunkDist, currentStride);
    }

    /**
     * Unifies {@code 16} chunk snapshots of a {@code 4x4} tile into a compact section-trimmed 1x {@link VoxelMipDownsampler.VoxelVolume}.
     *
     * @return {@code null} if all {@code 16} chunks are empty or missing.
     */
    public static VoxelMipDownsampler.VoxelVolume buildTileVolume(
            VoxelChunkSnapshot[] chunks4x4,
            CanonicalPalette unifiedBlockPalette,
            CanonicalPalette unifiedBiomePalette) {
        Objects.requireNonNull(chunks4x4, "chunks4x4");
        Objects.requireNonNull(unifiedBlockPalette, "unifiedBlockPalette");
        Objects.requireNonNull(unifiedBiomePalette, "unifiedBiomePalette");
        if (chunks4x4.length != TILE_CHUNK_SIDE * TILE_CHUNK_SIDE) {
            throw new IllegalArgumentException("Expected 16 chunks for 4x4 tile, got " + chunks4x4.length);
        }

        unifiedBlockPalette.getOrRegister("minecraft:air");

        int minActiveSecY = Integer.MAX_VALUE;
        int maxActiveSecY = Integer.MIN_VALUE;

        for (VoxelChunkSnapshot chunk : chunks4x4) {
            if (chunk == null) {
                continue;
            }
            int minSec = chunk.minSectionY();
            for (int si = 0, sc = chunk.sectionCount(); si < sc; si++) {
                if (!chunk.section(si).isEmpty()) {
                    int secY = minSec + si;
                    if (secY < minActiveSecY) {
                        minActiveSecY = secY;
                    }
                    if (secY > maxActiveSecY) {
                        maxActiveSecY = secY;
                    }
                }
            }
        }

        if (minActiveSecY > maxActiveSecY) {
            return null;
        }

        int activeSections = maxActiveSecY - minActiveSecY + 1;
        int sizeY = activeSections * VoxelSection.SIDE;
        int minWorldY = minActiveSecY * VoxelSection.SIDE;
        int planeStride = TILE_BLOCK_SIDE * TILE_BLOCK_SIDE;
        int[] volume = new int[planeStride * sizeY];

        int[] secTmp = THREAD_SCRATCH.get().secUnpack1x;

        CanonicalPalette lastBlockPalette = null;
        CanonicalPalette lastBiomePalette = null;
        int cachedBlockSize = -1;
        int cachedBiomeSize = -1;
        int[] cachedBlockMap = null;
        int[] cachedBiomeMap = null;
        boolean cachedBlockIdentity = false;
        boolean cachedBiomeIdentity = false;

        for (int lcz = 0; lcz < TILE_CHUNK_SIDE; lcz++) {
            for (int lcx = 0; lcx < TILE_CHUNK_SIDE; lcx++) {
                VoxelChunkSnapshot chunk = chunks4x4[(lcz * TILE_CHUNK_SIDE) + lcx];
                if (chunk == null || chunk.nonEmptySectionCount() == 0) {
                    continue;
                }
                CanonicalPalette chunkBlocks = chunk.blockPalette();
                CanonicalPalette chunkBiomes = chunk.biomePalette();
                int[] blockMap;
                int[] biomeMap;
                boolean identity;
                if (chunkBlocks == unifiedBlockPalette && chunkBiomes == unifiedBiomePalette) {
                    blockMap = null;
                    biomeMap = null;
                    identity = true;
                } else {
                    int blockSize = chunkBlocks.size();
                    if (chunkBlocks != lastBlockPalette || cachedBlockSize != blockSize) {
                        cachedBlockMap = buildPaletteMap(chunkBlocks, unifiedBlockPalette);
                        cachedBlockIdentity = isIdentityMap(cachedBlockMap);
                        lastBlockPalette = chunkBlocks;
                        cachedBlockSize = blockSize;
                    }
                    int biomeSize = chunkBiomes.size();
                    if (chunkBiomes != lastBiomePalette || cachedBiomeSize != biomeSize) {
                        cachedBiomeMap = buildPaletteMap(chunkBiomes, unifiedBiomePalette);
                        cachedBiomeIdentity = isIdentityMap(cachedBiomeMap);
                        lastBiomePalette = chunkBiomes;
                        cachedBiomeSize = biomeSize;
                    }
                    blockMap = cachedBlockMap;
                    biomeMap = cachedBiomeMap;
                    identity = cachedBlockIdentity && cachedBiomeIdentity;
                }

                int baseX = lcx * VoxelSection.SIDE;
                int baseZ = lcz * VoxelSection.SIDE;

                for (int sy = minActiveSecY; sy <= maxActiveSecY; sy++) {
                    VoxelSection sec = chunk.sectionAtY(sy);
                    if (sec.isEmpty()) {
                        continue;
                    }
                    int baseY = (sy - minActiveSecY) * VoxelSection.SIDE;
                    if (sec.isUniform()) {
                        int rawUniform = sec.uniformValue();
                        int remapped = identity ? rawUniform : VoxelSection.remapSingleVoxel(rawUniform, blockMap, biomeMap);
                        if (remapped == 0) {
                            continue;
                        }
                        for (int ly = 0; ly < VoxelSection.SIDE; ly++) {
                            int yOff = (baseY + ly) * planeStride;
                            for (int lz = 0; lz < VoxelSection.SIDE; lz++) {
                                int row = yOff + (baseZ + lz) * TILE_BLOCK_SIDE + baseX;
                                Arrays.fill(volume, row, row + VoxelSection.SIDE, remapped);
                            }
                        }
                    } else if (identity) {
                        sec.copyRowsTo(volume, baseY, baseZ, baseX, TILE_BLOCK_SIDE, planeStride);
                    } else {
                        sec.unpackRemappedInto(secTmp, blockMap, biomeMap, false);
                        for (int ly = 0; ly < VoxelSection.SIDE; ly++) {
                            int srcY = ly << 8;
                            int yOff = (baseY + ly) * planeStride;
                            for (int lz = 0; lz < VoxelSection.SIDE; lz++) {
                                System.arraycopy(secTmp, srcY | (lz << 4), volume, yOff + (baseZ + lz) * TILE_BLOCK_SIDE + baseX, VoxelSection.SIDE);
                            }
                        }
                    }
                }
            }
        }

        return new VoxelMipDownsampler.VoxelVolume(TILE_BLOCK_SIDE, sizeY, TILE_BLOCK_SIDE, minWorldY, 1, volume);
    }

    /**
     * Builds a tile volume directly at {@code stride} ({@code 1, 2, 4, 8, 16}) by downsampling each {@code 16x16x16}
     * section inside a 16 KB L1-cache buffer. For {@code stride >= 2}, completely eliminates the 4 MB 1x tile volume allocation!
     *
     * @return {@code null} if all {@code 16} chunks are empty or missing.
     */
    public static VoxelMipDownsampler.VolumeWithWaterDrops buildCoarseTileVolume(
            VoxelChunkSnapshot[] chunks4x4,
            CanonicalPalette unifiedBlockPalette,
            CanonicalPalette unifiedBiomePalette,
            int stride) {
        if (stride == 1) {
            VoxelMipDownsampler.VoxelVolume v1 = buildTileVolume(chunks4x4, unifiedBlockPalette, unifiedBiomePalette);
            return v1 != null ? new VoxelMipDownsampler.VolumeWithWaterDrops(v1, null) : null;
        }
        Objects.requireNonNull(chunks4x4, "chunks4x4");
        Objects.requireNonNull(unifiedBlockPalette, "unifiedBlockPalette");
        Objects.requireNonNull(unifiedBiomePalette, "unifiedBiomePalette");
        if (chunks4x4.length != TILE_CHUNK_SIDE * TILE_CHUNK_SIDE) {
            throw new IllegalArgumentException("Expected 16 chunks for 4x4 tile, got " + chunks4x4.length);
        }
        if (stride != 2 && stride != 4 && stride != 8 && stride != 16) {
            throw new IllegalArgumentException("Unsupported LOD stride: " + stride);
        }

        unifiedBlockPalette.getOrRegister("minecraft:air");

        int minActiveSecY = Integer.MAX_VALUE;
        int maxActiveSecY = Integer.MIN_VALUE;
        for (VoxelChunkSnapshot chunk : chunks4x4) {
            if (chunk == null) {
                continue;
            }
            int minSec = chunk.minSectionY();
            for (int si = 0, sc = chunk.sectionCount(); si < sc; si++) {
                if (!chunk.section(si).isEmpty()) {
                    int secY = minSec + si;
                    if (secY < minActiveSecY) minActiveSecY = secY;
                    if (secY > maxActiveSecY) maxActiveSecY = secY;
                }
            }
        }
        if (minActiveSecY > maxActiveSecY) {
            return null;
        }

        int secCoarseSide = VoxelSection.SIDE / stride; // 8, 4, 2, or 1
        int activeSections = maxActiveSecY - minActiveSecY + 1;
        int sizeXZ = TILE_BLOCK_SIDE / stride; // 32, 16, 8, or 4
        int sizeY = activeSections * secCoarseSide;
        int minWorldY = minActiveSecY * VoxelSection.SIDE;
        int planeStride = sizeXZ * sizeXZ;
        int totalLen = planeStride * sizeY;
        int[] volume = new int[totalLen];
        byte[] waterDrops = new byte[totalLen];
        Arrays.fill(waterDrops, (byte) -1);

        MesherScratch scratch = THREAD_SCRATCH.get();
        int[] secUnpack1x = scratch.secUnpack1x;
        int[] secCoarseOut = scratch.secCoarseOut;
        byte[] secCoarseDrops = scratch.secCoarseDrops;

        CanonicalPalette lastBlockPalette = null;
        CanonicalPalette lastBiomePalette = null;
        int cachedBlockSize = -1;
        int cachedBiomeSize = -1;
        int[] cachedBlockMap = null;
        int[] cachedBiomeMap = null;
        boolean cachedBlockIdentity = false;
        boolean cachedBiomeIdentity = false;

        for (int lcz = 0; lcz < TILE_CHUNK_SIDE; lcz++) {
            for (int lcx = 0; lcx < TILE_CHUNK_SIDE; lcx++) {
                VoxelChunkSnapshot chunk = chunks4x4[(lcz * TILE_CHUNK_SIDE) + lcx];
                if (chunk == null || chunk.nonEmptySectionCount() == 0) {
                    continue;
                }
                CanonicalPalette chunkBlocks = chunk.blockPalette();
                CanonicalPalette chunkBiomes = chunk.biomePalette();
                int[] blockMap;
                int[] biomeMap;
                boolean identity;
                if (chunkBlocks == unifiedBlockPalette && chunkBiomes == unifiedBiomePalette) {
                    blockMap = null;
                    biomeMap = null;
                    identity = true;
                } else {
                    int blockSize = chunkBlocks.size();
                    if (chunkBlocks != lastBlockPalette || cachedBlockSize != blockSize) {
                        cachedBlockMap = buildPaletteMap(chunkBlocks, unifiedBlockPalette);
                        cachedBlockIdentity = isIdentityMap(cachedBlockMap);
                        lastBlockPalette = chunkBlocks;
                        cachedBlockSize = blockSize;
                    }
                    int biomeSize = chunkBiomes.size();
                    if (chunkBiomes != lastBiomePalette || cachedBiomeSize != biomeSize) {
                        cachedBiomeMap = buildPaletteMap(chunkBiomes, unifiedBiomePalette);
                        cachedBiomeIdentity = isIdentityMap(cachedBiomeMap);
                        lastBiomePalette = chunkBiomes;
                        cachedBiomeSize = biomeSize;
                    }
                    blockMap = cachedBlockMap;
                    biomeMap = cachedBiomeMap;
                    identity = cachedBlockIdentity && cachedBiomeIdentity;
                }

                int baseX = lcx * secCoarseSide;
                int baseZ = lcz * secCoarseSide;

                for (int sy = minActiveSecY; sy <= maxActiveSecY; sy++) {
                    VoxelSection sec = chunk.sectionAtY(sy);
                    if (sec.isEmpty()) {
                        continue;
                    }
                    int baseY = (sy - minActiveSecY) * secCoarseSide;
                    if (sec.isUniform()) {
                        int rawUniform = sec.uniformValue();
                        int remapped = identity ? rawUniform : VoxelSection.remapSingleVoxel(rawUniform, blockMap, biomeMap);
                        if (remapped == 0) {
                            continue;
                        }
                        if (VoxelSection.isWater(remapped)) {
                            remapped &= ~VoxelSection.FLAG_FOLIAGE_OR_SURFACE;
                        }
                        byte drop = VoxelSection.isWater(remapped) ? (byte) 0 : (byte) -1;
                        for (int ly = 0; ly < secCoarseSide; ly++) {
                            int yOff = (baseY + ly) * planeStride;
                            for (int lz = 0; lz < secCoarseSide; lz++) {
                                int row = yOff + (baseZ + lz) * sizeXZ + baseX;
                                Arrays.fill(volume, row, row + secCoarseSide, remapped);
                                if (drop >= 0) {
                                    Arrays.fill(waterDrops, row, row + secCoarseSide, drop);
                                }
                            }
                        }
                    } else {
                        sec.unpackRemappedInto(secUnpack1x, blockMap, biomeMap, identity);
                        VoxelMipDownsampler.downsampleSection(secUnpack1x, stride, secCoarseOut, secCoarseDrops);
                        int srcPlane = secCoarseSide * secCoarseSide;
                        for (int ly = 0; ly < secCoarseSide; ly++) {
                            int srcY = ly * srcPlane;
                            int yOff = (baseY + ly) * planeStride;
                            for (int lz = 0; lz < secCoarseSide; lz++) {
                                int srcRow = srcY + lz * secCoarseSide;
                                int dstRow = yOff + (baseZ + lz) * sizeXZ + baseX;
                                System.arraycopy(secCoarseOut, srcRow, volume, dstRow, secCoarseSide);
                                System.arraycopy(secCoarseDrops, srcRow, waterDrops, dstRow, secCoarseSide);
                            }
                        }
                    }
                }
            }
        }

        return new VoxelMipDownsampler.VolumeWithWaterDrops(
                new VoxelMipDownsampler.VoxelVolume(sizeXZ, sizeY, sizeXZ, minWorldY, stride, volume),
                waterDrops);
    }

    /**
     * Computes 1-voxel neighbor tile opaque & non-air border masks across the 4 adjacent edge strips ({@code negZ, posZ, negX, posX}).
     */
    public static TileBorderMasks buildBorderMasks(
            VoxelChunkSnapshot[] negZChunks,
            VoxelChunkSnapshot[] posZChunks,
            VoxelChunkSnapshot[] negXChunks,
            VoxelChunkSnapshot[] posXChunks,
            int minWorldY,
            int sizeY,
            int stride) {
        int sizeXZ = TILE_BLOCK_SIDE / stride;
        long[] negZ = new long[sizeY];
        long[] posZ = new long[sizeY];
        long[] negX = new long[sizeY];
        long[] posX = new long[sizeY];
        long[] negZNonAir = new long[sizeY];
        long[] posZNonAir = new long[sizeY];
        long[] negXNonAir = new long[sizeY];
        long[] posXNonAir = new long[sizeY];
        byte[] negZNonAirRows = (stride > 1) ? new byte[sizeY * sizeXZ] : null;
        byte[] posZNonAirRows = (stride > 1) ? new byte[sizeY * sizeXZ] : null;
        byte[] negXNonAirRows = (stride > 1) ? new byte[sizeY * sizeXZ] : null;
        byte[] posXNonAirRows = (stride > 1) ? new byte[sizeY * sizeXZ] : null;

        if (negZChunks != null) {
            fillEdgeStripMaskZ(negZChunks, 15, minWorldY, sizeY, sizeXZ, stride, negZ, negZNonAir, negZNonAirRows);
        }
        if (posZChunks != null) {
            fillEdgeStripMaskZ(posZChunks, 0, minWorldY, sizeY, sizeXZ, stride, posZ, posZNonAir, posZNonAirRows);
        }
        if (negXChunks != null) {
            fillEdgeStripMaskX(negXChunks, 15, minWorldY, sizeY, sizeXZ, stride, negX, negXNonAir, negXNonAirRows);
        }
        if (posXChunks != null) {
            fillEdgeStripMaskX(posXChunks, 0, minWorldY, sizeY, sizeXZ, stride, posX, posXNonAir, posXNonAirRows);
        }
        return new TileBorderMasks(
                negZ, posZ, negX, posX,
                negZNonAir, posZNonAir, negXNonAir, posXNonAir,
                negZNonAirRows, posZNonAirRows, negXNonAirRows, posXNonAirRows, sizeXZ);
    }

    private static void fillEdgeStripMaskZ(
            VoxelChunkSnapshot[] edgeChunks,
            int neighborLz,
            int minWorldY,
            int sizeY,
            int sizeX,
            int stride,
            long[] outOpaqueMask,
            long[] outNonAirMask,
            byte[] outNonAirRows) {
        int fullCell = stride * stride;
        boolean strideSectionAligned = (minWorldY & (stride - 1)) == 0;
        for (int bx = 0; bx < sizeX; bx++) {
            int xStart = bx * stride;
            int cIdx = xStart >> 4;
            VoxelChunkSnapshot chunk = (cIdx >= 0 && cIdx < edgeChunks.length) ? edgeChunks[cIdx] : null;
            if (chunk == null || chunk.nonEmptySectionCount() == 0) {
                continue;
            }
            int lxBase = xStart & 15;
            long bit = 1L << bx;
            int lastSecY = Integer.MIN_VALUE;
            VoxelSection cachedSec = null;
            if (stride == 1) {
                for (int by = 0; by < sizeY; ) {
                    int wy = minWorldY + by;
                    int secY = wy >> 4;
                    if (secY != lastSecY) {
                        lastSecY = secY;
                        cachedSec = chunk.sectionAtY(secY);
                    }
                    int remInSec = Math.min(sizeY - by, 16 - (wy & 15));
                    if (cachedSec.isEmpty()) {
                        by += remInSec;
                        continue;
                    }
                    if (cachedSec.isUniform()) {
                        int uv = cachedSec.uniformValue();
                        if (!VoxelSection.isAir(uv)) {
                            boolean opaque = VoxelSection.isOpaque(uv);
                            for (int i = 0; i < remInSec; i++) {
                                outNonAirMask[by + i] |= bit;
                                if (opaque) {
                                    outOpaqueMask[by + i] |= bit;
                                }
                            }
                        }
                        by += remInSec;
                        continue;
                    }
                    int lyBase = wy & 15;
                    for (int i = 0; i < remInSec; i++) {
                        int v = cachedSec.get(lxBase, lyBase + i, neighborLz);
                        if (!VoxelSection.isAir(v)) {
                            outNonAirMask[by + i] |= bit;
                            if (VoxelSection.isOpaque(v)) {
                                outOpaqueMask[by + i] |= bit;
                            }
                        }
                    }
                    by += remInSec;
                }
            } else {
                for (int by = 0; by < sizeY; by++) {
                    int yStart = minWorldY + by * stride;
                    if (strideSectionAligned) {
                        int secY = yStart >> 4;
                        if (secY != lastSecY) {
                            lastSecY = secY;
                            cachedSec = chunk.sectionAtY(secY);
                        }
                        if (cachedSec.isEmpty()) {
                            continue;
                        }
                        if (cachedSec.isUniform()) {
                            int uv = cachedSec.uniformValue();
                            if (!VoxelSection.isAir(uv)) {
                                if (outNonAirRows != null) {
                                    outNonAirRows[by * sizeX + bx] = (byte) stride;
                                }
                                outNonAirMask[by] |= bit;
                                if (VoxelSection.isOpaque(uv)) {
                                    outOpaqueMask[by] |= bit;
                                }
                            }
                            continue;
                        }
                        int lyBase = yStart & 15;
                        int opaqueCount = 0;
                        int contiguousNonAirRows = 0;
                        boolean nonAirBroken = false;
                        for (int dy = 0; dy < stride; dy++) {
                            int ly = lyBase + dy;
                            int rowNonAir = 0;
                            for (int dx = 0; dx < stride; dx++) {
                                int v = cachedSec.get(lxBase + dx, ly, neighborLz);
                                if (!VoxelSection.isAir(v)) {
                                    rowNonAir++;
                                    if (VoxelSection.isOpaque(v)) {
                                        opaqueCount++;
                                    }
                                }
                            }
                            if (!nonAirBroken) {
                                if (rowNonAir == stride) {
                                    contiguousNonAirRows++;
                                } else {
                                    nonAirBroken = true;
                                }
                            }
                        }
                        if (outNonAirRows != null) {
                            outNonAirRows[by * sizeX + bx] = (byte) contiguousNonAirRows;
                        }
                        if (contiguousNonAirRows == stride) {
                            outNonAirMask[by] |= bit;
                        }
                        if (opaqueCount == fullCell) {
                            outOpaqueMask[by] |= bit;
                        }
                    } else {
                        int opaqueCount = 0;
                        int contiguousNonAirRows = 0;
                        boolean nonAirBroken = false;
                        for (int dy = 0; dy < stride; dy++) {
                            int wy = yStart + dy;
                            int rowNonAir = 0;
                            for (int dx = 0; dx < stride; dx++) {
                                int v = chunk.voxelAtWorldY(lxBase + dx, wy, neighborLz);
                                if (!VoxelSection.isAir(v)) {
                                    rowNonAir++;
                                    if (VoxelSection.isOpaque(v)) {
                                        opaqueCount++;
                                    }
                                }
                            }
                            if (!nonAirBroken) {
                                if (rowNonAir == stride) {
                                    contiguousNonAirRows++;
                                } else {
                                    nonAirBroken = true;
                                }
                            }
                        }
                        if (outNonAirRows != null) {
                            outNonAirRows[by * sizeX + bx] = (byte) contiguousNonAirRows;
                        }
                        if (contiguousNonAirRows == stride) {
                            outNonAirMask[by] |= bit;
                        }
                        if (opaqueCount == fullCell) {
                            outOpaqueMask[by] |= bit;
                        }
                    }
                }
            }
        }
    }

    private static void fillEdgeStripMaskX(
            VoxelChunkSnapshot[] edgeChunks,
            int neighborLx,
            int minWorldY,
            int sizeY,
            int sizeZ,
            int stride,
            long[] outOpaqueMask,
            long[] outNonAirMask,
            byte[] outNonAirRows) {
        int fullCell = stride * stride;
        boolean strideSectionAligned = (minWorldY & (stride - 1)) == 0;
        for (int bz = 0; bz < sizeZ; bz++) {
            int zStart = bz * stride;
            int cIdx = zStart >> 4;
            VoxelChunkSnapshot chunk = (cIdx >= 0 && cIdx < edgeChunks.length) ? edgeChunks[cIdx] : null;
            if (chunk == null || chunk.nonEmptySectionCount() == 0) {
                continue;
            }
            int lzBase = zStart & 15;
            long bit = 1L << bz;
            int lastSecY = Integer.MIN_VALUE;
            VoxelSection cachedSec = null;
            if (stride == 1) {
                for (int by = 0; by < sizeY; ) {
                    int wy = minWorldY + by;
                    int secY = wy >> 4;
                    if (secY != lastSecY) {
                        lastSecY = secY;
                        cachedSec = chunk.sectionAtY(secY);
                    }
                    int remInSec = Math.min(sizeY - by, 16 - (wy & 15));
                    if (cachedSec.isEmpty()) {
                        by += remInSec;
                        continue;
                    }
                    if (cachedSec.isUniform()) {
                        int uv = cachedSec.uniformValue();
                        if (!VoxelSection.isAir(uv)) {
                            boolean opaque = VoxelSection.isOpaque(uv);
                            for (int i = 0; i < remInSec; i++) {
                                outNonAirMask[by + i] |= bit;
                                if (opaque) {
                                    outOpaqueMask[by + i] |= bit;
                                }
                            }
                        }
                        by += remInSec;
                        continue;
                    }
                    int lyBase = wy & 15;
                    for (int i = 0; i < remInSec; i++) {
                        int v = cachedSec.get(neighborLx, lyBase + i, lzBase);
                        if (!VoxelSection.isAir(v)) {
                            outNonAirMask[by + i] |= bit;
                            if (VoxelSection.isOpaque(v)) {
                                outOpaqueMask[by + i] |= bit;
                            }
                        }
                    }
                    by += remInSec;
                }
            } else {
                for (int by = 0; by < sizeY; by++) {
                    int yStart = minWorldY + by * stride;
                    if (strideSectionAligned) {
                        int secY = yStart >> 4;
                        if (secY != lastSecY) {
                            lastSecY = secY;
                            cachedSec = chunk.sectionAtY(secY);
                        }
                        if (cachedSec.isEmpty()) {
                            continue;
                        }
                        if (cachedSec.isUniform()) {
                            int uv = cachedSec.uniformValue();
                            if (!VoxelSection.isAir(uv)) {
                                if (outNonAirRows != null) {
                                    outNonAirRows[by * sizeZ + bz] = (byte) stride;
                                }
                                outNonAirMask[by] |= bit;
                                if (VoxelSection.isOpaque(uv)) {
                                    outOpaqueMask[by] |= bit;
                                }
                            }
                            continue;
                        }
                        int lyBase = yStart & 15;
                        int opaqueCount = 0;
                        int contiguousNonAirRows = 0;
                        boolean nonAirBroken = false;
                        for (int dy = 0; dy < stride; dy++) {
                            int ly = lyBase + dy;
                            int rowNonAir = 0;
                            for (int dz = 0; dz < stride; dz++) {
                                int v = cachedSec.get(neighborLx, ly, lzBase + dz);
                                if (!VoxelSection.isAir(v)) {
                                    rowNonAir++;
                                    if (VoxelSection.isOpaque(v)) {
                                        opaqueCount++;
                                    }
                                }
                            }
                            if (!nonAirBroken) {
                                if (rowNonAir == stride) {
                                    contiguousNonAirRows++;
                                } else {
                                    nonAirBroken = true;
                                }
                            }
                        }
                        if (outNonAirRows != null) {
                            outNonAirRows[by * sizeZ + bz] = (byte) contiguousNonAirRows;
                        }
                        if (contiguousNonAirRows == stride) {
                            outNonAirMask[by] |= bit;
                        }
                        if (opaqueCount == fullCell) {
                            outOpaqueMask[by] |= bit;
                        }
                    } else {
                        int opaqueCount = 0;
                        int contiguousNonAirRows = 0;
                        boolean nonAirBroken = false;
                        for (int dy = 0; dy < stride; dy++) {
                            int wy = yStart + dy;
                            int rowNonAir = 0;
                            for (int dz = 0; dz < stride; dz++) {
                                int v = chunk.voxelAtWorldY(neighborLx, wy, lzBase + dz);
                                if (!VoxelSection.isAir(v)) {
                                    rowNonAir++;
                                    if (VoxelSection.isOpaque(v)) {
                                        opaqueCount++;
                                    }
                                }
                            }
                            if (!nonAirBroken) {
                                if (rowNonAir == stride) {
                                    contiguousNonAirRows++;
                                } else {
                                    nonAirBroken = true;
                                }
                            }
                        }
                        if (outNonAirRows != null) {
                            outNonAirRows[by * sizeZ + bz] = (byte) contiguousNonAirRows;
                        }
                        if (contiguousNonAirRows == stride) {
                            outNonAirMask[by] |= bit;
                        }
                        if (opaqueCount == fullCell) {
                            outOpaqueMask[by] |= bit;
                        }
                    }
                }
            }
        }
    }

    /**
     * Builds and packs a {@code 4x4}-chunk tile mesh from a 1x volume downsampled to {@code stride}.
     */
    public static MeshResult buildTileMesh(
            VoxelMipDownsampler.VoxelVolume volume1x,
            CanonicalPalette blockPalette,
            CanonicalPalette biomePalette,
            ColorResolver colorResolver,
            int minBuildHeight,
            int stride,
            ByteBuffer vertexOut,
            ByteBuffer indexOut) {
        return buildTileMesh(
                volume1x, blockPalette, biomePalette, colorResolver,
                minBuildHeight, stride, null, vertexOut, indexOut);
    }

    /**
     * Builds and packs a {@code 4x4}-chunk tile mesh with optional neighbor border culling masks.
     */
    public static MeshResult buildTileMesh(
            VoxelMipDownsampler.VoxelVolume volume1x,
            CanonicalPalette blockPalette,
            CanonicalPalette biomePalette,
            ColorResolver colorResolver,
            int minBuildHeight,
            int stride,
            TileBorderMasks borderMasks,
            ByteBuffer vertexOut,
            ByteBuffer indexOut) {
        Objects.requireNonNull(volume1x, "volume1x");
        if (stride != 1 && stride != 2 && stride != 4 && stride != 8 && stride != 16) {
            throw new IllegalArgumentException("Unsupported LOD stride: " + stride);
        }
        VoxelMipDownsampler.VoxelVolume grid = VoxelMipDownsampler.downsample(volume1x, stride);
        return buildTileMeshFromGrid(
                volume1x, grid, null, blockPalette, biomePalette, colorResolver,
                minBuildHeight, borderMasks, stride >= 8, vertexOut, indexOut);
    }

    /**
     * Builds and packs a tile mesh directly from a pre-downsampled coarse {@link VoxelMipDownsampler.VoxelVolume}
     * and optional precomputed {@code waterTopDrops} (zero 1x volume needed when {@code stride >= 2}, and {@code indexOut}
     * may be {@code null} when rendering via the shared static Quad IBO).
     */
    public static MeshResult buildTileMeshFromGrid(
            VoxelMipDownsampler.VoxelVolume grid,
            byte[] precomputedWaterDrops,
            CanonicalPalette blockPalette,
            CanonicalPalette biomePalette,
            ColorResolver colorResolver,
            int minBuildHeight,
            TileBorderMasks borderMasks,
            ByteBuffer vertexOut,
            ByteBuffer indexOut) {
        return buildTileMeshFromGrid(
                null, grid, precomputedWaterDrops, blockPalette, biomePalette, colorResolver,
                minBuildHeight, borderMasks, grid.stride() >= 8, vertexOut, indexOut);
    }

    /**
     * Builds and packs a tile mesh with explicit control over cross-chunk/cross-section greedy merging
     * (enabled for distant tiles guaranteed to be outside vanilla masking range -> 3x-16x fewer triangles!).
     */
    public static MeshResult buildTileMeshFromGrid(
            VoxelMipDownsampler.VoxelVolume grid,
            byte[] precomputedWaterDrops,
            CanonicalPalette blockPalette,
            CanonicalPalette biomePalette,
            ColorResolver colorResolver,
            int minBuildHeight,
            TileBorderMasks borderMasks,
            boolean crossChunkMerge,
            ByteBuffer vertexOut,
            ByteBuffer indexOut) {
        return buildTileMeshFromGrid(
                null, grid, precomputedWaterDrops, blockPalette, biomePalette, colorResolver,
                minBuildHeight, borderMasks, crossChunkMerge, vertexOut, indexOut);
    }

    private static MeshResult buildTileMeshFromGrid(
            VoxelMipDownsampler.VoxelVolume volume1xOrNull,
            VoxelMipDownsampler.VoxelVolume grid,
            byte[] precomputedWaterDrops,
            CanonicalPalette blockPalette,
            CanonicalPalette biomePalette,
            ColorResolver colorResolver,
            int minBuildHeight,
            TileBorderMasks borderMasks,
            boolean crossChunkMerge,
            ByteBuffer vertexOut,
            ByteBuffer indexOut) {
        Objects.requireNonNull(grid, "grid");
        Objects.requireNonNull(blockPalette, "blockPalette");
        Objects.requireNonNull(biomePalette, "biomePalette");
        Objects.requireNonNull(colorResolver, "colorResolver");
        Objects.requireNonNull(vertexOut, "vertexOut");

        int stride = grid.stride();
        int sizeX = grid.sizeX();
        int sizeY = grid.sizeY();
        int sizeZ = grid.sizeZ();
        int minWorldY = grid.minWorldY();

        MesherScratch scratch = THREAD_SCRATCH.get();
        TileMaterialCache matCache = scratch.prepareMaterialCache(blockPalette, biomePalette, colorResolver);

        // Precompute topmost sky-facing opaque & water column tints for smooth 3x3 biome blend
        // Y-outer sequential scan hits L1 cache linearly instead of striding 16 KB per inner iteration!
        int xzCount = sizeX * sizeZ;
        int[] opaqueRawTint = scratch.ensureOpaqueRawTint(xzCount);
        int[] waterRawTint = scratch.ensureWaterRawTint(xzCount);
        int[] topOpaqueY = scratch.ensureTopOpaqueY(xzCount);
        Arrays.fill(opaqueRawTint, 0, xzCount, -1);
        Arrays.fill(waterRawTint, 0, xzCount, -1);
        Arrays.fill(topOpaqueY, 0, xzCount, -1);

        int[] voxels = grid.voxels();
        int maxNonAirY = -1;
        int remainingCols = xzCount;

        for (int y = sizeY - 1; y >= 0 && remainingCols > 0; y--) {
            int yBase = y * xzCount;
            for (int xzIdx = 0; xzIdx < xzCount; xzIdx++) {
                if (topOpaqueY[xzIdx] >= 0) {
                    continue;
                }
                int v = voxels[yBase + xzIdx];
                if (VoxelSection.isAir(v)) {
                    continue;
                }
                if (y > maxNonAirY) {
                    maxNonAirY = y;
                }
                int blkId = VoxelSection.blockId(v);
                int bioId = VoxelSection.biomeId(v);
                if (VoxelSection.isWater(v)) {
                    if (waterRawTint[xzIdx] < 0) {
                        waterRawTint[xzIdx] = matCache.tint(blkId, bioId, true, NORMAL_POS_Y);
                    }
                } else if (!matCache.cutoutCross(blkId) && (stride > 1 || matCache.subBlockDrop(blkId) == 0)) {
                    topOpaqueY[xzIdx] = y;
                    remainingCols--;
                    int tint = matCache.tint(blkId, bioId, false, NORMAL_POS_Y);
                    if (tint != 0xFFFFFF) {
                        opaqueRawTint[xzIdx] = tint;
                    }
                }
            }
        }

        if (maxNonAirY < 0) {
            return new MeshResult(0, 0, 0, false, minWorldY, minWorldY);
        }

        // Conservative airtight solid terrain horizon Y: only set when EVERY column in the 64x64 tile is
        // continuously solid from the tile bottom (y=0) up to solidTopY, so floating islands & sky arches
        // with open air gaps underneath NEVER falsely occlude distant terrain visible below them!
        int solidHorizonY = Integer.MIN_VALUE;
        if (remainingCols == 0) {
            int minTop = Integer.MAX_VALUE;
            for (int i = 0; i < xzCount; i++) {
                if (topOpaqueY[i] < minTop) {
                    minTop = topOpaqueY[i];
                }
            }
            int airtightTop = -1;
            for (int y = 0; y <= minTop; y++) {
                int yBase = y * xzCount;
                boolean layerAirtight = true;
                for (int xzIdx = 0; xzIdx < xzCount; xzIdx++) {
                    int v = voxels[yBase + xzIdx];
                    if (VoxelSection.isAir(v) || VoxelSection.isWater(v)) {
                        layerAirtight = false;
                        break;
                    }
                    int blkId = VoxelSection.blockId(v);
                    if (matCache.cutoutCross(blkId) || (stride == 1 && matCache.subBlockDrop(blkId) > 0)) {
                        layerAirtight = false;
                        break;
                    }
                }
                if (!layerAirtight) {
                    break;
                }
                airtightTop = y;
            }
            if (airtightTop >= 0) {
                solidHorizonY = minWorldY + airtightTop * stride;
            }
        }

        Emitter emitter = new Emitter(vertexOut, indexOut, minBuildHeight, Integer.numberOfTrailingZeros(stride));
        int activeSizeY = maxNonAirY + 1;
        int maxSlice = Math.max(xzCount, Math.max(sizeX, sizeZ) * activeSizeY);
        scratch.ensureSliceCapacity(maxSlice);
        if (scratch.metaDirty) {
            scratch.clearMeta(scratch.meta.length);
        }
        // Mark dirty BEFORE entering passes so any mid-slice overflow or runtime exception forces cleanup on next tile
        scratch.metaDirty = true;

        int[] opaqueDirQuads = new int[DIR_BUCKET_COUNT];
        int[] waterDirQuads = new int[WATER_BUCKET_COUNT];

        // Pass 1: Build opaque/water/nonAir bitmasks in one pass + emit all 6 opaque face buckets
        if (!meshOpaqueFaces(
                grid, activeSizeY, matCache,
                opaqueRawTint, topOpaqueY, minBuildHeight, minWorldY, stride, borderMasks,
                crossChunkMerge, opaqueDirQuads, emitter, scratch)) {
            return emitter.overflowResult(emitter.indexCount());
        }

        int opaqueIndexCount = emitter.indexCount();

        // Pass 1.5: Cutout 2-quad crossed grass, flowers, ferns, crops & bushes (alpha-tested pass, zero Early-Z hit on terrain!)
        if (scratch.hasAnyCutout && !meshCutoutCrossFlora(
                grid, activeSizeY, matCache, minBuildHeight, minWorldY, stride, crossChunkMerge, emitter, scratch)) {
            return emitter.overflowResult(opaqueIndexCount);
        }
        int cutoutIndexCount = emitter.indexCount() - opaqueIndexCount;

        // Pass 2: Translucent water surface (+Y) and greedy-meshed exposed vertical water edges (+Z, -Z, +X, -X)
        if (scratch.hasAnyWater && !meshWaterFaces(
                volume1xOrNull, precomputedWaterDrops, grid, activeSizeY, matCache,
                waterRawTint, minBuildHeight, minWorldY, stride, borderMasks,
                crossChunkMerge, waterDirQuads, emitter, scratch)) {
            return emitter.overflowResult(opaqueIndexCount);
        }

        scratch.metaDirty = false;
        return emitter.successResult(opaqueIndexCount, cutoutIndexCount, solidHorizonY, opaqueDirQuads, waterDirQuads);
    }

    private static boolean meshOpaqueFaces(
            VoxelMipDownsampler.VoxelVolume grid,
            int activeSizeY,
            TileMaterialCache matCache,
            int[] opaqueRawTint,
            int[] topOpaqueY,
            int minBuildHeight,
            int minWorldY,
            int stride,
            TileBorderMasks borderMasks,
            boolean crossChunkMerge,
            int[] opaqueDirQuads,
            Emitter emitter,
            MesherScratch scratch) {
        int sizeX = grid.sizeX();
        int sizeZ = grid.sizeZ();
        int planeStride = sizeX * sizeZ;
        int[] voxels = grid.voxels();

        // Build L1-cache-resident 64-bit X-row bitmasks for opaque, full-height solid occluders, water, and non-air in ONE pass.
        // At stride == 1, low-profile flora (grass, flowers, petals, crops with subBlockDrop > 0) sits in opaqueBits for meshing
        // but NOT in solidOccluderBits so it never punches holes in adjacent full blocks or casts dark AO shadow rings on plains!
        int rowCount = activeSizeY * sizeZ;
        long[] opaqueBits = scratch.ensureOpaqueBits(rowCount);
        long[] solidOccluderBits = scratch.ensureSolidOccluderBits(rowCount);
        long[] cutoutBits = scratch.ensureCutoutBits(rowCount);
        long[] waterBits = scratch.ensureWaterBits(rowCount);
        long[] nonAirBits = scratch.ensureNonAirBits(rowCount);
        boolean checkSubDrop = (stride == 1);
        boolean anyWater = false;
        boolean anyCutout = false;
        for (int y = 0; y < activeSizeY; y++) {
            int yBase = y * planeStride;
            int rowIdxBase = y * sizeZ;
            for (int z = 0; z < sizeZ; z++) {
                int zOff = yBase + z * sizeX;
                long oBits = 0L;
                long sBits = 0L;
                long cBits = 0L;
                long wBits = 0L;
                for (int x = 0; x < sizeX; x++) {
                    int v = voxels[zOff + x];
                    if (v != 0 && !VoxelSection.isAir(v)) {
                        long bit = 1L << x;
                        if (VoxelSection.isWater(v)) {
                            wBits |= bit;
                            anyWater = true;
                        } else {
                            int bId = VoxelSection.blockId(v);
                            if (matCache.cutoutCross(bId)) {
                                cBits |= bit;
                                anyCutout = true;
                            } else {
                                oBits |= bit;
                                if (!checkSubDrop || matCache.subBlockDrop(bId) == 0) {
                                    sBits |= bit;
                                }
                            }
                        }
                    }
                }
                int rIdx = rowIdxBase + z;
                opaqueBits[rIdx] = oBits;
                solidOccluderBits[rIdx] = sBits;
                cutoutBits[rIdx] = cBits;
                waterBits[rIdx] = wBits;
                nonAirBits[rIdx] = oBits | wBits;
            }
        }
        scratch.hasAnyWater = anyWater;
        scratch.hasAnyCutout = anyCutout;

        long[] visX = scratch.ensureVisX(rowCount);

        // Emit in exact VBO bucket order: +Y (0), +Z (1), +X (2), -Z (3), -X (4), -Y (5)
        int qBefore = emitter.quadCount();
        if (!meshOpaqueHorizDir(true, grid, activeSizeY, opaqueBits, solidOccluderBits, matCache, opaqueRawTint, topOpaqueY,
                minBuildHeight, minWorldY, stride, crossChunkMerge, emitter, scratch)) {
            return false;
        }
        opaqueDirQuads[BUCKET_POS_Y] = emitter.quadCount() - qBefore;

        qBefore = emitter.quadCount();
        if (!meshOpaqueZDir(true, grid, activeSizeY, opaqueBits, solidOccluderBits, matCache, minBuildHeight, minWorldY, stride,
                borderMasks != null ? borderMasks.posZ() : null, crossChunkMerge, emitter, scratch)) {
            return false;
        }
        opaqueDirQuads[BUCKET_POS_Z] = emitter.quadCount() - qBefore;

        qBefore = emitter.quadCount();
        if (!meshOpaqueXDir(true, grid, activeSizeY, opaqueBits, solidOccluderBits, visX, matCache, minBuildHeight, minWorldY, stride,
                borderMasks != null ? borderMasks.posX() : null, crossChunkMerge, emitter, scratch)) {
            return false;
        }
        opaqueDirQuads[BUCKET_POS_X] = emitter.quadCount() - qBefore;

        qBefore = emitter.quadCount();
        if (!meshOpaqueZDir(false, grid, activeSizeY, opaqueBits, solidOccluderBits, matCache, minBuildHeight, minWorldY, stride,
                borderMasks != null ? borderMasks.negZ() : null, crossChunkMerge, emitter, scratch)) {
            return false;
        }
        opaqueDirQuads[BUCKET_NEG_Z] = emitter.quadCount() - qBefore;

        qBefore = emitter.quadCount();
        if (!meshOpaqueXDir(false, grid, activeSizeY, opaqueBits, solidOccluderBits, visX, matCache, minBuildHeight, minWorldY, stride,
                borderMasks != null ? borderMasks.negX() : null, crossChunkMerge, emitter, scratch)) {
            return false;
        }
        opaqueDirQuads[BUCKET_NEG_X] = emitter.quadCount() - qBefore;

        qBefore = emitter.quadCount();
        if (!meshOpaqueHorizDir(false, grid, activeSizeY, opaqueBits, solidOccluderBits, matCache, opaqueRawTint, topOpaqueY,
                minBuildHeight, minWorldY, stride, crossChunkMerge, emitter, scratch)) {
            return false;
        }
        opaqueDirQuads[BUCKET_NEG_Y] = emitter.quadCount() - qBefore;

        return true;
    }

    /**
     * Emits ultra-compact 2-quad crossed X-planes ({@code NORMAL_CROSS_A} &amp; {@code NORMAL_CROSS_B}) for upright
     * alpha-cutout flora (short/tall grass, ferns, flowers, crops, bushes, saplings) — 2.5x less geometry than 5-face
     * cubes and authentic Minecraft silhouettes across LOD0..LOD2!
     */
    private static boolean meshCutoutCrossFlora(
            VoxelMipDownsampler.VoxelVolume grid,
            int activeSizeY,
            TileMaterialCache matCache,
            int minBuildHeight,
            int minWorldY,
            int stride,
            boolean crossChunkMerge,
            Emitter emitter,
            MesherScratch scratch) {
        if (stride > 4) {
            return true; // Past stride 4, distant horizon uses baked terrain/canopy colors
        }
        int sizeX = grid.sizeX();
        int sizeZ = grid.sizeZ();
        int planeStride = sizeX * sizeZ;
        int[] voxels = grid.voxels();
        long[] cutoutBits = scratch.cutoutBits;

        for (int y = 0; y < activeSizeY; y++) {
            int worldYBase = minWorldY + y * stride;
            int secIdx = crossChunkMerge ? 0 : clampSectionIndex((worldYBase - minBuildHeight) >> 4);
            int yBase = y * planeStride;
            int rowIdxBase = y * sizeZ;
            for (int z = 0; z < sizeZ; z++) {
                long cBits = cutoutBits[rowIdxBase + z];
                if (cBits == 0L) {
                    continue;
                }
                int zOff = z * sizeX;
                int lcz = crossChunkMerge ? 0 : clampChunkLocal((z * stride) >> 4);
                int worldZ = z * stride;
                while (cBits != 0L) {
                    int x = Long.numberOfTrailingZeros(cBits);
                    cBits &= (cBits - 1L);
                    int v = voxels[yBase + zOff + x];
                    int blockId = VoxelSection.blockId(v);
                    int biomeId = VoxelSection.biomeId(v);
                    int texLayer = matCache.texLayer(blockId, false, NORMAL_POS_Z);
                    int tint = matCache.tint(blockId, biomeId, false, NORMAL_POS_Z);
                    int rough = matCache.roughness(blockId, false, NORMAL_POS_Z);
                    int sky = VoxelSection.skyLight(v);
                    int blk = VoxelSection.blockLight(v);
                    int lcx = crossChunkMerge ? 0 : clampChunkLocal((x * stride) >> 4);
                    int flags = packFlags(FLAG_FOLIAGE, texLayer, rough, sky, blk);
                    int subDrop = (stride == 1) ? matCache.subBlockDrop(blockId) : 0;
                    int wx = x * stride;

                    if (!emitter.emitCrossPair(wx, worldYBase, worldZ, stride, lcx, lcz, secIdx, tint, flags, subDrop)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean meshOpaqueHorizDir(
            boolean isTop,
            VoxelMipDownsampler.VoxelVolume grid,
            int activeSizeY,
            long[] opaqueBits,
            long[] solidOccluderBits,
            TileMaterialCache matCache,
            int[] opaqueRawTint,
            int[] topOpaqueY,
            int minBuildHeight,
            int minWorldY,
            int stride,
            boolean crossChunkMerge,
            Emitter emitter,
            MesherScratch scratch) {
        int sizeX = grid.sizeX();
        int sizeZ = grid.sizeZ();
        int planeStride = sizeX * sizeZ;
        int[] voxels = grid.voxels();
        int normalIdx = isTop ? NORMAL_POS_Y : NORMAL_NEG_Y;
        int nyOffset = isTop ? 1 : -1;

        for (int y = 0; y < activeSizeY; y++) {
            int worldYBase = minWorldY + y * stride;
            if (!isTop && worldYBase <= minBuildHeight) {
                continue; // Bedrock bottom face at minBuildHeight is invisible
            }
            int ny = y + nyOffset;
            boolean nyInBounds = ny >= 0 && ny < activeSizeY;
            int yBase = y * planeStride;
            int nyBase = ny * planeStride;
            int rowIdxBase = y * sizeZ;
            int nyRowIdxBase = ny * sizeZ;
            int secIdx = crossChunkMerge ? 0 : clampSectionIndex((worldYBase - minBuildHeight) >> 4);
            int minZ = sizeZ;
            int maxZ = -1;

            for (int z = 0; z < sizeZ; z++) {
                long rowBits = opaqueBits[rowIdxBase + z];
                if (rowBits == 0L) {
                    continue;
                }
                long nBits = nyInBounds ? solidOccluderBits[nyRowIdxBase + z] : 0L;
                long vis = rowBits & ~nBits;
                if (vis == 0L) {
                    continue;
                }
                int zOff = z * sizeX;
                int lcz = crossChunkMerge ? 0 : clampChunkLocal((z * stride) >> 4);

                long rPrev = 0L;
                long rCurr = 0L;
                long rNext = 0L;
                boolean hasAoOccluders = false;
                if (nyInBounds) {
                    rPrev = (z > 0) ? solidOccluderBits[nyRowIdxBase + z - 1] : 0L;
                    rCurr = nBits;
                    rNext = (z + 1 < sizeZ) ? solidOccluderBits[nyRowIdxBase + z + 1] : 0L;
                    hasAoOccluders = (rPrev | rCurr | rNext) != 0L;
                }

                if (z < minZ) minZ = z;
                if (z > maxZ) maxZ = z;

                while (vis != 0L) {
                    int x = Long.numberOfTrailingZeros(vis);
                    vis &= (vis - 1L);

                    int v = voxels[yBase + zOff + x];
                    int neighbor = nyInBounds ? voxels[nyBase + zOff + x] : 0;

                    int ao4 = 0;
                    if (hasAoOccluders) {
                        long xmBit = (x > 0) ? (1L << (x - 1)) : 0L;
                        long xBit = 1L << x;
                        long xpBit = (x + 1 < sizeX) ? (1L << (x + 1)) : 0L;
                        int sXm = (rCurr & xmBit) != 0L ? 1 : 0;
                        int sXp = (rCurr & xpBit) != 0L ? 1 : 0;
                        int sZm = (rPrev & xBit) != 0L ? 1 : 0;
                        int sZp = (rNext & xBit) != 0L ? 1 : 0;
                        int cMM = (rPrev & xmBit) != 0L ? 1 : 0;
                        int cMP = (rNext & xmBit) != 0L ? 1 : 0;
                        int cPM = (rPrev & xpBit) != 0L ? 1 : 0;
                        int cPP = (rNext & xpBit) != 0L ? 1 : 0;
                        int aoMM = (sXm & sZm) != 0 ? 3 : (sXm + sZm + cMM);
                        int aoMP = (sXm & sZp) != 0 ? 3 : (sXm + sZp + cMP);
                        int aoPP = (sXp & sZp) != 0 ? 3 : (sXp + sZp + cPP);
                        int aoPM = (sXp & sZm) != 0 ? 3 : (sXp + sZm + cPM);
                        ao4 = isTop ? packAo4(aoMM, aoMP, aoPP, aoPM) : packAo4(aoMM, aoPM, aoPP, aoMP);
                    }

                    int blockId = VoxelSection.blockId(v);
                    int biomeId = VoxelSection.biomeId(v);
                    int texLayer = matCache.texLayer(blockId, false, normalIdx);
                    int rawTint = matCache.tint(blockId, biomeId, false, normalIdx);
                    int tint = (isTop && y == topOpaqueY[zOff + x] && rawTint != 0xFFFFFF)
                            ? blend3x3Tint(opaqueRawTint, sizeX, sizeZ, x, z, rawTint)
                            : rawTint;
                    int rough = matCache.roughness(blockId, false, normalIdx);
                    int sky = (!VoxelSection.isAir(neighbor)) ? VoxelSection.skyLight(neighbor) : VoxelSection.skyLight(v);
                    int blk = (!VoxelSection.isAir(neighbor))
                            ? Math.max(VoxelSection.blockLight(v), VoxelSection.blockLight(neighbor))
                            : VoxelSection.blockLight(v);

                    int lcx = crossChunkMerge ? 0 : clampChunkLocal((x * stride) >> 4);
                    int baseFlags = matCache.foliage(blockId) ? FLAG_FOLIAGE : 0;
                    int subDrop = (isTop && stride == 1) ? matCache.subBlockDrop(blockId) : 0;

                    int idx = zOff + x;
                    scratch.meta[idx] = packSliceMeta(ao4, baseFlags, sky, blk, secIdx, lcx, lcz);
                    scratch.tex[idx] = (texLayer & 0x7FF) | ((rough & 0xF) << 12) | ((subDrop & 0xF) << 16);
                    scratch.tint[idx] = tint & 0xFFFFFF;
                }
            }
            if (maxZ >= minZ && !greedyEmitHoriz(
                    scratch, sizeX, minZ, maxZ, isTop, worldYBase, stride, emitter)) {
                return false;
            }
        }
        return true;
    }

    private static boolean meshOpaqueZDir(
            boolean isPosZ,
            VoxelMipDownsampler.VoxelVolume grid,
            int activeSizeY,
            long[] opaqueBits,
            long[] solidOccluderBits,
            TileMaterialCache matCache,
            int minBuildHeight,
            int minWorldY,
            int stride,
            long[] outerZMask,
            boolean crossChunkMerge,
            Emitter emitter,
            MesherScratch scratch) {
        int sizeX = grid.sizeX();
        int sizeZ = grid.sizeZ();
        int planeStride = sizeX * sizeZ;
        int[] voxels = grid.voxels();
        int normalIdx = isPosZ ? NORMAL_POS_Z : NORMAL_NEG_Z;
        int nzOffset = isPosZ ? 1 : -1;

        for (int z = 0; z < sizeZ; z++) {
            int minY = activeSizeY;
            int maxY = -1;
            int az = z + nzOffset;
            boolean azInBounds = az >= 0 && az < sizeZ;
            int zOff = z * sizeX;
            int azOff = az * sizeX;
            int lcz = crossChunkMerge ? 0 : clampChunkLocal((z * stride) >> 4);

            for (int y = 0; y < activeSizeY; y++) {
                int rowIdxBase = y * sizeZ;
                long rowBits = opaqueBits[rowIdxBase + z];
                if (rowBits == 0L) {
                    continue;
                }
                long nBits = azInBounds
                        ? solidOccluderBits[rowIdxBase + az]
                        : ((outerZMask != null && y < outerZMask.length) ? outerZMask[y] : 0L);
                long vis = rowBits & ~nBits;
                if (vis == 0L) {
                    continue;
                }

                int worldYBase = minWorldY + y * stride;
                int secIdx = crossChunkMerge ? 0 : clampSectionIndex((worldYBase - minBuildHeight) >> 4);
                int yBase = y * planeStride;
                int rowZ = yBase + zOff;
                int rowAz = yBase + azOff;
                int sliceRow = y * sizeX;

                long rBelow = 0L;
                long rCurr = 0L;
                long rAbove = 0L;
                boolean hasAoOccluders = false;
                if (azInBounds) {
                    rBelow = (y > 0) ? solidOccluderBits[(y - 1) * sizeZ + az] : 0L;
                    rCurr = nBits;
                    rAbove = (y + 1 < activeSizeY) ? solidOccluderBits[(y + 1) * sizeZ + az] : 0L;
                    hasAoOccluders = (rBelow | rCurr | rAbove) != 0L;
                }

                while (vis != 0L) {
                    int x = Long.numberOfTrailingZeros(vis);
                    vis &= (vis - 1L);

                    int v = voxels[rowZ + x];
                    int neighbor = azInBounds ? voxels[rowAz + x] : 0;
                    int blockId = VoxelSection.blockId(v);
                    int subDrop = (stride == 1) ? matCache.subBlockDrop(blockId) : 0;
                    // Cull internal side faces between adjacent equal/taller solid sub-blocks (never cull against alpha-cutout cross flora!)
                    if (subDrop > 0 && !VoxelSection.isAir(neighbor) && !VoxelSection.isWater(neighbor)
                            && !matCache.cutoutCross(VoxelSection.blockId(neighbor))
                            && matCache.subBlockDrop(VoxelSection.blockId(neighbor)) <= subDrop) {
                        continue;
                    }
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;

                    int ao4 = 0;
                    if (hasAoOccluders && subDrop == 0) {
                        long xmBit = (x > 0) ? (1L << (x - 1)) : 0L;
                        long xBit = 1L << x;
                        long xpBit = (x + 1 < sizeX) ? (1L << (x + 1)) : 0L;
                        int sXm = (rCurr & xmBit) != 0L ? 1 : 0;
                        int sXp = (rCurr & xpBit) != 0L ? 1 : 0;
                        int sYm = (rBelow & xBit) != 0L ? 1 : 0;
                        int sYp = (rAbove & xBit) != 0L ? 1 : 0;
                        int cMP = (rAbove & xmBit) != 0L ? 1 : 0;
                        int cMM = (rBelow & xmBit) != 0L ? 1 : 0;
                        int cPM = (rBelow & xpBit) != 0L ? 1 : 0;
                        int cPP = (rAbove & xpBit) != 0L ? 1 : 0;
                        int aoMP = (sXm & sYp) != 0 ? 3 : (sXm + sYp + cMP);
                        int aoMM = (sXm & sYm) != 0 ? 3 : (sXm + sYm + cMM);
                        int aoPM = (sXp & sYm) != 0 ? 3 : (sXp + sYm + cPM);
                        int aoPP = (sXp & sYp) != 0 ? 3 : (sXp + sYp + cPP);
                        ao4 = isPosZ ? packAo4(aoMP, aoMM, aoPM, aoPP) : packAo4(aoPP, aoPM, aoMM, aoMP);
                    }

                    int biomeId = VoxelSection.biomeId(v);
                    int texLayer = matCache.texLayer(blockId, false, normalIdx);
                    int tint = matCache.tint(blockId, biomeId, false, normalIdx);
                    int rough = matCache.roughness(blockId, false, normalIdx);
                    boolean grassOverhang = matCache.grassOverlaySide(blockId);
                    int sky = (!VoxelSection.isAir(neighbor)) ? VoxelSection.skyLight(neighbor) : VoxelSection.skyLight(v);
                    int blk = (!VoxelSection.isAir(neighbor))
                            ? Math.max(VoxelSection.blockLight(v), VoxelSection.blockLight(neighbor))
                            : VoxelSection.blockLight(v);

                    int lcx = crossChunkMerge ? 0 : clampChunkLocal((x * stride) >> 4);
                    int baseFlags = (grassOverhang ? FLAG_GRASS_SIDE : 0)
                            | (matCache.foliage(blockId) ? FLAG_FOLIAGE : 0);

                    int idx = sliceRow + x;
                    scratch.meta[idx] = packSliceMeta(ao4, baseFlags, sky, blk, secIdx, lcx, lcz);
                    scratch.tex[idx] = (texLayer & 0x7FF) | ((rough & 0xF) << 12) | ((subDrop & 0xF) << 16);
                    scratch.tint[idx] = tint & 0xFFFFFF;
                }
            }
            if (maxY >= minY && !greedyEmitZSide(
                    scratch, sizeX, minY, maxY, isPosZ, z, minWorldY, stride, emitter)) {
                return false;
            }
        }
        return true;
    }

    private static boolean meshOpaqueXDir(
            boolean isPosX,
            VoxelMipDownsampler.VoxelVolume grid,
            int activeSizeY,
            long[] opaqueBits,
            long[] solidOccluderBits,
            long[] visX,
            TileMaterialCache matCache,
            int minBuildHeight,
            int minWorldY,
            int stride,
            long[] edgeMaskArr,
            boolean crossChunkMerge,
            Emitter emitter,
            MesherScratch scratch) {
        int sizeX = grid.sizeX();
        int sizeZ = grid.sizeZ();
        int planeStride = sizeX * sizeZ;
        int[] voxels = grid.voxels();
        int normalIdx = isPosX ? NORMAL_POS_X : NORMAL_NEG_X;
        int nxOffset = isPosX ? 1 : -1;
        long posXEdgeBit = 1L << (sizeX - 1);
        long[] visXRowMask = scratch.ensureVisXRowMask(activeSizeY);

        long activeXMask = 0L;
        if (isPosX) {
            for (int y = 0; y < activeSizeY; y++) {
                long edgeMask = (edgeMaskArr != null && y < edgeMaskArr.length) ? edgeMaskArr[y] : 0L;
                int rowBase = y * sizeZ;
                long rowOr = 0L;
                for (int z = 0; z < sizeZ; z++) {
                    int idx = rowBase + z;
                    long m = opaqueBits[idx] & ~(solidOccluderBits[idx] >>> 1);
                    if ((edgeMask & (1L << z)) != 0L) {
                        m &= ~posXEdgeBit;
                    }
                    visX[idx] = m;
                    rowOr |= m;
                }
                visXRowMask[y] = rowOr;
                activeXMask |= rowOr;
            }
        } else {
            for (int y = 0; y < activeSizeY; y++) {
                long edgeMask = (edgeMaskArr != null && y < edgeMaskArr.length) ? edgeMaskArr[y] : 0L;
                int rowBase = y * sizeZ;
                long rowOr = 0L;
                for (int z = 0; z < sizeZ; z++) {
                    int idx = rowBase + z;
                    long m = opaqueBits[idx] & ~(solidOccluderBits[idx] << 1);
                    if ((edgeMask & (1L << z)) != 0L) {
                        m &= ~1L;
                    }
                    visX[idx] = m;
                    rowOr |= m;
                }
                visXRowMask[y] = rowOr;
                activeXMask |= rowOr;
            }
        }

        while (activeXMask != 0L) {
            int x = Long.numberOfTrailingZeros(activeXMask);
            activeXMask &= (activeXMask - 1L);
            long bit = 1L << x;

            int minY = activeSizeY;
            int maxY = -1;
            int ax = x + nxOffset;
            boolean axInBounds = ax >= 0 && ax < sizeX;
            long axBit = axInBounds ? (1L << ax) : 0L;
            int lcx = crossChunkMerge ? 0 : clampChunkLocal((x * stride) >> 4);

            for (int y = 0; y < activeSizeY; y++) {
                if ((visXRowMask[y] & bit) == 0L) {
                    continue;
                }
                int worldYBase = minWorldY + y * stride;
                int secIdx = crossChunkMerge ? 0 : clampSectionIndex((worldYBase - minBuildHeight) >> 4);
                int yBase = y * planeStride;
                int rowIdxBase = y * sizeZ;
                int sliceRow = y * sizeZ;
                boolean hasBelow = y > 0;
                boolean hasAbove = y + 1 < activeSizeY;
                int rowBelowBase = (y - 1) * sizeZ;
                int rowAboveBase = (y + 1) * sizeZ;

                for (int z = 0; z < sizeZ; z++) {
                    if ((visX[rowIdxBase + z] & bit) == 0L) {
                        continue;
                    }
                    int zBase = yBase + z * sizeX;
                    int v = voxels[zBase + x];
                    int neighbor = axInBounds ? voxels[zBase + ax] : 0;
                    int blockId = VoxelSection.blockId(v);
                    int subDrop = (stride == 1) ? matCache.subBlockDrop(blockId) : 0;
                    // Cull internal side faces between adjacent equal/taller solid sub-blocks (never cull against alpha-cutout cross flora!)
                    if (subDrop > 0 && !VoxelSection.isAir(neighbor) && !VoxelSection.isWater(neighbor)
                            && !matCache.cutoutCross(VoxelSection.blockId(neighbor))
                            && matCache.subBlockDrop(VoxelSection.blockId(neighbor)) <= subDrop) {
                        continue;
                    }
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;

                    int ao4 = 0;
                    if (axInBounds && subDrop == 0) {
                        boolean hasZm = z > 0;
                        boolean hasZp = z + 1 < sizeZ;
                        int sZm = (hasZm && (solidOccluderBits[rowIdxBase + z - 1] & axBit) != 0L) ? 1 : 0;
                        int sZp = (hasZp && (solidOccluderBits[rowIdxBase + z + 1] & axBit) != 0L) ? 1 : 0;
                        int sYm = (hasBelow && (solidOccluderBits[rowBelowBase + z] & axBit) != 0L) ? 1 : 0;
                        int sYp = (hasAbove && (solidOccluderBits[rowAboveBase + z] & axBit) != 0L) ? 1 : 0;
                        int cMP = (hasZm && hasAbove && (solidOccluderBits[rowAboveBase + z - 1] & axBit) != 0L) ? 1 : 0;
                        int cMM = (hasZm && hasBelow && (solidOccluderBits[rowBelowBase + z - 1] & axBit) != 0L) ? 1 : 0;
                        int cPM = (hasZp && hasBelow && (solidOccluderBits[rowBelowBase + z + 1] & axBit) != 0L) ? 1 : 0;
                        int cPP = (hasZp && hasAbove && (solidOccluderBits[rowAboveBase + z + 1] & axBit) != 0L) ? 1 : 0;
                        int aoMP = (sZm & sYp) != 0 ? 3 : (sZm + sYp + cMP);
                        int aoMM = (sZm & sYm) != 0 ? 3 : (sZm + sYm + cMM);
                        int aoPM = (sZp & sYm) != 0 ? 3 : (sZp + sYm + cPM);
                        int aoPP = (sZp & sYp) != 0 ? 3 : (sZp + sYp + cPP);
                        ao4 = isPosX ? packAo4(aoPP, aoPM, aoMM, aoMP) : packAo4(aoMP, aoMM, aoPM, aoPP);
                    }

                    int biomeId = VoxelSection.biomeId(v);
                    int texLayer = matCache.texLayer(blockId, false, normalIdx);
                    int tint = matCache.tint(blockId, biomeId, false, normalIdx);
                    int rough = matCache.roughness(blockId, false, normalIdx);
                    boolean grassOverhang = matCache.grassOverlaySide(blockId);
                    int sky = (!VoxelSection.isAir(neighbor)) ? VoxelSection.skyLight(neighbor) : VoxelSection.skyLight(v);
                    int blk = (!VoxelSection.isAir(neighbor))
                            ? Math.max(VoxelSection.blockLight(v), VoxelSection.blockLight(neighbor))
                            : VoxelSection.blockLight(v);

                    int lcz = crossChunkMerge ? 0 : clampChunkLocal((z * stride) >> 4);
                    int baseFlags = (grassOverhang ? FLAG_GRASS_SIDE : 0)
                            | (matCache.foliage(blockId) ? FLAG_FOLIAGE : 0);

                    int idx = sliceRow + z;
                    scratch.meta[idx] = packSliceMeta(ao4, baseFlags, sky, blk, secIdx, lcx, lcz);
                    scratch.tex[idx] = (texLayer & 0x7FF) | ((rough & 0xF) << 12) | ((subDrop & 0xF) << 16);
                    scratch.tint[idx] = tint & 0xFFFFFF;
                }
            }
            if (maxY >= minY && !greedyEmitXSide(
                    scratch, sizeZ, minY, maxY, isPosX, x, minWorldY, stride, emitter)) {
                return false;
            }
        }
        return true;
    }

    private static boolean meshWaterFaces(
            VoxelMipDownsampler.VoxelVolume volume1xOrNull,
            byte[] precomputedWaterDrops,
            VoxelMipDownsampler.VoxelVolume grid,
            int activeSizeY,
            TileMaterialCache matCache,
            int[] waterRawTint,
            int minBuildHeight,
            int minWorldY,
            int stride,
            TileBorderMasks borderMasks,
            boolean crossChunkMerge,
            int[] waterDirQuads,
            Emitter emitter,
            MesherScratch scratch) {
        int sizeX = grid.sizeX();
        int sizeZ = grid.sizeZ();
        int planeStride = sizeX * sizeZ;
        int[] voxels = grid.voxels();

        // Reuse water & non-air bitmasks already built in Pass 1 (zero redundant full-volume scan!)
        int rowCount = activeSizeY * sizeZ;
        long[] waterBits = scratch.waterBits;
        long[] nonAirBits = scratch.nonAirBits;

        // Track exact top-surface Y drop per (x, z) column when stride > 1 so oceans stay flush at Y=63 across ALL LOD strides!
        int[] topWaterCellY = null;
        byte[] topWaterDrop = null;
        if (stride > 1) {
            topWaterCellY = scratch.ensureTopWaterY(planeStride);
            topWaterDrop = scratch.ensureTopWaterDrop(planeStride);
            Arrays.fill(topWaterCellY, 0, planeStride, -1);
            Arrays.fill(topWaterDrop, 0, planeStride, (byte) 0);
        }

        // Top water (+Y) greedy per XZ slice (bucket 0)
        int qBefore = emitter.quadCount();
        for (int y = 0; y < activeSizeY; y++) {
            int worldYBase = minWorldY + y * stride;
            int secIdx = crossChunkMerge ? 0 : clampSectionIndex((worldYBase - minBuildHeight) >> 4);
            int yBase = y * planeStride;
            int rowIdxBase = y * sizeZ;
            int aboveRowIdxBase = (y + 1) * sizeZ;
            boolean aboveInBounds = y + 1 < activeSizeY;
            int minZ = sizeZ;
            int maxZ = -1;

            for (int z = 0; z < sizeZ; z++) {
                long wRow = waterBits[rowIdxBase + z];
                if (wRow == 0L) {
                    continue;
                }
                long aboveNonAir = aboveInBounds ? nonAirBits[aboveRowIdxBase + z] : 0L;
                long vis = wRow & ~aboveNonAir;
                if (vis == 0L) {
                    continue;
                }
                if (z < minZ) minZ = z;
                if (z > maxZ) maxZ = z;

                int zOff = z * sizeX;
                int lcz = crossChunkMerge ? 0 : clampChunkLocal((z * stride) >> 4);

                while (vis != 0L) {
                    int x = Long.numberOfTrailingZeros(vis);
                    vis &= (vis - 1L);
                    int v = voxels[yBase + zOff + x];

                    // Measure water depth downward in blocks for Beer-Lambert absorption using bitmask
                    long xBit = 1L << x;
                    int waterBlocks = stride;
                    for (int dy = y - 1; dy >= 0; dy--) {
                        if ((waterBits[dy * sizeZ + z] & xBit) == 0L) {
                            break;
                        }
                        waterBlocks += stride;
                        if (waterBlocks >= 48) {
                            break;
                        }
                    }
                    int topDrop = 0;
                    int idx = zOff + x;
                    if (stride > 1) {
                        if (precomputedWaterDrops != null) {
                            int d = precomputedWaterDrops[yBase + idx];
                            topDrop = Math.max(0, d);
                        } else if (volume1xOrNull != null) {
                            topDrop = computeWaterTopDrop(volume1xOrNull, x, y, z, stride);
                        }
                        if (y > topWaterCellY[idx]) {
                            topWaterCellY[idx] = y;
                            topWaterDrop[idx] = (byte) topDrop;
                        }
                        waterBlocks = Math.max(1, waterBlocks - topDrop);
                    }
                    int depthBucket = Math.min(31, Math.max(1, waterBlocks));

                    int blkId = VoxelSection.blockId(v);
                    int bioId = VoxelSection.biomeId(v);
                    int texLayer = matCache.texLayer(blkId, true, NORMAL_POS_Y);
                    int rawTint = matCache.tint(blkId, bioId, true, NORMAL_POS_Y);
                    int tint = blend3x3Tint(waterRawTint, sizeX, sizeZ, x, z, rawTint);
                    int sky = VoxelSection.skyLight(v);
                    int blk = VoxelSection.blockLight(v);
                    int lcx = crossChunkMerge ? 0 : clampChunkLocal((x * stride) >> 4);

                    // Store depthBucket in aoSlot & topDrop in tex[12..15] so flat oceans merge cleanly at exact sea level
                    scratch.meta[idx] = packSliceMeta(depthBucket, FLAG_WATER, sky, blk, secIdx, lcx, lcz);
                    scratch.tex[idx] = (texLayer & 0x7FF) | ((topDrop & 0xF) << 12);
                    scratch.tint[idx] = tint & 0xFFFFFF;
                }
            }

            if (maxZ >= minZ && !greedyEmitWaterHoriz(scratch, sizeX, minZ, maxZ, worldYBase, stride, emitter)) {
                return false;
            }
        }
        waterDirQuads[0] = emitter.quadCount() - qBefore;

        // Exposed vertical water boundaries (+Z = bucket 1, -Z = bucket 2)
        long[] edgePosZ = borderMasks != null ? borderMasks.posZNonAir() : null;
        long[] edgeNegZ = borderMasks != null ? borderMasks.negZNonAir() : null;
        byte[] edgePosZRows = borderMasks != null ? borderMasks.posZNonAirRows() : null;
        byte[] edgeNegZRows = borderMasks != null ? borderMasks.negZNonAirRows() : null;
        for (int dir = 0; dir < 2; dir++) {
            qBefore = emitter.quadCount();
            int nzOffset = (dir == 0) ? 1 : -1;
            long[] outerZMask = (dir == 0) ? edgePosZ : edgeNegZ;
            byte[] outerZRows = (dir == 0) ? edgePosZRows : edgeNegZRows;
            for (int z = 0; z < sizeZ; z++) {
                int minY = activeSizeY;
                int maxY = -1;
                int az = z + nzOffset;
                boolean azInBounds = az >= 0 && az < sizeZ;
                int zOff = z * sizeX;
                int lcz = crossChunkMerge ? 0 : clampChunkLocal((z * stride) >> 4);

                for (int y = 0; y < activeSizeY; y++) {
                    int rowIdxBase = y * sizeZ;
                    long wRow = waterBits[rowIdxBase + z];
                    if (wRow == 0L) {
                        continue;
                    }
                    long nNonAir = azInBounds
                            ? nonAirBits[rowIdxBase + az]
                            : ((outerZMask != null && y < outerZMask.length) ? outerZMask[y] : 0L);
                    long vis = wRow & ~nNonAir;
                    if (vis == 0L) {
                        continue;
                    }

                    int worldYBase = minWorldY + y * stride;
                    int secIdx = crossChunkMerge ? 0 : clampSectionIndex((worldYBase - minBuildHeight) >> 4);
                    int yBase = y * planeStride;
                    int rowZ = yBase + zOff;
                    int sliceRow = y * sizeX;
                    long aboveNonAir = (y + 1 < activeSizeY) ? nonAirBits[(y + 1) * sizeZ + z] : 0L;

                    while (vis != 0L) {
                        int x = Long.numberOfTrailingZeros(vis);
                        vis &= (vis - 1L);

                        int colIdx = zOff + x;
                        boolean hasAirAbove = (aboveNonAir & (1L << x)) == 0L;
                        int topDrop = 0;
                        if (stride > 1 && hasAirAbove) {
                            if (precomputedWaterDrops != null) {
                                topDrop = Math.max(0, precomputedWaterDrops[yBase + colIdx]);
                            } else if (topWaterCellY != null && topWaterCellY[colIdx] == y) {
                                topDrop = topWaterDrop[colIdx] & 0xFF;
                            }
                        }
                        if (!azInBounds && topDrop > 0 && outerZRows != null) {
                            int neededRows = stride - topDrop;
                            int rowOff = y * sizeX + x;
                            if (rowOff < outerZRows.length && (outerZRows[rowOff] & 0xFF) >= neededRows) {
                                continue; // Neighbor covers exact lowered water surface height (e.g. ocean Y=63)
                            }
                        }

                        int v = voxels[rowZ + x];
                        int blkId = VoxelSection.blockId(v);
                        int bioId = VoxelSection.biomeId(v);
                        int texLayer = matCache.texLayer(blkId, true, NORMAL_POS_Z);
                        int rawTint = matCache.tint(blkId, bioId, true, NORMAL_POS_Z);
                        int tint = blend3x3Tint(waterRawTint, sizeX, sizeZ, x, z, rawTint);
                        int sky = VoxelSection.skyLight(v);
                        int blk = VoxelSection.blockLight(v);
                        int lcx = crossChunkMerge ? 0 : clampChunkLocal((x * stride) >> 4);

                        int idx = sliceRow + x;
                        scratch.meta[idx] = packSliceMeta(4, FLAG_WATER, sky, blk, secIdx, lcx, lcz);
                        scratch.tex[idx] = (texLayer & 0x7FF) | ((topDrop & 0xF) << 12);
                        scratch.tint[idx] = tint & 0xFFFFFF;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
                if (maxY >= minY && !greedyEmitWaterZSide(
                        scratch, nonAirBits, sizeX, sizeZ, activeSizeY, minY, maxY, dir == 0, z, minWorldY, stride, emitter)) {
                    return false;
                }
            }
            waterDirQuads[1 + dir] = emitter.quadCount() - qBefore;
        }

        // Exposed vertical water boundaries (+X = bucket 3, -X = bucket 4)
        long[] visX = scratch.ensureVisX(rowCount);
        long[] visXRowMask = scratch.ensureVisXRowMask(activeSizeY);
        long[] edgePosX = borderMasks != null ? borderMasks.posXNonAir() : null;
        long[] edgeNegX = borderMasks != null ? borderMasks.negXNonAir() : null;
        byte[] edgePosXRows = borderMasks != null ? borderMasks.posXNonAirRows() : null;
        byte[] edgeNegXRows = borderMasks != null ? borderMasks.negXNonAirRows() : null;
        long posXEdgeBit = 1L << (sizeX - 1);
        for (int dir = 0; dir < 2; dir++) {
            qBefore = emitter.quadCount();
            byte[] outerXRows = (dir == 0) ? edgePosXRows : edgeNegXRows;
            int edgeX = (dir == 0) ? (sizeX - 1) : 0;
            long activeXMask = 0L;
            if (dir == 0) {
                for (int y = 0; y < activeSizeY; y++) {
                    long edgeMask = (edgePosX != null && y < edgePosX.length) ? edgePosX[y] : 0L;
                    int rowBase = y * sizeZ;
                    long rowOr = 0L;
                    for (int z = 0; z < sizeZ; z++) {
                        int idx = rowBase + z;
                        long wRow = waterBits[idx];
                        if (wRow == 0L) {
                            visX[idx] = 0L;
                            continue;
                        }
                        long m = wRow & ~(nonAirBits[idx] >>> 1);
                        if ((edgeMask & (1L << z)) != 0L) {
                            m &= ~posXEdgeBit;
                        }
                        visX[idx] = m;
                        rowOr |= m;
                    }
                    visXRowMask[y] = rowOr;
                    activeXMask |= rowOr;
                }
            } else {
                for (int y = 0; y < activeSizeY; y++) {
                    long edgeMask = (edgeNegX != null && y < edgeNegX.length) ? edgeNegX[y] : 0L;
                    int rowBase = y * sizeZ;
                    long rowOr = 0L;
                    for (int z = 0; z < sizeZ; z++) {
                        int idx = rowBase + z;
                        long wRow = waterBits[idx];
                        if (wRow == 0L) {
                            visX[idx] = 0L;
                            continue;
                        }
                        long m = wRow & ~(nonAirBits[idx] << 1);
                        if ((edgeMask & (1L << z)) != 0L) {
                            m &= ~1L;
                        }
                        visX[idx] = m;
                        rowOr |= m;
                    }
                    visXRowMask[y] = rowOr;
                    activeXMask |= rowOr;
                }
            }

            while (activeXMask != 0L) {
                int x = Long.numberOfTrailingZeros(activeXMask);
                activeXMask &= (activeXMask - 1L);
                long bit = 1L << x;
                boolean isOuterEdgeX = (x == edgeX);
                int lcx = crossChunkMerge ? 0 : clampChunkLocal((x * stride) >> 4);
                int minY = activeSizeY;
                int maxY = -1;

                for (int y = 0; y < activeSizeY; y++) {
                    if ((visXRowMask[y] & bit) == 0L) {
                        continue;
                    }
                    int worldYBase = minWorldY + y * stride;
                    int secIdx = crossChunkMerge ? 0 : clampSectionIndex((worldYBase - minBuildHeight) >> 4);
                    int yBase = y * planeStride;
                    int rowIdxBase = y * sizeZ;
                    int sliceRow = y * sizeZ;
                    boolean aboveInBounds = y + 1 < activeSizeY;
                    int aboveRowBase = (y + 1) * sizeZ;

                    for (int z = 0; z < sizeZ; z++) {
                        if ((visX[rowIdxBase + z] & bit) == 0L) {
                            continue;
                        }
                        int colIdx = z * sizeX + x;
                        boolean hasAirAbove = !aboveInBounds || ((nonAirBits[aboveRowBase + z] & bit) == 0L);
                        int topDrop = 0;
                        if (stride > 1 && hasAirAbove) {
                            if (precomputedWaterDrops != null) {
                                topDrop = Math.max(0, precomputedWaterDrops[yBase + colIdx]);
                            } else if (topWaterCellY != null && topWaterCellY[colIdx] == y) {
                                topDrop = topWaterDrop[colIdx] & 0xFF;
                            }
                        }
                        if (isOuterEdgeX && topDrop > 0 && outerXRows != null) {
                            int neededRows = stride - topDrop;
                            int rowOff = y * sizeZ + z;
                            if (rowOff < outerXRows.length && (outerXRows[rowOff] & 0xFF) >= neededRows) {
                                continue; // Neighbor covers exact lowered water surface height (e.g. ocean Y=63)
                            }
                        }

                        int v = voxels[yBase + colIdx];
                        int blkId = VoxelSection.blockId(v);
                        int bioId = VoxelSection.biomeId(v);
                        int texLayer = matCache.texLayer(blkId, true, NORMAL_POS_Z);
                        int rawTint = matCache.tint(blkId, bioId, true, NORMAL_POS_Z);
                        int tint = blend3x3Tint(waterRawTint, sizeX, sizeZ, x, z, rawTint);
                        int sky = VoxelSection.skyLight(v);
                        int blk = VoxelSection.blockLight(v);
                        int lcz = crossChunkMerge ? 0 : clampChunkLocal((z * stride) >> 4);

                        int idx = sliceRow + z;
                        scratch.meta[idx] = packSliceMeta(4, FLAG_WATER, sky, blk, secIdx, lcx, lcz);
                        scratch.tex[idx] = (texLayer & 0x7FF) | ((topDrop & 0xF) << 12);
                        scratch.tint[idx] = tint & 0xFFFFFF;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
                if (maxY >= minY && !greedyEmitWaterXSide(
                        scratch, nonAirBits, sizeZ, activeSizeY, minY, maxY, dir == 0, x, minWorldY, stride, emitter)) {
                    return false;
                }
            }
            waterDirQuads[3 + dir] = emitter.quadCount() - qBefore;
        }

        return true;
    }

    /**
     * Finds how many 1x-blocks below {@code (gy + 1) * stride} the highest actual water voxel sits inside a coarse MIP cell.
     * Ensures Overworld sea level ({@code y <= 62}) emits its water surface at exact {@code Y = 63} across all LOD strides!
     */
    private static int computeWaterTopDrop(
            VoxelMipDownsampler.VoxelVolume volume1x, int gx, int gy, int gz, int stride) {
        int sx1 = volume1x.sizeX();
        int sy1 = volume1x.sizeY();
        int sz1 = volume1x.sizeZ();
        int[] vox1 = volume1x.voxels();
        int plane1 = sx1 * sz1;
        int x0 = gx * stride;
        int y0 = gy * stride;
        int z0 = gz * stride;
        int xEnd = Math.min(sx1, x0 + stride);
        int zEnd = Math.min(sz1, z0 + stride);
        int maxDy = Math.min(stride - 1, (sy1 - 1) - y0);
        for (int dy = maxDy; dy >= 0; dy--) {
            int yBase = (y0 + dy) * plane1;
            for (int lz = z0; lz < zEnd; lz++) {
                int row = yBase + lz * sx1;
                for (int lx = x0; lx < xEnd; lx++) {
                    if (VoxelSection.isWater(vox1[row + lx])) {
                        return (stride - 1) - dy;
                    }
                }
            }
        }
        return 0;
    }

    private static boolean greedyEmitHoriz(
            MesherScratch scratch,
            int sizeX,
            int minZ,
            int maxZ,
            boolean isTop,
            int worldYBase,
            int stride,
            Emitter emitter) {
        int faceY = isTop ? (worldYBase + stride) : worldYBase;
        int normalIdx = isTop ? NORMAL_POS_Y : NORMAL_NEG_Y;
        int[] sMeta = scratch.meta;
        int[] sTex = scratch.tex;
        int[] sTint = scratch.tint;

        for (int z = minZ; z <= maxZ; z++) {
            int rowStart = z * sizeX;
            for (int x = 0; x < sizeX; x++) {
                int startIdx = rowStart + x;
                int meta = sMeta[startIdx];
                if (meta == 0) {
                    continue;
                }
                int tex = sTex[startIdx];
                int tint = sTint[startIdx];

                int w = 1;
                while (x + w < sizeX) {
                    int nIdx = startIdx + w;
                    if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                        break;
                    }
                    w++;
                }

                int h = 1;
                outer:
                while (z + h <= maxZ) {
                    int rowBase = (z + h) * sizeX + x;
                    for (int dx = 0; dx < w; dx++) {
                        int nIdx = rowBase + dx;
                        if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                            break outer;
                        }
                    }
                    h++;
                }

                for (int dz = 0; dz < h; dz++) {
                    int rowBase = (z + dz) * sizeX + x;
                    Arrays.fill(sMeta, rowBase, rowBase + w, 0);
                }

                int ao4 = meta & 0xFF;
                int baseFlags = (meta >>> 8) & 0xF;
                int sky = (meta >>> 12) & 0xF;
                int blk = (meta >>> 16) & 0xF;
                int secIdx = (meta >>> 20) & 0x1F;
                int lcx = (meta >>> 25) & 0x3;
                int lcz = (meta >>> 27) & 0x3;
                int texLayer = tex & 0x7FF;
                int rough = (tex >>> 12) & 0xF;
                int subDrop = (tex >>> 16) & 0xF;

                int flags = packFlags(baseFlags, texLayer, rough, sky, blk);
                boolean flip = (aoIdx(ao4, 0) + aoIdx(ao4, 2)) > (aoIdx(ao4, 1) + aoIdx(ao4, 3));

                int x0 = x * stride;
                int z0 = z * stride;
                int sx = w * stride;
                int sz = h * stride;
                boolean ok = isTop
                        ? emitter.emitAoTopQuad(x0, faceY, z0, sx, sz, lcx, lcz, secIdx, normalIdx,
                                tint, ao4, flip, flags, subDrop)
                        : emitter.emitAoBottomQuad(x0, faceY, z0, sx, sz, lcx, lcz, secIdx, normalIdx,
                                tint, ao4, flip, flags);
                if (!ok) {
                    return false;
                }
                x += w - 1;
            }
        }
        return true;
    }

    private static boolean greedyEmitWaterHoriz(
            MesherScratch scratch,
            int sizeX,
            int minZ,
            int maxZ,
            int worldYBase,
            int stride,
            Emitter emitter) {
        int faceY = worldYBase + stride;
        int[] sMeta = scratch.meta;
        int[] sTex = scratch.tex;
        int[] sTint = scratch.tint;

        for (int z = minZ; z <= maxZ; z++) {
            int rowStart = z * sizeX;
            for (int x = 0; x < sizeX; x++) {
                int startIdx = rowStart + x;
                int meta = sMeta[startIdx];
                if (meta == 0) {
                    continue;
                }
                int tex = sTex[startIdx];
                int tint = sTint[startIdx];

                int w = 1;
                while (x + w < sizeX) {
                    int nIdx = startIdx + w;
                    if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                        break;
                    }
                    w++;
                }

                int h = 1;
                outer:
                while (z + h <= maxZ) {
                    int rowBase = (z + h) * sizeX + x;
                    for (int dx = 0; dx < w; dx++) {
                        int nIdx = rowBase + dx;
                        if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                            break outer;
                        }
                    }
                    h++;
                }

                for (int dz = 0; dz < h; dz++) {
                    int rowBase = (z + dz) * sizeX + x;
                    Arrays.fill(sMeta, rowBase, rowBase + w, 0);
                }

                int waterDepth = meta & 0xFF;
                int baseFlags = (meta >>> 8) & 0xF;
                int sky = (meta >>> 12) & 0xF;
                int blk = (meta >>> 16) & 0xF;
                int secIdx = (meta >>> 20) & 0x1F;
                int lcx = (meta >>> 25) & 0x3;
                int lcz = (meta >>> 27) & 0x3;
                int texLayer = tex & 0xFFF;
                int topDrop = (tex >>> 12) & 0xF;
                int exactFaceY = faceY - topDrop;

                int flags = packFlags(baseFlags, texLayer, waterDepth, sky, blk);
                if (!emitter.emitAoTopQuad(
                        x * stride, exactFaceY, z * stride, w * stride, h * stride,
                        lcx, lcz, secIdx, NORMAL_POS_Y, tint, 0, false, flags, WATER_SUBBLOCK_DROP_16THS)) {
                    return false;
                }
                x += w - 1;
            }
        }
        return true;
    }

    private static boolean greedyEmitWaterZSide(
            MesherScratch scratch,
            long[] nonAirBits,
            int sizeX,
            int sizeZ,
            int activeSizeY,
            int minY,
            int maxY,
            boolean isPosZ,
            int sliceZ,
            int minWorldY,
            int stride,
            Emitter emitter) {
        int normalIdx = isPosZ ? NORMAL_POS_Z : NORMAL_NEG_Z;
        int faceZ = isPosZ ? (sliceZ + 1) * stride : sliceZ * stride;
        int[] sMeta = scratch.meta;
        int[] sTex = scratch.tex;
        int[] sTint = scratch.tint;

        for (int y = minY; y <= maxY; y++) {
            int rowStart = y * sizeX;
            for (int x = 0; x < sizeX; x++) {
                int startIdx = rowStart + x;
                int meta = sMeta[startIdx];
                if (meta == 0) {
                    continue;
                }
                int tex = sTex[startIdx];
                int tint = sTint[startIdx];

                int w = 1;
                while (x + w < sizeX) {
                    int nIdx = startIdx + w;
                    if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                        break;
                    }
                    w++;
                }

                int h = 1;
                outer:
                while (y + h <= maxY) {
                    int rowBase = (y + h) * sizeX + x;
                    for (int dx = 0; dx < w; dx++) {
                        int nIdx = rowBase + dx;
                        if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                            break outer;
                        }
                    }
                    h++;
                }

                // Determine exact top-row air exposure so submerged & bridge-covered water stays flush at 16/16
                // while open-surface water (including caves/overhangs) drops 2/16 to match the +Y water quad
                boolean topHasAirAbove;
                if (y + h >= activeSizeY) {
                    topHasAirAbove = true;
                } else {
                    long aboveRow = nonAirBits[(y + h) * sizeZ + sliceZ];
                    topHasAirAbove = (aboveRow & (1L << x)) == 0L;
                    for (int dx = 1; dx < w; dx++) {
                        if (((aboveRow & (1L << (x + dx))) == 0L) != topHasAirAbove) {
                            w = dx;
                            break;
                        }
                    }
                }

                for (int dy = 0; dy < h; dy++) {
                    int rowBase = (y + dy) * sizeX + x;
                    Arrays.fill(sMeta, rowBase, rowBase + w, 0);
                }

                int waterDepth = meta & 0xFF;
                int baseFlags = (meta >>> 8) & 0xF;
                int sky = (meta >>> 12) & 0xF;
                int blk = (meta >>> 16) & 0xF;
                int secIdx = (meta >>> 20) & 0x1F;
                int lcx = (meta >>> 25) & 0x3;
                int lcz = (meta >>> 27) & 0x3;
                int texLayer = tex & 0xFFF;
                int topDrop = (tex >>> 12) & 0xF;

                int flags = packFlags(baseFlags, texLayer, waterDepth, sky, blk);
                int x0 = x * stride;
                int x1 = x0 + w * stride;
                int yLo = minWorldY + y * stride;
                int yHi = Math.max(yLo + 1, (yLo + h * stride) - topDrop);
                int xA = isPosZ ? x0 : x1;
                int xB = isPosZ ? x1 : x0;
                int subDrop = topHasAirAbove ? WATER_SUBBLOCK_DROP_16THS : 0;

                if (!emitter.emitUniformSideQuad(
                        xA, faceZ, xB, faceZ, yLo, yHi, lcx, lcz, secIdx, normalIdx, tint, flags, subDrop)) {
                    return false;
                }
                x += w - 1;
            }
        }
        return true;
    }

    private static boolean greedyEmitWaterXSide(
            MesherScratch scratch,
            long[] nonAirBits,
            int sizeZ,
            int activeSizeY,
            int minY,
            int maxY,
            boolean isPosX,
            int sliceX,
            int minWorldY,
            int stride,
            Emitter emitter) {
        int normalIdx = isPosX ? NORMAL_POS_X : NORMAL_NEG_X;
        int faceX = isPosX ? (sliceX + 1) * stride : sliceX * stride;
        int[] sMeta = scratch.meta;
        int[] sTex = scratch.tex;
        int[] sTint = scratch.tint;
        long sliceXBit = 1L << sliceX;

        for (int y = minY; y <= maxY; y++) {
            int rowStart = y * sizeZ;
            for (int z = 0; z < sizeZ; z++) {
                int startIdx = rowStart + z;
                int meta = sMeta[startIdx];
                if (meta == 0) {
                    continue;
                }
                int tex = sTex[startIdx];
                int tint = sTint[startIdx];

                int w = 1;
                while (z + w < sizeZ) {
                    int nIdx = startIdx + w;
                    if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                        break;
                    }
                    w++;
                }

                int h = 1;
                outer:
                while (y + h <= maxY) {
                    int rowBase = (y + h) * sizeZ + z;
                    for (int dz = 0; dz < w; dz++) {
                        int nIdx = rowBase + dz;
                        if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                            break outer;
                        }
                    }
                    h++;
                }

                boolean topHasAirAbove;
                if (y + h >= activeSizeY) {
                    topHasAirAbove = true;
                } else {
                    int aboveRowBase = (y + h) * sizeZ;
                    topHasAirAbove = (nonAirBits[aboveRowBase + z] & sliceXBit) == 0L;
                    for (int dz = 1; dz < w; dz++) {
                        if (((nonAirBits[aboveRowBase + z + dz] & sliceXBit) == 0L) != topHasAirAbove) {
                            w = dz;
                            break;
                        }
                    }
                }

                for (int dy = 0; dy < h; dy++) {
                    int rowBase = (y + dy) * sizeZ + z;
                    Arrays.fill(sMeta, rowBase, rowBase + w, 0);
                }

                int waterDepth = meta & 0xFF;
                int baseFlags = (meta >>> 8) & 0xF;
                int sky = (meta >>> 12) & 0xF;
                int blk = (meta >>> 16) & 0xF;
                int secIdx = (meta >>> 20) & 0x1F;
                int lcx = (meta >>> 25) & 0x3;
                int lcz = (meta >>> 27) & 0x3;
                int texLayer = tex & 0xFFF;
                int topDrop = (tex >>> 12) & 0xF;

                int flags = packFlags(baseFlags, texLayer, waterDepth, sky, blk);
                int z0 = z * stride;
                int z1 = z0 + w * stride;
                int yLo = minWorldY + y * stride;
                int yHi = Math.max(yLo + 1, (yLo + h * stride) - topDrop);
                int zA = isPosX ? z1 : z0;
                int zB = isPosX ? z0 : z1;
                int subDrop = topHasAirAbove ? WATER_SUBBLOCK_DROP_16THS : 0;

                if (!emitter.emitUniformSideQuad(
                        faceX, zA, faceX, zB, yLo, yHi, lcx, lcz, secIdx, normalIdx, tint, flags, subDrop)) {
                    return false;
                }
                z += w - 1;
            }
        }
        return true;
    }

    private static boolean greedyEmitZSide(
            MesherScratch scratch,
            int sizeX,
            int minY,
            int maxY,
            boolean isPosZ,
            int sliceZ,
            int minWorldY,
            int stride,
            Emitter emitter) {
        int normalIdx = isPosZ ? NORMAL_POS_Z : NORMAL_NEG_Z;
        int faceZ = isPosZ ? (sliceZ + 1) * stride : sliceZ * stride;
        int[] sMeta = scratch.meta;
        int[] sTex = scratch.tex;
        int[] sTint = scratch.tint;

        for (int y = minY; y <= maxY; y++) {
            int rowStart = y * sizeX;
            for (int x = 0; x < sizeX; x++) {
                int startIdx = rowStart + x;
                int meta = sMeta[startIdx];
                if (meta == 0) {
                    continue;
                }
                int tex = sTex[startIdx];
                int tint = sTint[startIdx];

                int w = 1;
                while (x + w < sizeX) {
                    int nIdx = startIdx + w;
                    if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                        break;
                    }
                    w++;
                }

                int subDrop = (tex >>> 16) & 0xF;
                int h = 1;
                if (subDrop == 0) {
                    outer:
                    while (y + h <= maxY) {
                        int rowBase = (y + h) * sizeX + x;
                        for (int dx = 0; dx < w; dx++) {
                            int nIdx = rowBase + dx;
                            if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                                break outer;
                            }
                        }
                        h++;
                    }
                }

                for (int dy = 0; dy < h; dy++) {
                    int rowBase = (y + dy) * sizeX + x;
                    Arrays.fill(sMeta, rowBase, rowBase + w, 0);
                }

                int ao4 = meta & 0xFF;
                int baseFlags = (meta >>> 8) & 0xF;
                int sky = (meta >>> 12) & 0xF;
                int blk = (meta >>> 16) & 0xF;
                int secIdx = (meta >>> 20) & 0x1F;
                int lcx = (meta >>> 25) & 0x3;
                int lcz = (meta >>> 27) & 0x3;
                int texLayer = tex & 0x7FF;
                int rough = (tex >>> 12) & 0xF;

                int flags = packFlags(baseFlags, texLayer, rough, sky, blk);
                boolean flip = (aoIdx(ao4, 0) + aoIdx(ao4, 2)) > (aoIdx(ao4, 1) + aoIdx(ao4, 3));

                int x0 = x * stride;
                int x1 = x0 + w * stride;
                int yLo = minWorldY + y * stride;
                int yHi = yLo + h * stride;
                int xA = isPosZ ? x0 : x1;
                int xB = isPosZ ? x1 : x0;

                if (!emitter.emitAoSideQuad(
                        xA, faceZ, xB, faceZ, yLo, yHi,
                        lcx, lcz, secIdx, normalIdx, tint, ao4, flip, flags, subDrop)) {
                    return false;
                }
                x += w - 1;
            }
        }
        return true;
    }

    private static boolean greedyEmitXSide(
            MesherScratch scratch,
            int sizeZ,
            int minY,
            int maxY,
            boolean isPosX,
            int sliceX,
            int minWorldY,
            int stride,
            Emitter emitter) {
        int normalIdx = isPosX ? NORMAL_POS_X : NORMAL_NEG_X;
        int faceX = isPosX ? (sliceX + 1) * stride : sliceX * stride;
        int[] sMeta = scratch.meta;
        int[] sTex = scratch.tex;
        int[] sTint = scratch.tint;

        for (int y = minY; y <= maxY; y++) {
            int rowStart = y * sizeZ;
            for (int z = 0; z < sizeZ; z++) {
                int startIdx = rowStart + z;
                int meta = sMeta[startIdx];
                if (meta == 0) {
                    continue;
                }
                int tex = sTex[startIdx];
                int tint = sTint[startIdx];

                int w = 1;
                while (z + w < sizeZ) {
                    int nIdx = startIdx + w;
                    if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                        break;
                    }
                    w++;
                }

                int subDrop = (tex >>> 16) & 0xF;
                int h = 1;
                if (subDrop == 0) {
                    outer:
                    while (y + h <= maxY) {
                        int rowBase = (y + h) * sizeZ + z;
                        for (int dz = 0; dz < w; dz++) {
                            int nIdx = rowBase + dz;
                            if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                                break outer;
                            }
                        }
                        h++;
                    }
                }

                for (int dy = 0; dy < h; dy++) {
                    int rowBase = (y + dy) * sizeZ + z;
                    Arrays.fill(sMeta, rowBase, rowBase + w, 0);
                }

                int ao4 = meta & 0xFF;
                int baseFlags = (meta >>> 8) & 0xF;
                int sky = (meta >>> 12) & 0xF;
                int blk = (meta >>> 16) & 0xF;
                int secIdx = (meta >>> 20) & 0x1F;
                int lcx = (meta >>> 25) & 0x3;
                int lcz = (meta >>> 27) & 0x3;
                int texLayer = tex & 0x7FF;
                int rough = (tex >>> 12) & 0xF;

                int flags = packFlags(baseFlags, texLayer, rough, sky, blk);
                boolean flip = (aoIdx(ao4, 0) + aoIdx(ao4, 2)) > (aoIdx(ao4, 1) + aoIdx(ao4, 3));

                int z0 = z * stride;
                int z1 = z0 + w * stride;
                int yLo = minWorldY + y * stride;
                int yHi = yLo + h * stride;
                int zA = isPosX ? z1 : z0;
                int zB = isPosX ? z0 : z1;

                if (!emitter.emitAoSideQuad(
                        faceX, zA, faceX, zB, yLo, yHi,
                        lcx, lcz, secIdx, normalIdx, tint, ao4, flip, flags, subDrop)) {
                    return false;
                }
                z += w - 1;
            }
        }
        return true;
    }

    private static int packAo4(int ao0, int ao1, int ao2, int ao3) {
        return (ao0 & 3) | ((ao1 & 3) << 2) | ((ao2 & 3) << 4) | ((ao3 & 3) << 6);
    }

    private static int aoIdx(int ao4, int corner) {
        return (ao4 >>> (corner * 2)) & 3;
    }

    /**
     * Bit-layout of {@code MesherScratch.meta}:
     * bits 0..7   : ao4 (or waterDepth)
     * bits 8..11  : baseFlags
     * bits 12..15 : skyLight
     * bits 16..19 : blockLight
     * bits 20..24 : sectionYIndex (0..31)
     * bits 25..26 : localChunkX (0..3)
     * bits 27..28 : localChunkZ (0..3)
     * bit 30      : valid non-empty sentinel
     */
    private static int packSliceMeta(
            int ao4, int baseFlags, int skyLight, int blockLight, int secIdx, int lcx, int lcz) {
        return (1 << 30)
                | (ao4 & 0xFF)
                | ((baseFlags & 0xF) << 8)
                | ((skyLight & 0xF) << 12)
                | ((blockLight & 0xF) << 16)
                | ((secIdx & 0x1F) << 20)
                | ((lcx & 0x3) << 25)
                | ((lcz & 0x3) << 27);
    }

    private static int[] buildPaletteMap(CanonicalPalette source, CanonicalPalette target) {
        int count = source.size();
        int[] map = new int[count];
        for (int i = 0; i < count; i++) {
            map[i] = target.getOrRegister(source.getKey(i));
        }
        return map;
    }

    private static boolean isIdentityMap(int[] map) {
        for (int i = 0; i < map.length; i++) {
            if (map[i] != i) {
                return false;
            }
        }
        return true;
    }

    private static int blend3x3Tint(int[] tintGrid, int sizeX, int sizeZ, int cx, int cz, int fallbackRgb) {
        int rSum = 0;
        int gSum = 0;
        int bSum = 0;
        int count = 0;
        int zMin = Math.max(0, cz - 1);
        int zMax = Math.min(sizeZ - 1, cz + 1);
        int xMin = Math.max(0, cx - 1);
        int xMax = Math.min(sizeX - 1, cx + 1);
        for (int nz = zMin; nz <= zMax; nz++) {
            int rowBase = nz * sizeX;
            for (int nx = xMin; nx <= xMax; nx++) {
                int rgb = tintGrid[rowBase + nx];
                if (rgb >= 0) {
                    rSum += (rgb >>> 16) & 0xFF;
                    gSum += (rgb >>> 8) & 0xFF;
                    bSum += rgb & 0xFF;
                    count++;
                }
            }
        }
        if (count == 0) {
            return fallbackRgb;
        }
        int r = rSum / count;
        int g = gSum / count;
        int b = bSum / count;
        return (r << 16) | (g << 8) | b;
    }

    private static int clampSectionIndex(int rawSec) {
        return clampInt(rawSec, 0, 31);
    }

    private static int clampChunkLocal(int rawLocal) {
        return clampInt(rawLocal, 0, TILE_CHUNK_SIDE - 1);
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * Packs 16-byte quad descriptor Word 2 flags into 32 bits:
     * bits 0..10  : texLayer (0..2047)
     * bits 11..15 : sectionYIndex (0..31)
     * bits 16..20 : extra (roughness 0..15 or waterDepth 1..31)
     * bits 21..24 : skyLight (0..15)
     * bits 25..28 : blockLight (0..15)
     * bit  29     : isWater
     * bit  30     : isGrassSide
     * bit  31     : isFoliage
     */
    private static int packFlags(int baseFlags, int texLayer, int extra5, int skyLight, int blockLight) {
        return (texLayer & 0x7FF)
                | ((extra5 & 0x1F) << 16)
                | ((skyLight & 0xF) << 21)
                | ((blockLight & 0xF) << 25)
                | (((baseFlags & FLAG_WATER) != 0 ? 1 : 0) << 29)
                | (((baseFlags & FLAG_GRASS_SIDE) != 0 ? 1 : 0) << 30)
                | (((baseFlags & FLAG_FOLIAGE) != 0 ? 1 : 0) << 31);
    }

    private static final class TileMaterialCache {
        private String[] blockKeys;
        private String[] biomeKeys;
        private ColorResolver resolver;
        private int[] texLayers = new int[256 * 6];
        private int[] roughness = new int[256 * 6];
        private int[] grassSide = new int[256];
        private int[] foliageFlags = new int[256];
        private int[] subDrops = new int[256];
        private int[] cutoutCrossFlags = new int[256];
        private final Int2IntOpenHashMap tintCache = new Int2IntOpenHashMap(256);

        TileMaterialCache() {
            this.tintCache.defaultReturnValue(-1);
        }

        void reset(CanonicalPalette blocks, CanonicalPalette biomes, ColorResolver resolver) {
            this.blockKeys = blocks.snapshotKeysArray();
            this.biomeKeys = biomes.snapshotKeysArray();
            this.resolver = resolver;

            int blockCount = Math.max(1, blockKeys.length);
            int slots = blockCount * 6; // 3 face groups * 2 (opaque/water)
            if (texLayers.length < slots) {
                int cap = Math.max(slots, texLayers.length * 2);
                texLayers = new int[cap];
                roughness = new int[cap];
            }
            if (grassSide.length < blockCount) {
                int cap = Math.max(blockCount, grassSide.length * 2);
                grassSide = new int[cap];
                foliageFlags = new int[cap];
                subDrops = new int[cap];
                cutoutCrossFlags = new int[cap];
            }
            Arrays.fill(texLayers, 0, slots, -1);
            Arrays.fill(roughness, 0, slots, -1);
            Arrays.fill(grassSide, 0, blockCount, -1);
            Arrays.fill(foliageFlags, 0, blockCount, -1);
            Arrays.fill(subDrops, 0, blockCount, -1);
            Arrays.fill(cutoutCrossFlags, 0, blockCount, -1);
            tintCache.clear();
        }

        private static int faceGroup(int normalIdx) {
            if (normalIdx == NORMAL_POS_Y) {
                return 0;
            }
            if (normalIdx == NORMAL_NEG_Y) {
                return 1;
            }
            return 2;
        }

        int texLayer(int blockId, boolean isWater, int normalIdx) {
            int b = (blockId >= 0 && blockId < blockKeys.length) ? blockId : 0;
            int idx = (b * 3 + faceGroup(normalIdx)) * 2 + (isWater ? 1 : 0);
            int cached = texLayers[idx];
            if (cached < 0) {
                cached = resolver.resolveTextureLayer(blockKeys[b], isWater, normalIdx);
                texLayers[idx] = cached;
            }
            return cached;
        }

        int roughness(int blockId, boolean isWater, int normalIdx) {
            int b = (blockId >= 0 && blockId < blockKeys.length) ? blockId : 0;
            int idx = (b * 3 + faceGroup(normalIdx)) * 2 + (isWater ? 1 : 0);
            int cached = roughness[idx];
            if (cached < 0) {
                cached = resolver.resolveRoughness(blockKeys[b], isWater, normalIdx);
                roughness[idx] = cached;
            }
            return cached;
        }

        boolean grassOverlaySide(int blockId) {
            int b = (blockId >= 0 && blockId < blockKeys.length) ? blockId : 0;
            int cached = grassSide[b];
            if (cached < 0) {
                cached = resolver.isGrassOverlaySide(blockKeys[b], NORMAL_POS_Z) ? 1 : 0;
                grassSide[b] = cached;
            }
            return cached == 1;
        }

        boolean foliage(int blockId) {
            int b = (blockId >= 0 && blockId < blockKeys.length) ? blockId : 0;
            int cached = foliageFlags[b];
            if (cached < 0) {
                cached = resolver.isFoliage(blockKeys[b]) ? 1 : 0;
                foliageFlags[b] = cached;
            }
            return cached == 1;
        }

        int subBlockDrop(int blockId) {
            int b = (blockId >= 0 && blockId < blockKeys.length) ? blockId : 0;
            int cached = subDrops[b];
            if (cached < 0) {
                cached = clampInt(resolver.resolveSubBlockDrop(blockKeys[b]), 0, 14);
                subDrops[b] = cached;
            }
            return cached;
        }

        boolean cutoutCross(int blockId) {
            int b = (blockId >= 0 && blockId < blockKeys.length) ? blockId : 0;
            int cached = cutoutCrossFlags[b];
            if (cached < 0) {
                cached = resolver.isCutoutCross(blockKeys[b]) ? 1 : 0;
                cutoutCrossFlags[b] = cached;
            }
            return cached == 1;
        }

        int tint(int blockId, int biomeId, boolean isWater, int normalIdx) {
            int b = (blockId >= 0 && blockId < blockKeys.length) ? blockId : 0;
            int bio = (biomeId >= 0 && biomeId < biomeKeys.length) ? biomeId : 0;
            if (b < 32768 && bio < 1024) {
                int key = (bio << 18) | (b << 3) | (faceGroup(normalIdx) << 1) | (isWater ? 1 : 0);
                int cached = tintCache.get(key);
                if (cached >= 0) {
                    return cached;
                }
                int resolved = resolver.resolveVertexTintRgb(blockKeys[b], biomeKeys[bio], isWater, normalIdx) & 0xFFFFFF;
                tintCache.put(key, resolved);
                return resolved;
            }
            return resolver.resolveVertexTintRgb(blockKeys[b], biomeKeys[bio], isWater, normalIdx) & 0xFFFFFF;
        }
    }

    /**
     * Reusable per-worker-thread scratch arrays eliminating multi-MB short-lived allocations per meshed tile.
     */
    private static final class MesherScratch {
        int[] meta = new int[4096];
        int[] tex = new int[4096];
        int[] tint = new int[4096];
        boolean metaDirty;
        boolean hasAnyWater;
        boolean hasAnyCutout;

        long[] opaqueBits = new long[4096];
        long[] solidOccluderBits = new long[4096];
        long[] cutoutBits = new long[4096];
        long[] visX = new long[4096];
        long[] visXRowMask = new long[512];
        long[] waterBits = new long[4096];
        long[] nonAirBits = new long[4096];

        int[] opaqueRawTint = new int[TILE_BLOCK_SIDE * TILE_BLOCK_SIDE];
        int[] waterRawTint = new int[TILE_BLOCK_SIDE * TILE_BLOCK_SIDE];
        int[] topOpaqueY = new int[TILE_BLOCK_SIDE * TILE_BLOCK_SIDE];
        int[] topWaterY = new int[TILE_BLOCK_SIDE * TILE_BLOCK_SIDE];
        byte[] topWaterDrop = new byte[TILE_BLOCK_SIDE * TILE_BLOCK_SIDE];
        final int[] secUnpack1x = new int[VoxelSection.VOLUME];
        final int[] secCoarseOut = new int[8 * 8 * 8];
        final byte[] secCoarseDrops = new byte[8 * 8 * 8];
        final TileMaterialCache materialCache = new TileMaterialCache();

        TileMaterialCache prepareMaterialCache(
                CanonicalPalette blocks, CanonicalPalette biomes, ColorResolver resolver) {
            materialCache.reset(blocks, biomes, resolver);
            return materialCache;
        }

        void ensureSliceCapacity(int needed) {
            if (meta.length < needed) {
                int cap = Math.max(needed, meta.length * 2);
                meta = new int[cap];
                tex = new int[cap];
                tint = new int[cap];
                metaDirty = false;
            }
        }

        void clearMeta(int len) {
            Arrays.fill(meta, 0, Math.min(len, meta.length), 0);
        }

        long[] ensureOpaqueBits(int needed) {
            if (opaqueBits.length < needed) {
                opaqueBits = new long[Math.max(needed, opaqueBits.length * 2)];
            }
            return opaqueBits;
        }

        long[] ensureSolidOccluderBits(int needed) {
            if (solidOccluderBits.length < needed) {
                solidOccluderBits = new long[Math.max(needed, solidOccluderBits.length * 2)];
            }
            return solidOccluderBits;
        }

        long[] ensureCutoutBits(int needed) {
            if (cutoutBits.length < needed) {
                cutoutBits = new long[Math.max(needed, cutoutBits.length * 2)];
            }
            return cutoutBits;
        }

        long[] ensureVisX(int needed) {
            if (visX.length < needed) {
                visX = new long[Math.max(needed, visX.length * 2)];
            }
            return visX;
        }

        long[] ensureVisXRowMask(int needed) {
            if (visXRowMask.length < needed) {
                visXRowMask = new long[Math.max(needed, visXRowMask.length * 2)];
            }
            return visXRowMask;
        }

        long[] ensureWaterBits(int needed) {
            if (waterBits.length < needed) {
                waterBits = new long[Math.max(needed, waterBits.length * 2)];
            }
            return waterBits;
        }

        long[] ensureNonAirBits(int needed) {
            if (nonAirBits.length < needed) {
                nonAirBits = new long[Math.max(needed, nonAirBits.length * 2)];
            }
            return nonAirBits;
        }

        int[] ensureOpaqueRawTint(int needed) {
            if (opaqueRawTint.length < needed) {
                opaqueRawTint = new int[needed];
            }
            return opaqueRawTint;
        }

        int[] ensureWaterRawTint(int needed) {
            if (waterRawTint.length < needed) {
                waterRawTint = new int[needed];
            }
            return waterRawTint;
        }

        int[] ensureTopOpaqueY(int needed) {
            if (topOpaqueY.length < needed) {
                topOpaqueY = new int[needed];
            }
            return topOpaqueY;
        }

        int[] ensureTopWaterY(int needed) {
            if (topWaterY.length < needed) {
                topWaterY = new int[needed];
            }
            return topWaterY;
        }

        byte[] ensureTopWaterDrop(int needed) {
            if (topWaterDrop.length < needed) {
                topWaterDrop = new byte[needed];
            }
            return topWaterDrop;
        }
    }

    private static final class Emitter {
        private final ByteBuffer qOut;
        private final ByteBuffer iOut;
        private final int minBuildHeight;
        private final int strideLog2Bits;
        private int vertexCount;
        private int indexCount;
        private int minWorldY = Integer.MAX_VALUE;
        private int maxWorldY = Integer.MIN_VALUE;

        private Emitter(ByteBuffer qOut, ByteBuffer iOut, int minBuildHeight, int strideLog2) {
            this.qOut = qOut;
            this.iOut = iOut;
            this.minBuildHeight = minBuildHeight;
            this.strideLog2Bits = (strideLog2 & 0x7) << 19;
        }

        private int indexCount() {
            return indexCount;
        }

        private int quadCount() {
            return vertexCount >>> 2;
        }

        private boolean hasSpaceForQuad() {
            return qOut.remaining() >= QUAD_STRIDE_BYTES
                    && (iOut == null || iOut.remaining() >= 6 * Integer.BYTES);
        }

        private boolean emitAoTopQuad(
                int x, int y, int z, int sx, int sz,
                int lcx, int lcz, int secIdx, int normalIdx,
                int rgb24, int ao4, boolean flipDiagonal, int flags, int waterDropSub) {
            if (!hasSpaceForQuad()) {
                return false;
            }
            if (y < minWorldY) minWorldY = y;
            if (y > maxWorldY) maxWorldY = y;
            putQuadDescriptor(x, y, z, sx, sz, lcx, lcz, secIdx, normalIdx, rgb24, ao4, flipDiagonal, flags, waterDropSub);
            return true;
        }

        private boolean emitAoBottomQuad(
                int x, int y, int z, int sx, int sz,
                int lcx, int lcz, int secIdx, int normalIdx,
                int rgb24, int ao4, boolean flipDiagonal, int flags) {
            if (!hasSpaceForQuad()) {
                return false;
            }
            if (y < minWorldY) minWorldY = y;
            if (y > maxWorldY) maxWorldY = y;
            putQuadDescriptor(x, y, z, sx, sz, lcx, lcz, secIdx, normalIdx, rgb24, ao4, flipDiagonal, flags, 0);
            return true;
        }

        private boolean emitAoSideQuad(
                int xA, int zA, int xB, int zB, int yLo, int yHi,
                int lcx, int lcz, int secIdx, int normalIdx,
                int rgb24, int ao4, boolean flipDiagonal, int flags, int waterDropSub) {
            int anchorX = Math.min(xA, xB);
            int anchorZ = Math.min(zA, zB);
            int spanU = Math.max(Math.abs(xB - xA), Math.abs(zB - zA));
            int totalH = yHi - yLo;
            if (spanU <= 0 || totalH <= 0) {
                return true;
            }
            if (yLo < minWorldY) minWorldY = yLo;
            if (yHi > maxWorldY) maxWorldY = yHi;

            // Split rare >256-block sheer vertical cliffs so spanV-1 always fits in 8 bits (1..256)
            int curY = yLo;
            while (curY < yHi) {
                if (!hasSpaceForQuad()) {
                    return false;
                }
                int segH = Math.min(256, yHi - curY);
                int segDrop = (curY + segH == yHi) ? waterDropSub : 0;
                putQuadDescriptor(
                        anchorX, curY, anchorZ, spanU, segH,
                        lcx, lcz, secIdx, normalIdx, rgb24, ao4, flipDiagonal, flags, segDrop);
                curY += segH;
            }
            return true;
        }

        private boolean emitUniformSideQuad(
                int xA, int zA, int xB, int zB, int yLo, int yHi,
                int lcx, int lcz, int secIdx, int normalIdx,
                int rgb24, int flags, int waterDropSub) {
            return emitAoSideQuad(xA, zA, xB, zB, yLo, yHi, lcx, lcz, secIdx, normalIdx,
                    rgb24, 0, false, flags, waterDropSub);
        }

        private boolean emitCrossPair(
                int x, int worldY, int z, int stride,
                int lcx, int lcz, int secIdx, int rgb24, int flags, int subDrop) {
            if (qOut.remaining() < QUAD_STRIDE_BYTES * 2
                    || (iOut != null && iOut.remaining() < 12 * Integer.BYTES)) {
                return false;
            }
            if (worldY < minWorldY) minWorldY = worldY;
            if (worldY + stride > maxWorldY) maxWorldY = worldY + stride;
            putQuadDescriptor(x, worldY, z, stride, stride, lcx, lcz, secIdx, NORMAL_CROSS_A, rgb24, 0, false, flags, subDrop);
            putQuadDescriptor(x, worldY, z, stride, stride, lcx, lcz, secIdx, NORMAL_CROSS_B, rgb24, 0, false, flags, subDrop);
            return true;
        }

        /**
         * Emits one 16-byte {@code uvec4} quad descriptor (4 bytes/vertex, 16-byte GPU cache-line aligned):
         * <ul>
         *   <li>word0: x[0..6] | z[7..13] | shiftedY[14..23] | lcx[24..25] | lcz[26..27] | normal[28..30] | aoFlip[31]</li>
         *   <li>word1: rgb24[0..23] (0xRRGGBB) | ao0[24..25] | ao1[26..27] | ao2[28..29] | ao3[30..31]</li>
         *   <li>word2: texLayer[0..10] | secIdx[11..15] | extra5[16..20] | sky[21..24] | block[25..28] | isWater[29] | isGrassSide[30] | isFoliage[31]</li>
         *   <li>word3: (spanU-1)[0..6] | (spanV-1)[7..14] | waterDropSub[15..18]</li>
         * </ul>
         */
        private void putQuadDescriptor(
                int x, int worldY, int z, int spanU, int spanV,
                int lcx, int lcz, int secIdx, int normalIdx,
                int rgb24, int ao4, boolean flipDiagonal, int flags, int waterDropSub) {
            int shiftedY = clampInt(worldY - minBuildHeight, 0, 1023);
            int word0 = (x & 0x7F)
                    | ((z & 0x7F) << 7)
                    | (shiftedY << 14)
                    | ((lcx & 0x3) << 24)
                    | ((lcz & 0x3) << 26)
                    | ((normalIdx & 0x7) << 28)
                    | (flipDiagonal ? (1 << 31) : 0);
            int word1 = (rgb24 & 0x00FFFFFF) | ((ao4 & 0xFF) << 24);
            int word2 = flags | ((secIdx & 0x1F) << 11);
            int word3 = ((spanU - 1) & 0x7F)
                    | (((spanV - 1) & 0xFF) << 7)
                    | ((waterDropSub & 0xF) << 15)
                    | strideLog2Bits;

            int pos = qOut.position();
            qOut.putInt(pos, word0);
            qOut.putInt(pos + 4, word1);
            qOut.putInt(pos + 8, word2);
            qOut.putInt(pos + 12, word3);
            qOut.position(pos + QUAD_STRIDE_BYTES);

            int base = vertexCount;
            vertexCount += 4;
            putQuadIndices(base);
        }

        private void putQuadIndices(int base) {
            if (iOut != null) {
                iOut.putInt(base);
                iOut.putInt(base + 1);
                iOut.putInt(base + 2);
                iOut.putInt(base);
                iOut.putInt(base + 2);
                iOut.putInt(base + 3);
            }
            indexCount += 6;
        }

        private MeshResult successResult(
                int opaqueIndexCount, int cutoutIndexCount, int solidHorizonY, int[] opaqueDirQuads, int[] waterDirQuads) {
            int minY = (minWorldY <= maxWorldY) ? minWorldY : minBuildHeight;
            int maxY = (minWorldY <= maxWorldY) ? maxWorldY : minBuildHeight;
            return new MeshResult(
                    vertexCount, indexCount, opaqueIndexCount, cutoutIndexCount, false,
                    minY, maxY, solidHorizonY, opaqueDirQuads, waterDirQuads);
        }

        private MeshResult overflowResult(int opaqueIndexCount) {
            return new MeshResult(vertexCount, indexCount, opaqueIndexCount, true,
                    minBuildHeight, minBuildHeight, Integer.MIN_VALUE, EMPTY_OPAQUE_BUCKETS, EMPTY_WATER_BUCKETS);
        }
    }
}
