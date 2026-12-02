package com.disareus.vovklod.core.mesh;

import com.disareus.vovklod.core.downsample.VoxelMipDownsampler;
import com.disareus.vovklod.core.model.CanonicalPalette;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.core.model.VoxelSection;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;

/**
 * Pure-Java 6-face 3D Binary Greedy Mesher emitting ultra-compact 12-byte OpenGL vertices partitioned into
 * 6 contiguous directional buckets for CPU half-space backface culling, with 3D smooth AO and two-pass water.
 */
public final class VoxelGreedyMesher {
    public static final int TILE_CHUNK_SIDE = VoxelMipDownsampler.TILE_CHUNK_SIDE; // 4
    public static final int TILE_BLOCK_SIDE = VoxelMipDownsampler.TILE_BLOCK_SIDE; // 64
    public static final int VERTEX_STRIDE_BYTES = 12;

    public static final int DIR_BUCKET_COUNT = 6;
    public static final int WATER_BUCKET_COUNT = 5;
    // Directional bucket order in opaque VBO: +Y, +Z, +X, -Z, -X, -Y (-Y last so visible buckets coalesce cleanly!)
    public static final int BUCKET_POS_Y = 0;
    public static final int BUCKET_POS_Z = 1;
    public static final int BUCKET_POS_X = 2;
    public static final int BUCKET_NEG_Z = 3;
    public static final int BUCKET_NEG_X = 4;
    public static final int BUCKET_NEG_Y = 5;
    // Directional bucket order in water VBO: +Y, +Z, -Z, +X, -X
    public static final int WATER_BUCKET_POS_Y = 0;
    public static final int WATER_BUCKET_POS_Z = 1;
    public static final int WATER_BUCKET_NEG_Z = 2;
    public static final int WATER_BUCKET_POS_X = 3;
    public static final int WATER_BUCKET_NEG_X = 4;

    public static final int FLAG_SKIRT = 0x01;
    public static final int FLAG_SKY_EXPOSED = 0x02;
    public static final int FLAG_WATER = ColorResolver.FLAG_WATER; // 0x04
    public static final int FLAG_GRASS_SIDE = 0x08;

    public static final int NORMAL_POS_Y = ColorResolver.NORMAL_POS_Y; // 0
    public static final int NORMAL_NEG_Y = ColorResolver.NORMAL_NEG_Y; // 1
    public static final int NORMAL_POS_Z = ColorResolver.NORMAL_POS_Z; // 2
    public static final int NORMAL_NEG_Z = ColorResolver.NORMAL_NEG_Z; // 3
    public static final int NORMAL_POS_X = ColorResolver.NORMAL_POS_X; // 4
    public static final int NORMAL_NEG_X = ColorResolver.NORMAL_NEG_X; // 5

    // Rich Sodium/Voxy-calibrated 3D smooth AO curve for crisp cliff, canopy, and overhang depth at zero extra cost
    private static final int[] AO_BYTE_CURVE = {255, 212, 170, 132};
    private static final int[] EMPTY_OPAQUE_BUCKETS = new int[DIR_BUCKET_COUNT];
    private static final int[] EMPTY_WATER_BUCKETS = new int[WATER_BUCKET_COUNT];
    private static final boolean IS_LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    private static final ThreadLocal<MesherScratch> THREAD_SCRATCH = ThreadLocal.withInitial(MesherScratch::new);

    public record MeshResult(
            int vertexCount,
            int indexCount,
            int opaqueIndexCount,
            boolean overflowed,
            int minWorldY,
            int maxWorldY,
            int[] opaqueDirQuads,
            int[] waterDirQuads) {
        public MeshResult(int vertexCount, int indexCount, int opaqueIndexCount, boolean overflowed) {
            this(vertexCount, indexCount, opaqueIndexCount, overflowed,
                    Integer.MIN_VALUE, Integer.MAX_VALUE, EMPTY_OPAQUE_BUCKETS, EMPTY_WATER_BUCKETS);
        }

        public MeshResult(
                int vertexCount, int indexCount, int opaqueIndexCount, boolean overflowed, int minWorldY, int maxWorldY) {
            this(vertexCount, indexCount, opaqueIndexCount, overflowed,
                    minWorldY, maxWorldY, EMPTY_OPAQUE_BUCKETS, EMPTY_WATER_BUCKETS);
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

        CanonicalPalette lastBlockPalette = null;
        CanonicalPalette lastBiomePalette = null;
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
                if (chunkBlocks != lastBlockPalette) {
                    cachedBlockMap = buildPaletteMap(chunkBlocks, unifiedBlockPalette);
                    cachedBlockIdentity = isIdentityMap(cachedBlockMap);
                    lastBlockPalette = chunkBlocks;
                }
                if (chunkBiomes != lastBiomePalette) {
                    cachedBiomeMap = buildPaletteMap(chunkBiomes, unifiedBiomePalette);
                    cachedBiomeIdentity = isIdentityMap(cachedBiomeMap);
                    lastBiomePalette = chunkBiomes;
                }
                int[] blockMap = cachedBlockMap;
                int[] biomeMap = cachedBiomeMap;
                boolean identity = cachedBlockIdentity && cachedBiomeIdentity;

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
                        int remapped = identity ? rawUniform : remapVoxel(rawUniform, blockMap, biomeMap);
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
                        int[] secTmp = THREAD_SCRATCH.get().secUnpack1x;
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
                if (chunkBlocks != lastBlockPalette) {
                    cachedBlockMap = buildPaletteMap(chunkBlocks, unifiedBlockPalette);
                    cachedBlockIdentity = isIdentityMap(cachedBlockMap);
                    lastBlockPalette = chunkBlocks;
                }
                if (chunkBiomes != lastBiomePalette) {
                    cachedBiomeMap = buildPaletteMap(chunkBiomes, unifiedBiomePalette);
                    cachedBiomeIdentity = isIdentityMap(cachedBiomeMap);
                    lastBiomePalette = chunkBiomes;
                }
                int[] blockMap = cachedBlockMap;
                int[] biomeMap = cachedBiomeMap;
                boolean identity = cachedBlockIdentity && cachedBiomeIdentity;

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
                        int remapped = identity ? rawUniform : remapVoxel(rawUniform, blockMap, biomeMap);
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
        for (int bx = 0; bx < sizeX; bx++) {
            int xStart = bx * stride;
            int cIdx = xStart >> 4;
            VoxelChunkSnapshot chunk = (cIdx >= 0 && cIdx < edgeChunks.length) ? edgeChunks[cIdx] : null;
            if (chunk == null || chunk.nonEmptySectionCount() == 0) {
                continue;
            }
            int lxBase = xStart & 15;
            long bit = 1L << bx;
            if (stride == 1) {
                for (int by = 0; by < sizeY; by++) {
                    int v = chunk.voxelAtWorldY(lxBase, minWorldY + by, neighborLz);
                    if (!VoxelSection.isAir(v)) {
                        outNonAirMask[by] |= bit;
                        if (VoxelSection.isOpaque(v)) {
                            outOpaqueMask[by] |= bit;
                        }
                    }
                }
            } else {
                for (int by = 0; by < sizeY; by++) {
                    int yStart = minWorldY + by * stride;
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
                    // Require 100% opaque coverage so stride >= 2 terrain walls never open X-ray slits at height transitions
                    if (opaqueCount == fullCell) {
                        outOpaqueMask[by] |= bit;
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
        for (int bz = 0; bz < sizeZ; bz++) {
            int zStart = bz * stride;
            int cIdx = zStart >> 4;
            VoxelChunkSnapshot chunk = (cIdx >= 0 && cIdx < edgeChunks.length) ? edgeChunks[cIdx] : null;
            if (chunk == null || chunk.nonEmptySectionCount() == 0) {
                continue;
            }
            int lzBase = zStart & 15;
            long bit = 1L << bz;
            if (stride == 1) {
                for (int by = 0; by < sizeY; by++) {
                    int v = chunk.voxelAtWorldY(neighborLx, minWorldY + by, lzBase);
                    if (!VoxelSection.isAir(v)) {
                        outNonAirMask[by] |= bit;
                        if (VoxelSection.isOpaque(v)) {
                            outOpaqueMask[by] |= bit;
                        }
                    }
                }
            } else {
                for (int by = 0; by < sizeY; by++) {
                    int yStart = minWorldY + by * stride;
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

        TileMaterialCache matCache = new TileMaterialCache(blockPalette, biomePalette, colorResolver);
        MesherScratch scratch = THREAD_SCRATCH.get();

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
        boolean hasAnyWater = false;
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
                    hasAnyWater = true;
                    if (waterRawTint[xzIdx] < 0) {
                        waterRawTint[xzIdx] = matCache.tint(blkId, bioId, true, NORMAL_POS_Y);
                    }
                } else {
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

        Emitter emitter = new Emitter(vertexOut, indexOut, minBuildHeight);
        int activeSizeY = maxNonAirY + 1;
        int maxSlice = Math.max(xzCount, Math.max(sizeX, sizeZ) * activeSizeY);
        scratch.ensureSliceCapacity(maxSlice);
        if (scratch.metaDirty) {
            scratch.clearMeta(scratch.meta.length);
            scratch.metaDirty = false;
        }

        int[] opaqueDirQuads = new int[DIR_BUCKET_COUNT];
        int[] waterDirQuads = new int[WATER_BUCKET_COUNT];

        // Pass 1: All 6 opaque faces partitioned into 6 contiguous directional buckets (+Y, +Z, +X, -Z, -X, -Y)
        if (!meshOpaqueFaces(
                grid, activeSizeY, matCache,
                opaqueRawTint, topOpaqueY, minBuildHeight, minWorldY, stride, borderMasks,
                crossChunkMerge, opaqueDirQuads, emitter, scratch)) {
            scratch.metaDirty = true;
            return emitter.overflowResult(emitter.indexCount());
        }

        int opaqueIndexCount = emitter.indexCount();

        // Pass 2: Translucent water surface (+Y) and greedy-meshed exposed vertical water edges (+Z, -Z, +X, -X)
        if (hasAnyWater && !meshWaterFaces(
                volume1xOrNull, precomputedWaterDrops, grid, activeSizeY, matCache,
                waterRawTint, minBuildHeight, minWorldY, stride, borderMasks,
                crossChunkMerge, waterDirQuads, emitter, scratch)) {
            scratch.metaDirty = true;
            return emitter.overflowResult(opaqueIndexCount);
        }

        return emitter.successResult(opaqueIndexCount, opaqueDirQuads, waterDirQuads);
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

        // Build L1-cache-resident 64-bit X-row bitmasks (sizeX <= 64 always fits in 1 long)
        int rowCount = activeSizeY * sizeZ;
        long[] opaqueBits = scratch.ensureOpaqueBits(rowCount);
        for (int y = 0; y < activeSizeY; y++) {
            int yBase = y * planeStride;
            int rowIdxBase = y * sizeZ;
            for (int z = 0; z < sizeZ; z++) {
                int zOff = yBase + z * sizeX;
                long bits = 0L;
                for (int x = 0; x < sizeX; x++) {
                    if (VoxelSection.isOpaque(voxels[zOff + x])) {
                        bits |= (1L << x);
                    }
                }
                opaqueBits[rowIdxBase + z] = bits;
            }
        }

        long[] visX = scratch.ensureVisX(rowCount);

        // Emit in exact VBO bucket order: +Y (0), +Z (1), +X (2), -Z (3), -X (4), -Y (5)
        int qBefore = emitter.quadCount();
        if (!meshOpaqueHorizDir(true, grid, activeSizeY, opaqueBits, matCache, opaqueRawTint, topOpaqueY,
                minBuildHeight, minWorldY, stride, crossChunkMerge, emitter, scratch)) {
            return false;
        }
        opaqueDirQuads[BUCKET_POS_Y] = emitter.quadCount() - qBefore;

        qBefore = emitter.quadCount();
        if (!meshOpaqueZDir(true, grid, activeSizeY, opaqueBits, matCache, minBuildHeight, minWorldY, stride,
                borderMasks != null ? borderMasks.posZ() : null, crossChunkMerge, emitter, scratch)) {
            return false;
        }
        opaqueDirQuads[BUCKET_POS_Z] = emitter.quadCount() - qBefore;

        qBefore = emitter.quadCount();
        if (!meshOpaqueXDir(true, grid, activeSizeY, opaqueBits, visX, matCache, minBuildHeight, minWorldY, stride,
                borderMasks != null ? borderMasks.posX() : null, crossChunkMerge, emitter, scratch)) {
            return false;
        }
        opaqueDirQuads[BUCKET_POS_X] = emitter.quadCount() - qBefore;

        qBefore = emitter.quadCount();
        if (!meshOpaqueZDir(false, grid, activeSizeY, opaqueBits, matCache, minBuildHeight, minWorldY, stride,
                borderMasks != null ? borderMasks.negZ() : null, crossChunkMerge, emitter, scratch)) {
            return false;
        }
        opaqueDirQuads[BUCKET_NEG_Z] = emitter.quadCount() - qBefore;

        qBefore = emitter.quadCount();
        if (!meshOpaqueXDir(false, grid, activeSizeY, opaqueBits, visX, matCache, minBuildHeight, minWorldY, stride,
                borderMasks != null ? borderMasks.negX() : null, crossChunkMerge, emitter, scratch)) {
            return false;
        }
        opaqueDirQuads[BUCKET_NEG_X] = emitter.quadCount() - qBefore;

        qBefore = emitter.quadCount();
        if (!meshOpaqueHorizDir(false, grid, activeSizeY, opaqueBits, matCache, opaqueRawTint, topOpaqueY,
                minBuildHeight, minWorldY, stride, crossChunkMerge, emitter, scratch)) {
            return false;
        }
        opaqueDirQuads[BUCKET_NEG_Y] = emitter.quadCount() - qBefore;

        return true;
    }

    private static boolean meshOpaqueHorizDir(
            boolean isTop,
            VoxelMipDownsampler.VoxelVolume grid,
            int activeSizeY,
            long[] opaqueBits,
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
            boolean anyVisible = false;

            for (int z = 0; z < sizeZ; z++) {
                long rowBits = opaqueBits[rowIdxBase + z];
                if (rowBits == 0L) {
                    continue;
                }
                long nBits = nyInBounds ? opaqueBits[nyRowIdxBase + z] : 0L;
                long vis = rowBits & ~nBits;
                if (vis == 0L) {
                    continue;
                }
                int zOff = z * sizeX;
                int ay = y + nyOffset;
                int lcz = crossChunkMerge ? 0 : clampChunkLocal((z * stride) >> 4);

                while (vis != 0L) {
                    int x = Long.numberOfTrailingZeros(vis);
                    vis &= (vis - 1L);

                    int v = voxels[yBase + zOff + x];
                    int neighbor = nyInBounds ? voxels[nyBase + zOff + x] : 0;

                    int ao0;
                    int ao1;
                    int ao2;
                    int ao3;
                    if (isTop) {
                        ao0 = computeCornerAoHoriz(opaqueBits, sizeX, activeSizeY, sizeZ, x, ay, z, -1, -1);
                        ao1 = computeCornerAoHoriz(opaqueBits, sizeX, activeSizeY, sizeZ, x, ay, z, -1, 1);
                        ao2 = computeCornerAoHoriz(opaqueBits, sizeX, activeSizeY, sizeZ, x, ay, z, 1, 1);
                        ao3 = computeCornerAoHoriz(opaqueBits, sizeX, activeSizeY, sizeZ, x, ay, z, 1, -1);
                    } else {
                        ao0 = computeCornerAoHoriz(opaqueBits, sizeX, activeSizeY, sizeZ, x, ay, z, -1, -1);
                        ao1 = computeCornerAoHoriz(opaqueBits, sizeX, activeSizeY, sizeZ, x, ay, z, 1, -1);
                        ao2 = computeCornerAoHoriz(opaqueBits, sizeX, activeSizeY, sizeZ, x, ay, z, 1, 1);
                        ao3 = computeCornerAoHoriz(opaqueBits, sizeX, activeSizeY, sizeZ, x, ay, z, -1, 1);
                    }
                    int ao4 = packAo4(ao0, ao1, ao2, ao3);

                    int blockId = VoxelSection.blockId(v);
                    int biomeId = VoxelSection.biomeId(v);
                    int texLayer = matCache.texLayer(blockId, false, normalIdx);
                    int rawTint = matCache.tint(blockId, biomeId, false, normalIdx);
                    int tint = (isTop && y == topOpaqueY[zOff + x] && rawTint != 0xFFFFFF)
                            ? blend3x3Tint(opaqueRawTint, sizeX, x, z, rawTint)
                            : rawTint;
                    int rough = matCache.roughness(blockId, false, normalIdx);
                    int sky = (!VoxelSection.isAir(neighbor)) ? VoxelSection.skyLight(neighbor) : VoxelSection.skyLight(v);
                    int blk = (!VoxelSection.isAir(neighbor))
                            ? Math.max(VoxelSection.blockLight(v), VoxelSection.blockLight(neighbor))
                            : VoxelSection.blockLight(v);

                    int lcx = crossChunkMerge ? 0 : clampChunkLocal((x * stride) >> 4);
                    int baseFlags = VoxelSection.isSkyExposed(v) ? FLAG_SKY_EXPOSED : 0;

                    int idx = zOff + x;
                    scratch.meta[idx] = packSliceMeta(ao4, baseFlags, sky, blk, secIdx, lcx, lcz);
                    scratch.tex[idx] = (texLayer & 0x7FF) | ((rough & 0xF) << 12);
                    scratch.tint[idx] = tint & 0xFFFFFF;
                    anyVisible = true;
                }
            }
            if (anyVisible && !greedyEmitHoriz(
                    scratch, sizeX, sizeZ, isTop, worldYBase, stride, emitter)) {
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
            boolean anyVisible = false;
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
                        ? opaqueBits[rowIdxBase + az]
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

                while (vis != 0L) {
                    int x = Long.numberOfTrailingZeros(vis);
                    vis &= (vis - 1L);

                    int v = voxels[rowZ + x];
                    int neighbor = azInBounds ? voxels[rowAz + x] : 0;

                    int ao0;
                    int ao1;
                    int ao2;
                    int ao3;
                    if (isPosZ) {
                        ao0 = computeCornerAoZY(opaqueBits, sizeX, activeSizeY, sizeZ, x, y, az, -1, 1);
                        ao1 = computeCornerAoZY(opaqueBits, sizeX, activeSizeY, sizeZ, x, y, az, -1, -1);
                        ao2 = computeCornerAoZY(opaqueBits, sizeX, activeSizeY, sizeZ, x, y, az, 1, -1);
                        ao3 = computeCornerAoZY(opaqueBits, sizeX, activeSizeY, sizeZ, x, y, az, 1, 1);
                    } else {
                        ao0 = computeCornerAoZY(opaqueBits, sizeX, activeSizeY, sizeZ, x, y, az, 1, 1);
                        ao1 = computeCornerAoZY(opaqueBits, sizeX, activeSizeY, sizeZ, x, y, az, 1, -1);
                        ao2 = computeCornerAoZY(opaqueBits, sizeX, activeSizeY, sizeZ, x, y, az, -1, -1);
                        ao3 = computeCornerAoZY(opaqueBits, sizeX, activeSizeY, sizeZ, x, y, az, -1, 1);
                    }
                    int ao4 = packAo4(ao0, ao1, ao2, ao3);

                    int blockId = VoxelSection.blockId(v);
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
                    int baseFlags = (VoxelSection.isSkyExposed(v) ? FLAG_SKY_EXPOSED : 0)
                            | (grassOverhang ? FLAG_GRASS_SIDE : 0);

                    int idx = sliceRow + x;
                    scratch.meta[idx] = packSliceMeta(ao4, baseFlags, sky, blk, secIdx, lcx, lcz);
                    scratch.tex[idx] = (texLayer & 0x7FF) | ((rough & 0xF) << 12);
                    scratch.tint[idx] = tint & 0xFFFFFF;
                    anyVisible = true;
                }
            }
            if (anyVisible && !greedyEmitZSide(
                    scratch, sizeX, activeSizeY, isPosZ, z, minWorldY, stride, emitter)) {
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

        long activeXMask = 0L;
        if (isPosX) {
            for (int y = 0; y < activeSizeY; y++) {
                long edgeMask = (edgeMaskArr != null && y < edgeMaskArr.length) ? edgeMaskArr[y] : 0L;
                int rowBase = y * sizeZ;
                for (int z = 0; z < sizeZ; z++) {
                    int idx = rowBase + z;
                    long row = opaqueBits[idx];
                    long m = row & ~(row >>> 1);
                    if ((edgeMask & (1L << z)) != 0L) {
                        m &= ~posXEdgeBit;
                    }
                    visX[idx] = m;
                    activeXMask |= m;
                }
            }
        } else {
            for (int y = 0; y < activeSizeY; y++) {
                long edgeMask = (edgeMaskArr != null && y < edgeMaskArr.length) ? edgeMaskArr[y] : 0L;
                int rowBase = y * sizeZ;
                for (int z = 0; z < sizeZ; z++) {
                    int idx = rowBase + z;
                    long row = opaqueBits[idx];
                    long m = row & ~(row << 1);
                    if ((edgeMask & (1L << z)) != 0L) {
                        m &= ~1L;
                    }
                    visX[idx] = m;
                    activeXMask |= m;
                }
            }
        }

        while (activeXMask != 0L) {
            int x = Long.numberOfTrailingZeros(activeXMask);
            activeXMask &= (activeXMask - 1L);
            long bit = 1L << x;

            boolean anyVisible = false;
            int ax = x + nxOffset;
            boolean axInBounds = ax >= 0 && ax < sizeX;
            int lcx = crossChunkMerge ? 0 : clampChunkLocal((x * stride) >> 4);

            for (int y = 0; y < activeSizeY; y++) {
                int worldYBase = minWorldY + y * stride;
                int secIdx = crossChunkMerge ? 0 : clampSectionIndex((worldYBase - minBuildHeight) >> 4);
                int yBase = y * planeStride;
                int rowIdxBase = y * sizeZ;
                int sliceRow = y * sizeZ;

                for (int z = 0; z < sizeZ; z++) {
                    if ((visX[rowIdxBase + z] & bit) == 0L) {
                        continue;
                    }
                    int zBase = yBase + z * sizeX;
                    int v = voxels[zBase + x];
                    int neighbor = axInBounds ? voxels[zBase + ax] : 0;

                    int ao0;
                    int ao1;
                    int ao2;
                    int ao3;
                    if (isPosX) {
                        ao0 = computeCornerAoXY(opaqueBits, sizeX, activeSizeY, sizeZ, ax, y, z, 1, 1);
                        ao1 = computeCornerAoXY(opaqueBits, sizeX, activeSizeY, sizeZ, ax, y, z, 1, -1);
                        ao2 = computeCornerAoXY(opaqueBits, sizeX, activeSizeY, sizeZ, ax, y, z, -1, -1);
                        ao3 = computeCornerAoXY(opaqueBits, sizeX, activeSizeY, sizeZ, ax, y, z, -1, 1);
                    } else {
                        ao0 = computeCornerAoXY(opaqueBits, sizeX, activeSizeY, sizeZ, ax, y, z, -1, 1);
                        ao1 = computeCornerAoXY(opaqueBits, sizeX, activeSizeY, sizeZ, ax, y, z, -1, -1);
                        ao2 = computeCornerAoXY(opaqueBits, sizeX, activeSizeY, sizeZ, ax, y, z, 1, -1);
                        ao3 = computeCornerAoXY(opaqueBits, sizeX, activeSizeY, sizeZ, ax, y, z, 1, 1);
                    }
                    int ao4 = packAo4(ao0, ao1, ao2, ao3);

                    int blockId = VoxelSection.blockId(v);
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
                    int baseFlags = (VoxelSection.isSkyExposed(v) ? FLAG_SKY_EXPOSED : 0)
                            | (grassOverhang ? FLAG_GRASS_SIDE : 0);

                    int idx = sliceRow + z;
                    scratch.meta[idx] = packSliceMeta(ao4, baseFlags, sky, blk, secIdx, lcx, lcz);
                    scratch.tex[idx] = (texLayer & 0x7FF) | ((rough & 0xF) << 12);
                    scratch.tint[idx] = tint & 0xFFFFFF;
                    anyVisible = true;
                }
            }
            if (anyVisible && !greedyEmitXSide(
                    scratch, sizeZ, activeSizeY, isPosX, x, minWorldY, stride, emitter)) {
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

        // Build water and non-air bitmasks (nonAir = opaque | water) so vertical water walls cull against neighbor water & solid blocks!
        int rowCount = activeSizeY * sizeZ;
        long[] waterBits = scratch.ensureWaterBits(rowCount);
        long[] nonAirBits = scratch.ensureNonAirBits(rowCount);
        long[] opaqueBits = scratch.opaqueBits;
        for (int y = 0; y < activeSizeY; y++) {
            int yBase = y * planeStride;
            int rowIdxBase = y * sizeZ;
            for (int z = 0; z < sizeZ; z++) {
                int zOff = yBase + z * sizeX;
                long wBits = 0L;
                for (int x = 0; x < sizeX; x++) {
                    if (VoxelSection.isWater(voxels[zOff + x])) {
                        wBits |= (1L << x);
                    }
                }
                waterBits[rowIdxBase + z] = wBits;
                nonAirBits[rowIdxBase + z] = opaqueBits[rowIdxBase + z] | wBits;
            }
        }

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
            boolean anyVisible = false;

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
                    int tint = blend3x3Tint(waterRawTint, sizeX, x, z, rawTint);
                    int sky = VoxelSection.skyLight(v);
                    int blk = VoxelSection.blockLight(v);
                    int lcx = crossChunkMerge ? 0 : clampChunkLocal((x * stride) >> 4);
                    int baseFlags = FLAG_WATER | (VoxelSection.isSkyExposed(v) ? FLAG_SKY_EXPOSED : 0);

                    // Store depthBucket in aoSlot & topDrop in tex[12..15] so flat oceans merge cleanly at exact sea level
                    scratch.meta[idx] = packSliceMeta(depthBucket, baseFlags, sky, blk, secIdx, lcx, lcz);
                    scratch.tex[idx] = (texLayer & 0x7FF) | ((topDrop & 0xF) << 12);
                    scratch.tint[idx] = tint & 0xFFFFFF;
                    anyVisible = true;
                }
            }

            if (anyVisible && !greedyEmitWaterHoriz(scratch, sizeX, sizeZ, worldYBase, stride, emitter)) {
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
                boolean anyVisible = false;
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
                    int rowZ = y * planeStride + zOff;
                    int sliceRow = y * sizeX;

                    while (vis != 0L) {
                        int x = Long.numberOfTrailingZeros(vis);
                        vis &= (vis - 1L);

                        int colIdx = zOff + x;
                        int topDrop = (topWaterCellY != null && topWaterCellY[colIdx] == y)
                                ? (topWaterDrop[colIdx] & 0xFF)
                                : 0;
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
                        int tint = blend3x3Tint(waterRawTint, sizeX, x, z, rawTint);
                        int sky = VoxelSection.skyLight(v);
                        int blk = VoxelSection.blockLight(v);
                        int lcx = crossChunkMerge ? 0 : clampChunkLocal((x * stride) >> 4);
                        int baseFlags = FLAG_WATER | (VoxelSection.isSkyExposed(v) ? FLAG_SKY_EXPOSED : 0);

                        int idx = sliceRow + x;
                        scratch.meta[idx] = packSliceMeta(4, baseFlags, sky, blk, secIdx, lcx, lcz);
                        scratch.tex[idx] = (texLayer & 0x7FF) | ((topDrop & 0xF) << 12);
                        scratch.tint[idx] = tint & 0xFFFFFF;
                        anyVisible = true;
                    }
                }
                if (anyVisible && !greedyEmitWaterZSide(
                        scratch, sizeX, activeSizeY, dir == 0, z, minWorldY, stride, emitter)) {
                    return false;
                }
            }
            waterDirQuads[1 + dir] = emitter.quadCount() - qBefore;
        }

        // Exposed vertical water boundaries (+X = bucket 3, -X = bucket 4)
        long[] visX = scratch.ensureVisX(rowCount);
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
                        activeXMask |= m;
                    }
                }
            } else {
                for (int y = 0; y < activeSizeY; y++) {
                    long edgeMask = (edgeNegX != null && y < edgeNegX.length) ? edgeNegX[y] : 0L;
                    int rowBase = y * sizeZ;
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
                        activeXMask |= m;
                    }
                }
            }

            while (activeXMask != 0L) {
                int x = Long.numberOfTrailingZeros(activeXMask);
                activeXMask &= (activeXMask - 1L);
                long bit = 1L << x;
                boolean isOuterEdgeX = (x == edgeX);
                int lcx = crossChunkMerge ? 0 : clampChunkLocal((x * stride) >> 4);
                boolean anyVisible = false;

                for (int y = 0; y < activeSizeY; y++) {
                    int worldYBase = minWorldY + y * stride;
                    int secIdx = crossChunkMerge ? 0 : clampSectionIndex((worldYBase - minBuildHeight) >> 4);
                    int yBase = y * planeStride;
                    int rowIdxBase = y * sizeZ;
                    int sliceRow = y * sizeZ;

                    for (int z = 0; z < sizeZ; z++) {
                        if ((visX[rowIdxBase + z] & bit) == 0L) {
                            continue;
                        }
                        int colIdx = z * sizeX + x;
                        int topDrop = (topWaterCellY != null && topWaterCellY[colIdx] == y)
                                ? (topWaterDrop[colIdx] & 0xFF)
                                : 0;
                        if (isOuterEdgeX && topDrop > 0 && outerXRows != null) {
                            int neededRows = stride - topDrop;
                            int rowOff = y * sizeZ + z;
                            if (rowOff < outerXRows.length && (outerXRows[rowOff] & 0xFF) >= neededRows) {
                                continue; // Neighbor covers exact lowered water surface height (e.g. ocean Y=63)
                            }
                        }

                        int v = voxels[yBase + z * sizeX + x];
                        int blkId = VoxelSection.blockId(v);
                        int bioId = VoxelSection.biomeId(v);
                        int texLayer = matCache.texLayer(blkId, true, NORMAL_POS_Z);
                        int rawTint = matCache.tint(blkId, bioId, true, NORMAL_POS_Z);
                        int tint = blend3x3Tint(waterRawTint, sizeX, x, z, rawTint);
                        int sky = VoxelSection.skyLight(v);
                        int blk = VoxelSection.blockLight(v);
                        int lcz = crossChunkMerge ? 0 : clampChunkLocal((z * stride) >> 4);
                        int baseFlags = FLAG_WATER | (VoxelSection.isSkyExposed(v) ? FLAG_SKY_EXPOSED : 0);

                        int idx = sliceRow + z;
                        scratch.meta[idx] = packSliceMeta(4, baseFlags, sky, blk, secIdx, lcx, lcz);
                        scratch.tex[idx] = (texLayer & 0x7FF) | ((topDrop & 0xF) << 12);
                        scratch.tint[idx] = tint & 0xFFFFFF;
                        anyVisible = true;
                    }
                }
                if (anyVisible && !greedyEmitWaterXSide(
                        scratch, sizeZ, activeSizeY, dir == 0, x, minWorldY, stride, emitter)) {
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
            int sizeZ,
            boolean isTop,
            int worldYBase,
            int stride,
            Emitter emitter) {
        int faceY = isTop ? (worldYBase + stride) : worldYBase;
        int normalIdx = isTop ? NORMAL_POS_Y : NORMAL_NEG_Y;
        int[] sMeta = scratch.meta;
        int[] sTex = scratch.tex;
        int[] sTint = scratch.tint;

        for (int z = 0; z < sizeZ; z++) {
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
                while (z + h < sizeZ) {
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
                int texLayer = tex & 0xFFF;
                int rough = (tex >>> 12) & 0xF;

                int flags = packFlags(baseFlags, texLayer, rough, sky, blk);
                int rgba0 = packRgbaByte(tint, aoByte(ao4, 0));
                int rgba1 = packRgbaByte(tint, aoByte(ao4, 1));
                int rgba2 = packRgbaByte(tint, aoByte(ao4, 2));
                int rgba3 = packRgbaByte(tint, aoByte(ao4, 3));
                boolean flip = (aoIdx(ao4, 0) + aoIdx(ao4, 2)) > (aoIdx(ao4, 1) + aoIdx(ao4, 3));

                int x0 = x * stride;
                int z0 = z * stride;
                int sx = w * stride;
                int sz = h * stride;
                boolean ok = isTop
                        ? emitter.emitAoTopQuad(x0, faceY, z0, sx, sz, lcx, lcz, secIdx, normalIdx,
                                rgba0, rgba1, rgba2, rgba3, flip, flags)
                        : emitter.emitAoBottomQuad(x0, faceY, z0, sx, sz, lcx, lcz, secIdx, normalIdx,
                                rgba0, rgba1, rgba2, rgba3, flip, flags);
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
            int sizeZ,
            int worldYBase,
            int stride,
            Emitter emitter) {
        int faceY = worldYBase + stride;
        int[] sMeta = scratch.meta;
        int[] sTex = scratch.tex;
        int[] sTint = scratch.tint;

        for (int z = 0; z < sizeZ; z++) {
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
                while (z + h < sizeZ) {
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
                int rgba = packRgbaByte(tint, 255);
                if (!emitter.emitAoTopQuad(
                        x * stride, exactFaceY, z * stride, w * stride, h * stride,
                        lcx, lcz, secIdx, NORMAL_POS_Y, rgba, rgba, rgba, rgba, false, flags)) {
                    return false;
                }
                x += w - 1;
            }
        }
        return true;
    }

    private static boolean greedyEmitWaterZSide(
            MesherScratch scratch,
            int sizeX,
            int sizeY,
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

        for (int y = 0; y < sizeY; y++) {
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
                while (y + h < sizeY) {
                    int rowBase = (y + h) * sizeX + x;
                    for (int dx = 0; dx < w; dx++) {
                        int nIdx = rowBase + dx;
                        if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                            break outer;
                        }
                    }
                    h++;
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
                int rgba = packRgbaByte(tint, 255);
                int x0 = x * stride;
                int x1 = x0 + w * stride;
                int yLo = minWorldY + y * stride;
                int yHi = Math.max(yLo + 1, (yLo + h * stride) - topDrop);
                int xA = isPosZ ? x0 : x1;
                int xB = isPosZ ? x1 : x0;

                if (!emitter.emitUniformSideQuad(
                        xA, faceZ, xB, faceZ, yLo, yHi, lcx, lcz, secIdx, normalIdx, rgba, flags)) {
                    return false;
                }
                x += w - 1;
            }
        }
        return true;
    }

    private static boolean greedyEmitWaterXSide(
            MesherScratch scratch,
            int sizeZ,
            int sizeY,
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

        for (int y = 0; y < sizeY; y++) {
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
                while (y + h < sizeY) {
                    int rowBase = (y + h) * sizeZ + z;
                    for (int dz = 0; dz < w; dz++) {
                        int nIdx = rowBase + dz;
                        if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                            break outer;
                        }
                    }
                    h++;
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
                int rgba = packRgbaByte(tint, 255);
                int z0 = z * stride;
                int z1 = z0 + w * stride;
                int yLo = minWorldY + y * stride;
                int yHi = Math.max(yLo + 1, (yLo + h * stride) - topDrop);
                int zA = isPosX ? z1 : z0;
                int zB = isPosX ? z0 : z1;

                if (!emitter.emitUniformSideQuad(
                        faceX, zA, faceX, zB, yLo, yHi, lcx, lcz, secIdx, normalIdx, rgba, flags)) {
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
            int sizeY,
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

        for (int y = 0; y < sizeY; y++) {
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
                while (y + h < sizeY) {
                    int rowBase = (y + h) * sizeX + x;
                    for (int dx = 0; dx < w; dx++) {
                        int nIdx = rowBase + dx;
                        if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                            break outer;
                        }
                    }
                    h++;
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
                int texLayer = tex & 0xFFF;
                int rough = (tex >>> 12) & 0xF;

                int flags = packFlags(baseFlags, texLayer, rough, sky, blk);
                int rgba0 = packRgbaByte(tint, aoByte(ao4, 0));
                int rgba1 = packRgbaByte(tint, aoByte(ao4, 1));
                int rgba2 = packRgbaByte(tint, aoByte(ao4, 2));
                int rgba3 = packRgbaByte(tint, aoByte(ao4, 3));
                boolean flip = (aoIdx(ao4, 0) + aoIdx(ao4, 2)) > (aoIdx(ao4, 1) + aoIdx(ao4, 3));

                int x0 = x * stride;
                int x1 = x0 + w * stride;
                int yLo = minWorldY + y * stride;
                int yHi = yLo + h * stride;
                int xA = isPosZ ? x0 : x1;
                int xB = isPosZ ? x1 : x0;

                if (!emitter.emitAoSideQuad(
                        xA, faceZ, xB, faceZ, yLo, yHi,
                        lcx, lcz, secIdx, normalIdx, rgba0, rgba1, rgba2, rgba3, flip, flags)) {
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
            int sizeY,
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

        for (int y = 0; y < sizeY; y++) {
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
                while (y + h < sizeY) {
                    int rowBase = (y + h) * sizeZ + z;
                    for (int dz = 0; dz < w; dz++) {
                        int nIdx = rowBase + dz;
                        if (sMeta[nIdx] != meta || sTex[nIdx] != tex || sTint[nIdx] != tint) {
                            break outer;
                        }
                    }
                    h++;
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
                int texLayer = tex & 0xFFF;
                int rough = (tex >>> 12) & 0xF;

                int flags = packFlags(baseFlags, texLayer, rough, sky, blk);
                int rgba0 = packRgbaByte(tint, aoByte(ao4, 0));
                int rgba1 = packRgbaByte(tint, aoByte(ao4, 1));
                int rgba2 = packRgbaByte(tint, aoByte(ao4, 2));
                int rgba3 = packRgbaByte(tint, aoByte(ao4, 3));
                boolean flip = (aoIdx(ao4, 0) + aoIdx(ao4, 2)) > (aoIdx(ao4, 1) + aoIdx(ao4, 3));

                int z0 = z * stride;
                int z1 = z0 + w * stride;
                int yLo = minWorldY + y * stride;
                int yHi = yLo + h * stride;
                int zA = isPosX ? z1 : z0;
                int zB = isPosX ? z0 : z1;

                if (!emitter.emitAoSideQuad(
                        faceX, zA, faceX, zB, yLo, yHi,
                        lcx, lcz, secIdx, normalIdx, rgba0, rgba1, rgba2, rgba3, flip, flags)) {
                    return false;
                }
                z += w - 1;
            }
        }
        return true;
    }

    private static boolean isOpaqueBit(
            long[] opaqueBits, int sizeX, int activeSizeY, int sizeZ, int x, int y, int z) {
        return x >= 0 && x < sizeX && y >= 0 && y < activeSizeY && z >= 0 && z < sizeZ
                && ((opaqueBits[y * sizeZ + z] & (1L << x)) != 0L);
    }

    private static int computeCornerAoHoriz(
            long[] opaqueBits, int sizeX, int activeSizeY, int sizeZ,
            int x, int ay, int z, int dx, int dz) {
        if (ay < 0 || ay >= activeSizeY) {
            return 0;
        }
        boolean s1 = isOpaqueBit(opaqueBits, sizeX, activeSizeY, sizeZ, x + dx, ay, z);
        boolean s2 = isOpaqueBit(opaqueBits, sizeX, activeSizeY, sizeZ, x, ay, z + dz);
        boolean c = isOpaqueBit(opaqueBits, sizeX, activeSizeY, sizeZ, x + dx, ay, z + dz);
        return (s1 && s2) ? 3 : ((s1 ? 1 : 0) + (s2 ? 1 : 0) + (c ? 1 : 0));
    }

    private static int computeCornerAoZY(
            long[] opaqueBits, int sizeX, int activeSizeY, int sizeZ,
            int x, int y, int az, int dx, int dy) {
        if (az < 0 || az >= sizeZ) {
            return 0;
        }
        boolean s1 = isOpaqueBit(opaqueBits, sizeX, activeSizeY, sizeZ, x + dx, y, az);
        boolean s2 = isOpaqueBit(opaqueBits, sizeX, activeSizeY, sizeZ, x, y + dy, az);
        boolean c = isOpaqueBit(opaqueBits, sizeX, activeSizeY, sizeZ, x + dx, y + dy, az);
        return (s1 && s2) ? 3 : ((s1 ? 1 : 0) + (s2 ? 1 : 0) + (c ? 1 : 0));
    }

    private static int computeCornerAoXY(
            long[] opaqueBits, int sizeX, int activeSizeY, int sizeZ,
            int ax, int y, int z, int dz, int dy) {
        if (ax < 0 || ax >= sizeX) {
            return 0;
        }
        boolean s1 = isOpaqueBit(opaqueBits, sizeX, activeSizeY, sizeZ, ax, y, z + dz);
        boolean s2 = isOpaqueBit(opaqueBits, sizeX, activeSizeY, sizeZ, ax, y + dy, z);
        boolean c = isOpaqueBit(opaqueBits, sizeX, activeSizeY, sizeZ, ax, y + dy, z + dz);
        return (s1 && s2) ? 3 : ((s1 ? 1 : 0) + (s2 ? 1 : 0) + (c ? 1 : 0));
    }

    private static int packAo4(int ao0, int ao1, int ao2, int ao3) {
        return (ao0 & 3) | ((ao1 & 3) << 2) | ((ao2 & 3) << 4) | ((ao3 & 3) << 6);
    }

    private static int aoIdx(int ao4, int corner) {
        return (ao4 >>> (corner * 2)) & 3;
    }

    private static int aoByte(int ao4, int corner) {
        return AO_BYTE_CURVE[aoIdx(ao4, corner)];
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

    private static int remapVoxel(int voxel, int[] blockMap, int[] biomeMap) {
        int srcBlock = VoxelSection.blockId(voxel);
        if (srcBlock <= 0) {
            return 0;
        }
        int dstBlock = srcBlock < blockMap.length ? blockMap[srcBlock] : 0;
        if (dstBlock <= 0) {
            return 0;
        }
        int srcBiome = VoxelSection.biomeId(voxel);
        int dstBiome = srcBiome < biomeMap.length ? biomeMap[srcBiome] : 0;
        return VoxelSection.pack(
                dstBlock,
                dstBiome,
                VoxelSection.skyLight(voxel),
                VoxelSection.blockLight(voxel),
                VoxelSection.isWater(voxel),
                VoxelSection.isSkyExposed(voxel),
                VoxelSection.isFoliageOrSurface(voxel));
    }

    private static int blend3x3Tint(int[] tintGrid, int width, int cx, int cz, int fallbackRgb) {
        int rSum = 0;
        int gSum = 0;
        int bSum = 0;
        int count = 0;
        int zMin = Math.max(0, cz - 1);
        int zMax = Math.min(width - 1, cz + 1);
        int xMin = Math.max(0, cx - 1);
        int xMax = Math.min(width - 1, cx + 1);
        for (int nz = zMin; nz <= zMax; nz++) {
            int rowBase = nz * width;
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

    private static int packRgbaByte(int rgb, int alphaByte) {
        int r = (rgb >>> 16) & 0xFF;
        int g = (rgb >>> 8) & 0xFF;
        int b = rgb & 0xFF;
        int a = alphaByte & 0xFF;
        return IS_LITTLE_ENDIAN
                ? (r | (g << 8) | (b << 16) | (a << 24))
                : ((r << 24) | (g << 16) | (b << 8) | a);
    }

    /**
     * Packs 12-byte vertex flags into 32 bits:
     * bits 0..10  : texLayer (0..2047)
     * bits 11..15 : sectionYIndex (0..31)
     * bits 16..20 : extra (roughness 0..15 or waterDepth 1..31)
     * bits 21..24 : skyLight (0..15)
     * bits 25..28 : blockLight (0..15)
     * bit  29     : isWater
     * bit  30     : isGrassSide
     */
    private static int packFlags(int baseFlags, int texLayer, int extra5, int skyLight, int blockLight) {
        return (texLayer & 0x7FF)
                | ((extra5 & 0x1F) << 16)
                | ((skyLight & 0xF) << 21)
                | ((blockLight & 0xF) << 25)
                | (((baseFlags & FLAG_WATER) != 0 ? 1 : 0) << 29)
                | (((baseFlags & FLAG_GRASS_SIDE) != 0 ? 1 : 0) << 30);
    }

    private static final class TileMaterialCache {
        private final String[] blockKeys;
        private final String[] biomeKeys;
        private final ColorResolver resolver;
        private final int[] texLayers;
        private final int[] roughness;
        private final int[] grassSide;
        private final int[] tintCache;
        private final int biomeCount;

        TileMaterialCache(CanonicalPalette blocks, CanonicalPalette biomes, ColorResolver resolver) {
            this.blockKeys = blocks.snapshotKeys().toArray(String[]::new);
            this.biomeKeys = biomes.snapshotKeys().toArray(String[]::new);
            this.resolver = resolver;
            this.biomeCount = Math.max(1, biomeKeys.length);

            int slots = Math.max(1, blockKeys.length) * 6; // 3 face groups * 2 (opaque/water)
            this.texLayers = new int[slots];
            this.roughness = new int[slots];
            this.grassSide = new int[Math.max(1, blockKeys.length)];
            Arrays.fill(this.texLayers, -1);
            Arrays.fill(this.roughness, -1);
            Arrays.fill(this.grassSide, -1);

            int tintCap = Math.min(65536, slots * biomeCount);
            this.tintCache = new int[tintCap];
            Arrays.fill(this.tintCache, -1);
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

        int tint(int blockId, int biomeId, boolean isWater, int normalIdx) {
            int b = (blockId >= 0 && blockId < blockKeys.length) ? blockId : 0;
            int bio = (biomeId >= 0 && biomeId < biomeKeys.length) ? biomeId : 0;
            int slot = ((bio * blockKeys.length + b) * 3 + faceGroup(normalIdx)) * 2 + (isWater ? 1 : 0);
            if (slot < tintCache.length) {
                int cached = tintCache[slot];
                if (cached >= 0) {
                    return cached;
                }
                int resolved = resolver.resolveVertexTintRgb(blockKeys[b], biomeKeys[bio], isWater, normalIdx) & 0xFFFFFF;
                tintCache[slot] = resolved;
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

        long[] opaqueBits = new long[4096];
        long[] visX = new long[4096];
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

        long[] ensureVisX(int needed) {
            if (visX.length < needed) {
                visX = new long[Math.max(needed, visX.length * 2)];
            }
            return visX;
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
        private final ByteBuffer vOut;
        private final ByteBuffer iOut;
        private final boolean nativeOrder;
        private final int minBuildHeight;
        private int vertexCount;
        private int indexCount;
        private int minWorldY = Integer.MAX_VALUE;
        private int maxWorldY = Integer.MIN_VALUE;

        private Emitter(ByteBuffer vOut, ByteBuffer iOut, int minBuildHeight) {
            this.vOut = vOut;
            this.iOut = iOut;
            this.nativeOrder = vOut.order() == ByteOrder.nativeOrder();
            this.minBuildHeight = minBuildHeight;
        }

        private int indexCount() {
            return indexCount;
        }

        private int quadCount() {
            return vertexCount >>> 2;
        }

        private boolean hasSpaceForQuad() {
            return vOut.remaining() >= VERTEX_STRIDE_BYTES * 4
                    && (iOut == null || iOut.remaining() >= 6 * Integer.BYTES);
        }

        private boolean emitAoTopQuad(
                int x, int y, int z, int sx, int sz,
                int lcx, int lcz, int secIdx, int normalIdx,
                int rgba0, int rgba1, int rgba2, int rgba3,
                boolean flipDiagonal, int flags) {
            if (!hasSpaceForQuad()) {
                return false;
            }
            if (y < minWorldY) minWorldY = y;
            if (y > maxWorldY) maxWorldY = y;
            int attrBits = packHighAttr(lcx, lcz, normalIdx, (flags & (1 << 30)) != 0);
            int fullFlags = flags | ((secIdx & 0x1F) << 11);
            int base = vertexCount;
            // Rotate vertex order by 1 for flipped AO diagonal so EVERY quad uses the exact same static (0,1,2,0,2,3) IBO!
            if (flipDiagonal) {
                putVertex(x, y, z + sz, attrBits, rgba1, fullFlags);
                putVertex(x + sx, y, z + sz, attrBits, rgba2, fullFlags);
                putVertex(x + sx, y, z, attrBits, rgba3, fullFlags);
                putVertex(x, y, z, attrBits, rgba0, fullFlags);
            } else {
                putVertex(x, y, z, attrBits, rgba0, fullFlags);
                putVertex(x, y, z + sz, attrBits, rgba1, fullFlags);
                putVertex(x + sx, y, z + sz, attrBits, rgba2, fullFlags);
                putVertex(x + sx, y, z, attrBits, rgba3, fullFlags);
            }
            putQuadIndices(base);
            return true;
        }

        private boolean emitAoBottomQuad(
                int x, int y, int z, int sx, int sz,
                int lcx, int lcz, int secIdx, int normalIdx,
                int rgba0, int rgba1, int rgba2, int rgba3,
                boolean flipDiagonal, int flags) {
            if (!hasSpaceForQuad()) {
                return false;
            }
            if (y < minWorldY) minWorldY = y;
            if (y > maxWorldY) maxWorldY = y;
            int attrBits = packHighAttr(lcx, lcz, normalIdx, (flags & (1 << 30)) != 0);
            int fullFlags = flags | ((secIdx & 0x1F) << 11);
            int base = vertexCount;
            if (flipDiagonal) {
                putVertex(x + sx, y, z, attrBits, rgba1, fullFlags);
                putVertex(x + sx, y, z + sz, attrBits, rgba2, fullFlags);
                putVertex(x, y, z + sz, attrBits, rgba3, fullFlags);
                putVertex(x, y, z, attrBits, rgba0, fullFlags);
            } else {
                putVertex(x, y, z, attrBits, rgba0, fullFlags);
                putVertex(x + sx, y, z, attrBits, rgba1, fullFlags);
                putVertex(x + sx, y, z + sz, attrBits, rgba2, fullFlags);
                putVertex(x, y, z + sz, attrBits, rgba3, fullFlags);
            }
            putQuadIndices(base);
            return true;
        }

        private boolean emitAoSideQuad(
                int xA, int zA, int xB, int zB, int yLo, int yHi,
                int lcx, int lcz, int secIdx, int normalIdx,
                int rgba0, int rgba1, int rgba2, int rgba3,
                boolean flipDiagonal, int flags) {
            if (!hasSpaceForQuad()) {
                return false;
            }
            if (yLo < minWorldY) minWorldY = yLo;
            if (yHi > maxWorldY) maxWorldY = yHi;
            int attrBits = packHighAttr(lcx, lcz, normalIdx, (flags & (1 << 30)) != 0);
            int fullFlags = flags | ((secIdx & 0x1F) << 11);
            int base = vertexCount;
            if (flipDiagonal) {
                putVertex(xA, yLo, zA, attrBits, rgba1, fullFlags);
                putVertex(xB, yLo, zB, attrBits, rgba2, fullFlags);
                putVertex(xB, yHi, zB, attrBits, rgba3, fullFlags);
                putVertex(xA, yHi, zA, attrBits, rgba0, fullFlags);
            } else {
                putVertex(xA, yHi, zA, attrBits, rgba0, fullFlags);
                putVertex(xA, yLo, zA, attrBits, rgba1, fullFlags);
                putVertex(xB, yLo, zB, attrBits, rgba2, fullFlags);
                putVertex(xB, yHi, zB, attrBits, rgba3, fullFlags);
            }
            putQuadIndices(base);
            return true;
        }

        private boolean emitUniformSideQuad(
                int xA, int zA, int xB, int zB, int yLo, int yHi,
                int lcx, int lcz, int secIdx, int normalIdx,
                int rgba, int flags) {
            return emitAoSideQuad(xA, zA, xB, zB, yLo, yHi, lcx, lcz, secIdx, normalIdx,
                    rgba, rgba, rgba, rgba, false, flags);
        }

        private void putVertex(int x, int worldY, int z, int highAttrBits, int packedColorAo, int fullFlags) {
            int shiftedY = clampInt(worldY - minBuildHeight, 0, 1023);
            int posAttr = (x & 0x7F) | ((z & 0x7F) << 7) | (shiftedY << 14) | highAttrBits;
            int colorWord = nativeOrder ? packedColorAo : Integer.reverseBytes(packedColorAo);
            int pos = vOut.position();
            vOut.putInt(pos, posAttr);
            vOut.putInt(pos + 4, colorWord);
            vOut.putInt(pos + 8, fullFlags);
            vOut.position(pos + VERTEX_STRIDE_BYTES);
            vertexCount++;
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

        private static int packHighAttr(int localChunkX, int localChunkZ, int normalIdx, boolean isGrassSide) {
            return ((localChunkX & 0x3) << 24)
                    | ((localChunkZ & 0x3) << 26)
                    | ((normalIdx & 0x7) << 28)
                    | (isGrassSide ? (1 << 31) : 0);
        }

        private MeshResult successResult(int opaqueIndexCount, int[] opaqueDirQuads, int[] waterDirQuads) {
            int minY = (minWorldY <= maxWorldY) ? minWorldY : minBuildHeight;
            int maxY = (minWorldY <= maxWorldY) ? maxWorldY : minBuildHeight;
            return new MeshResult(vertexCount, indexCount, opaqueIndexCount, false, minY, maxY, opaqueDirQuads, waterDirQuads);
        }

        private MeshResult overflowResult(int opaqueIndexCount) {
            return new MeshResult(vertexCount, indexCount, opaqueIndexCount, true,
                    minBuildHeight, minBuildHeight, EMPTY_OPAQUE_BUCKETS, EMPTY_WATER_BUCKETS);
        }
    }
}
