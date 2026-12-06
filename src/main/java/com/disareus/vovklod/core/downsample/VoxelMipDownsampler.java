package com.disareus.vovklod.core.downsample;

import com.disareus.vovklod.core.model.VoxelSection;

import java.util.Objects;

/**
 * Pure-Java isotropic {@code 2x2x2} 3D MIP downsampler preserving vertical strata, foliage silhouettes, and water depth.
 */
public final class VoxelMipDownsampler {
    public static final int TILE_CHUNK_SIDE = 4;
    public static final int TILE_BLOCK_SIDE = TILE_CHUNK_SIDE * VoxelSection.SIDE; // 64

    private static final ThreadLocal<MipScratch> SCRATCH = ThreadLocal.withInitial(MipScratch::new);

    private VoxelMipDownsampler() {
    }

    public static void clearThreadScratch() {
        SCRATCH.remove();
    }

    /**
     * Dense {@code (sizeX x sizeY x sizeZ)} voxel volume indexed as {@code (y * sizeZ + z) * sizeX + x}.
     */
    public record VoxelVolume(int sizeX, int sizeY, int sizeZ, int minWorldY, int stride, int[] voxels) {
        public VoxelVolume {
            if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) {
                throw new IllegalArgumentException("Volume dimensions must be > 0");
            }
            if (stride < 1 || (stride & (stride - 1)) != 0) {
                throw new IllegalArgumentException("stride must be a power of 2: " + stride);
            }
            Objects.requireNonNull(voxels, "voxels");
            int expected = Math.multiplyExact(Math.multiplyExact(sizeX, sizeY), sizeZ);
            if (voxels.length != expected) {
                throw new IllegalArgumentException("Expected " + expected + " voxels, got " + voxels.length);
            }
        }

        public int index(int x, int y, int z) {
            return (y * sizeZ + z) * sizeX + x;
        }

        public int get(int x, int y, int z) {
            if (x < 0 || x >= sizeX || y < 0 || y >= sizeY || z < 0 || z >= sizeZ) {
                return 0;
            }
            return voxels[index(x, y, z)];
        }
    }

    /**
     * Downsamples a {@code 1x} {@link VoxelVolume} through aligned {@code 2x2x2} MIP steps until {@code targetStride}.
     */
    public static VoxelVolume downsample(VoxelVolume source1x, int targetStride) {
        Objects.requireNonNull(source1x, "source1x");
        if (source1x.stride() != 1) {
            throw new IllegalArgumentException("Expected source stride 1, got " + source1x.stride());
        }
        if (targetStride < 1 || (targetStride & (targetStride - 1)) != 0 || targetStride > 16) {
            throw new IllegalArgumentException("Invalid targetStride: " + targetStride);
        }
        if (targetStride == 1) {
            return source1x;
        }

        MipScratch scratch = SCRATCH.get();
        VoxelVolume current = source1x;
        while (current.stride() < targetStride) {
            current = downsampleStep(current, scratch);
        }
        return current;
    }

    /**
     * Performs a single aligned {@code 2x2x2 -> 1} 3D MIP aggregation step.
     */
    public static VoxelVolume downsampleStep(VoxelVolume child) {
        return downsampleStep(child, SCRATCH.get());
    }

    /**
     * Downsamples a single {@code 16x16x16} section ({@code sec1x}, indexed as {@code (ly<<8)|(lz<<4)|lx}) directly
     * inside L1-cache scratch buffers to {@code targetStride} ({@code 2, 4, 8, 16}), writing both coarse voxels
     * and exact {@code waterTopDrop} ({@code 0..targetStride-1}, or {@code -1} for non-water) into {@code dstVoxels}
     * and {@code dstWaterDrops} (length {@code (16/targetStride)^3}).
     */
    public static void downsampleSection(
            int[] sec1x, int targetStride, int[] dstVoxels, byte[] dstWaterDrops) {
        if (targetStride != 2 && targetStride != 4 && targetStride != 8 && targetStride != 16) {
            throw new IllegalArgumentException("Unsupported section targetStride: " + targetStride);
        }
        MipScratch scratch = SCRATCH.get();
        int[] srcVox = sec1x;
        // Start with null srcDrop at stride=1: waterDropAt() reads directly from srcVox ONLY for water octets (skips 4096-loop on dry sections!)
        byte[] srcDrop = null;

        int curSide = VoxelSection.SIDE;
        int curStride = 1;
        boolean useA = true;
        while (curStride < targetStride) {
            int nextSide = curSide >>> 1;
            boolean finalStep = (curStride << 1) == targetStride;
            int[] nextVox = finalStep ? dstVoxels : (useA ? scratch.secBufA : scratch.secBufB);
            byte[] nextDrop = finalStep ? dstWaterDrops : (useA ? scratch.dropB : scratch.dropA);
            downsampleCubeStep(srcVox, srcDrop, curSide, curStride, nextVox, nextDrop, scratch);
            srcVox = nextVox;
            srcDrop = nextDrop;
            curSide = nextSide;
            curStride <<= 1;
            useA = !useA;
        }
    }

    /**
     * Downsamples a full {@link VoxelVolume} (and optional {@code waterTopDrops}) by one {@code 2x2x2} step.
     */
    public static VolumeWithWaterDrops downsampleStepWithWaterDrops(VoxelVolume child, byte[] childWaterDrops) {
        Objects.requireNonNull(child, "child");
        int childX = child.sizeX();
        int childY = child.sizeY();
        int childZ = child.sizeZ();
        if ((childX & 1) != 0 || (childY & 1) != 0 || (childZ & 1) != 0) {
            throw new IllegalArgumentException(
                    "Child volume dimensions must be even for 2x2x2 MIP: " + childX + "x" + childY + "x" + childZ);
        }
        if (childWaterDrops != null && childWaterDrops.length < child.voxels().length) {
            throw new IllegalArgumentException(
                    "childWaterDrops length (" + childWaterDrops.length + ") < volume length (" + child.voxels().length + ")");
        }
        MipScratch scratch = SCRATCH.get();
        int parentX = childX >>> 1;
        int parentY = childY >>> 1;
        int parentZ = childZ >>> 1;
        int parentLen = parentX * parentY * parentZ;
        int[] parentVoxels = new int[parentLen];
        byte[] parentDrops = new byte[parentLen];
        int[] childSrc = child.voxels();
        int childStride = child.stride();
        int childPlane = childZ * childX;
        int parentPlane = parentZ * parentX;
        int[] c = scratch.c;

        for (int py = 0; py < parentY; py++) {
            int rowBaseY0 = (py << 1) * childPlane;
            int rowBaseY1 = rowBaseY0 + childPlane;
            int dstBaseY = py * parentPlane;

            for (int pz = 0; pz < parentZ; pz++) {
                int z0Off = (pz << 1) * childX;
                int z1Off = z0Off + childX;
                int y0z0 = rowBaseY0 + z0Off;
                int y0z1 = rowBaseY0 + z1Off;
                int y1z0 = rowBaseY1 + z0Off;
                int y1z1 = rowBaseY1 + z1Off;
                int dstBaseZ = dstBaseY + pz * parentX;

                for (int px = 0; px < parentX; px++) {
                    int cx0 = px << 1;
                    int cx1 = cx0 + 1;
                    int i0 = y0z0 + cx0, i1 = y0z0 + cx1, i2 = y0z1 + cx0, i3 = y0z1 + cx1;
                    int i4 = y1z0 + cx0, i5 = y1z0 + cx1, i6 = y1z1 + cx0, i7 = y1z1 + cx1;

                    int v0 = childSrc[i0], v1 = childSrc[i1], v2 = childSrc[i2], v3 = childSrc[i3];
                    int v4 = childSrc[i4], v5 = childSrc[i5], v6 = childSrc[i6], v7 = childSrc[i7];
                    int dstIdx = dstBaseZ + px;

                    if ((v0 | v1 | v2 | v3 | v4 | v5 | v6 | v7) == 0) {
                        parentDrops[dstIdx] = -1;
                        continue;
                    }
                    int outVox;
                    if (v0 == v1 && v0 == v2 && v0 == v3 && v0 == v4 && v0 == v5 && v0 == v6 && v0 == v7) {
                        outVox = VoxelSection.isWater(v0) ? (v0 & ~VoxelSection.FLAG_FOLIAGE_OR_SURFACE) : v0;
                    } else {
                        c[0] = v0; c[1] = v1; c[2] = v2; c[3] = v3;
                        c[4] = v4; c[5] = v5; c[6] = v6; c[7] = v7;
                        outVox = aggregateOctet(scratch, px ^ py ^ pz);
                    }
                    parentVoxels[dstIdx] = outVox;
                    if (VoxelSection.isWater(outVox)) {
                        parentDrops[dstIdx] = combineWaterDrops(
                                childWaterDrops, childSrc, childStride,
                                i0, i1, i2, i3, i4, i5, i6, i7);
                    } else {
                        parentDrops[dstIdx] = -1;
                    }
                }
            }
        }
        return new VolumeWithWaterDrops(
                new VoxelVolume(parentX, parentY, parentZ, child.minWorldY(), childStride << 1, parentVoxels),
                parentDrops);
    }

    public record VolumeWithWaterDrops(VoxelVolume volume, byte[] waterTopDrops) {
    }

    private static void downsampleCubeStep(
            int[] srcVox,
            byte[] srcDrop,
            int childSide,
            int childStride,
            int[] dstVox,
            byte[] dstDrop,
            MipScratch scratch) {
        int parentSide = childSide >>> 1;
        int childPlane = childSide * childSide;
        int parentPlane = parentSide * parentSide;
        int[] c = scratch.c;

        for (int py = 0; py < parentSide; py++) {
            int rowBaseY0 = (py << 1) * childPlane;
            int rowBaseY1 = rowBaseY0 + childPlane;
            int dstBaseY = py * parentPlane;

            for (int pz = 0; pz < parentSide; pz++) {
                int z0Off = (pz << 1) * childSide;
                int z1Off = z0Off + childSide;
                int y0z0 = rowBaseY0 + z0Off;
                int y0z1 = rowBaseY0 + z1Off;
                int y1z0 = rowBaseY1 + z0Off;
                int y1z1 = rowBaseY1 + z1Off;
                int dstBaseZ = dstBaseY + pz * parentSide;

                for (int px = 0; px < parentSide; px++) {
                    int cx0 = px << 1;
                    int cx1 = cx0 + 1;
                    int i0 = y0z0 + cx0, i1 = y0z0 + cx1, i2 = y0z1 + cx0, i3 = y0z1 + cx1;
                    int i4 = y1z0 + cx0, i5 = y1z0 + cx1, i6 = y1z1 + cx0, i7 = y1z1 + cx1;

                    int v0 = srcVox[i0], v1 = srcVox[i1], v2 = srcVox[i2], v3 = srcVox[i3];
                    int v4 = srcVox[i4], v5 = srcVox[i5], v6 = srcVox[i6], v7 = srcVox[i7];
                    int dstIdx = dstBaseZ + px;

                    if ((v0 | v1 | v2 | v3 | v4 | v5 | v6 | v7) == 0) {
                        dstVox[dstIdx] = 0;
                        dstDrop[dstIdx] = -1;
                        continue;
                    }
                    int outVox;
                    if (v0 == v1 && v0 == v2 && v0 == v3 && v0 == v4 && v0 == v5 && v0 == v6 && v0 == v7) {
                        outVox = VoxelSection.isWater(v0) ? (v0 & ~VoxelSection.FLAG_FOLIAGE_OR_SURFACE) : v0;
                    } else {
                        c[0] = v0; c[1] = v1; c[2] = v2; c[3] = v3;
                        c[4] = v4; c[5] = v5; c[6] = v6; c[7] = v7;
                        outVox = aggregateOctet(scratch, px ^ py ^ pz);
                    }
                    dstVox[dstIdx] = outVox;
                    if (VoxelSection.isWater(outVox)) {
                        dstDrop[dstIdx] = combineWaterDrops(
                                srcDrop, srcVox, childStride,
                                i0, i1, i2, i3, i4, i5, i6, i7);
                    } else {
                        dstDrop[dstIdx] = -1;
                    }
                }
            }
        }
    }

    private static byte combineWaterDrops(
            byte[] childDrops,
            int[] childVox,
            int childStride,
            int i0, int i1, int i2, int i3,
            int i4, int i5, int i6, int i7) {
        int bestUp = 127;
        int d4 = waterDropAt(childDrops, childVox, i4);
        int d5 = waterDropAt(childDrops, childVox, i5);
        int d6 = waterDropAt(childDrops, childVox, i6);
        int d7 = waterDropAt(childDrops, childVox, i7);
        if (d4 >= 0 && d4 < bestUp) bestUp = d4;
        if (d5 >= 0 && d5 < bestUp) bestUp = d5;
        if (d6 >= 0 && d6 < bestUp) bestUp = d6;
        if (d7 >= 0 && d7 < bestUp) bestUp = d7;
        if (bestUp < 127) {
            return (byte) bestUp;
        }
        int bestLo = 127;
        int d0 = waterDropAt(childDrops, childVox, i0);
        int d1 = waterDropAt(childDrops, childVox, i1);
        int d2 = waterDropAt(childDrops, childVox, i2);
        int d3 = waterDropAt(childDrops, childVox, i3);
        if (d0 >= 0 && d0 < bestLo) bestLo = d0;
        if (d1 >= 0 && d1 < bestLo) bestLo = d1;
        if (d2 >= 0 && d2 < bestLo) bestLo = d2;
        if (d3 >= 0 && d3 < bestLo) bestLo = d3;
        return (bestLo < 127) ? (byte) Math.min(127, childStride + bestLo) : (byte) 0;
    }

    private static int waterDropAt(byte[] childDrops, int[] childVox, int idx) {
        if (childDrops != null) {
            return childDrops[idx];
        }
        return VoxelSection.isWater(childVox[idx]) ? 0 : -1;
    }

    private static VoxelVolume downsampleStep(VoxelVolume child, MipScratch scratch) {
        int childX = child.sizeX();
        int childY = child.sizeY();
        int childZ = child.sizeZ();
        if ((childX & 1) != 0 || (childY & 1) != 0 || (childZ & 1) != 0) {
            throw new IllegalArgumentException(
                    "Child volume dimensions must be even for 2x2x2 MIP: " + childX + "x" + childY + "x" + childZ);
        }

        int parentX = childX >>> 1;
        int parentY = childY >>> 1;
        int parentZ = childZ >>> 1;
        int[] parentVoxels = new int[parentX * parentY * parentZ];
        int[] childSrc = child.voxels();
        int childPlane = childZ * childX;
        int parentPlane = parentZ * parentX;
        int[] c = scratch.c;

        for (int py = 0; py < parentY; py++) {
            int cy0 = py << 1;
            int rowBaseY0 = cy0 * childPlane;
            int rowBaseY1 = rowBaseY0 + childPlane;
            int dstBaseY = py * parentPlane;

            for (int pz = 0; pz < parentZ; pz++) {
                int z0Off = (pz << 1) * childX;
                int z1Off = z0Off + childX;
                int y0z0 = rowBaseY0 + z0Off;
                int y0z1 = rowBaseY0 + z1Off;
                int y1z0 = rowBaseY1 + z0Off;
                int y1z1 = rowBaseY1 + z1Off;
                int dstBaseZ = dstBaseY + pz * parentX;

                for (int px = 0; px < parentX; px++) {
                    int cx0 = px << 1;
                    int cx1 = cx0 + 1;

                    int v0 = childSrc[y0z0 + cx0];
                    int v1 = childSrc[y0z0 + cx1];
                    int v2 = childSrc[y0z1 + cx0];
                    int v3 = childSrc[y0z1 + cx1];
                    int v4 = childSrc[y1z0 + cx0];
                    int v5 = childSrc[y1z0 + cx1];
                    int v6 = childSrc[y1z1 + cx0];
                    int v7 = childSrc[y1z1 + cx1];

                    // Fast path 1: all-air octet (vast majority of sky & caves)
                    if ((v0 | v1 | v2 | v3 | v4 | v5 | v6 | v7) == 0) {
                        continue;
                    }
                    // Fast path 2: uniform octet (underground stone/deepslate, deep ocean water)
                    if (v0 == v1 && v0 == v2 && v0 == v3 && v0 == v4 && v0 == v5 && v0 == v6 && v0 == v7) {
                        parentVoxels[dstBaseZ + px] = VoxelSection.isWater(v0)
                                ? (v0 & ~VoxelSection.FLAG_FOLIAGE_OR_SURFACE)
                                : v0;
                        continue;
                    }

                    c[0] = v0;
                    c[1] = v1;
                    c[2] = v2;
                    c[3] = v3;
                    c[4] = v4;
                    c[5] = v5;
                    c[6] = v6;
                    c[7] = v7;

                    parentVoxels[dstBaseZ + px] = aggregateOctet(scratch, px ^ py ^ pz);
                }
            }
        }

        return new VoxelVolume(parentX, parentY, parentZ, child.minWorldY(), child.stride() << 1, parentVoxels);
    }

    private static int aggregateOctet(MipScratch scratch, int spatialTieKey) {
        int[] c = scratch.c;
        int opaqueCount = 0;
        int waterCount = 0;
        boolean upperHalfOrExposedOpaque = false;
        boolean upperHalfWater = false;

        for (int i = 0; i < 8; i++) {
            int v = c[i];
            if (VoxelSection.isAir(v)) {
                continue;
            }
            if (VoxelSection.isWater(v)) {
                waterCount++;
                if (i >= 4 || VoxelSection.isSkyExposed(v)) {
                    upperHalfWater = true;
                }
            } else {
                opaqueCount++;
                if (i >= 4 || VoxelSection.isSkyExposed(v) || VoxelSection.isFoliageOrSurface(v)) {
                    upperHalfOrExposedOpaque = true;
                }
            }
        }

        if (opaqueCount > 0 && (opaqueCount >= 2 || upperHalfOrExposedOpaque)) {
            return selectDominantOpaque(scratch, spatialTieKey);
        }
        if (waterCount > 0 && (waterCount >= 2 || upperHalfWater)) {
            return selectDominantWater(scratch);
        }
        return 0;
    }

    private static int selectDominantOpaque(MipScratch scratch, int spatialTieKey) {
        int[] c = scratch.c;
        int bestBlockId = 0;
        int bestBiomeId = 0;
        boolean bestSurface = false;
        int bestScore = -1;
        int bestTieRank = -1;
        int maxSkyLight = 0;
        int skyExposedSkySum = 0;
        int skyExposedCount = 0;
        int maxBlockLight = 0;
        boolean anySkyExposed = false;

        // Track up to 8 candidate blocks and their weights without allocating
        int candidateCount = 0;
        for (int i = 0; i < 8; i++) {
            int v = c[i];
            if (!VoxelSection.isOpaque(v)) {
                continue;
            }
            int blockId = VoxelSection.blockId(v);
            int biomeId = VoxelSection.biomeId(v);
            boolean skyExp = VoxelSection.isSkyExposed(v);
            boolean surfaceHint = VoxelSection.isFoliageOrSurface(v);
            int sl = VoxelSection.skyLight(v);

            // Balanced weighting: flat top layers (4 grass over 4 dirt -> 16 vs 4) win cleanly,
            // while a single grass/snow corner on a steep cliff no longer erases 5+ exposed blackstone/terracotta cliff blocks!
            int weight = 1;
            if (i >= 4) {
                weight += 1;
            }
            if (skyExp) {
                weight += 1;
                anySkyExposed = true;
                skyExposedSkySum += sl;
                skyExposedCount++;
                if (surfaceHint) {
                    weight += 1;
                }
            }
            if (sl > maxSkyLight) {
                maxSkyLight = sl;
            }
            int bl = VoxelSection.blockLight(v);
            if (bl > maxBlockLight) {
                maxBlockLight = bl;
            }

            int slot = -1;
            for (int k = 0; k < candidateCount; k++) {
                if (scratch.candBlock[k] == blockId) {
                    slot = k;
                    break;
                }
            }
            if (slot < 0) {
                slot = candidateCount++;
                scratch.candBlock[slot] = blockId;
                scratch.candBiome[slot] = biomeId;
                scratch.candBiomeWeight[slot] = weight;
                scratch.candSurface[slot] = surfaceHint;
                scratch.candWeight[slot] = 0;
            } else {
                if (weight > scratch.candBiomeWeight[slot]) {
                    scratch.candBiome[slot] = biomeId;
                    scratch.candBiomeWeight[slot] = weight;
                }
                if (surfaceHint) {
                    scratch.candSurface[slot] = true;
                }
            }
            int newWeight = scratch.candWeight[slot] + weight;
            scratch.candWeight[slot] = newWeight;
            // Deterministic spatial tie-breaker preserves multi-band terracotta & speckled volcanic/granite mountains!
            int tieRank = ((spatialTieKey & 1) == 0) ? blockId : (0x7FFFFFFF - blockId);
            if (newWeight > bestScore || (newWeight == bestScore && tieRank > bestTieRank)) {
                bestScore = newWeight;
                bestTieRank = tieRank;
                bestBlockId = blockId;
                bestBiomeId = scratch.candBiome[slot];
                bestSurface = scratch.candSurface[slot];
            }
        }

        int finalSky = skyExposedCount > 0 ? (skyExposedSkySum + (skyExposedCount >>> 1)) / skyExposedCount : maxSkyLight;
        return VoxelSection.pack(
                bestBlockId, bestBiomeId, finalSky, maxBlockLight, false, anySkyExposed, bestSurface);
    }

    private static int selectDominantWater(MipScratch scratch) {
        int[] c = scratch.c;
        int bestBlockId = 0;
        int bestBiomeId = 0;
        int bestScore = -1;
        int skySum = 0;
        int blockSum = 0;
        int count = 0;
        boolean anySkyExposed = false;

        int candidateCount = 0;
        for (int i = 0; i < 8; i++) {
            int v = c[i];
            if (!VoxelSection.isWater(v)) {
                continue;
            }
            int blockId = VoxelSection.blockId(v);
            int biomeId = VoxelSection.biomeId(v);
            skySum += VoxelSection.skyLight(v);
            blockSum += VoxelSection.blockLight(v);
            count++;
            if (VoxelSection.isSkyExposed(v)) {
                anySkyExposed = true;
            }

            int weight = (i >= 4) ? 2 : 1;
            int slot = -1;
            for (int k = 0; k < candidateCount; k++) {
                if (scratch.candBlock[k] == blockId) {
                    slot = k;
                    break;
                }
            }
            if (slot < 0) {
                slot = candidateCount++;
                scratch.candBlock[slot] = blockId;
                scratch.candBiome[slot] = biomeId;
                scratch.candBiomeWeight[slot] = weight;
                scratch.candWeight[slot] = 0;
            } else if (weight > scratch.candBiomeWeight[slot]) {
                scratch.candBiome[slot] = biomeId;
                scratch.candBiomeWeight[slot] = weight;
            }
            int newWeight = scratch.candWeight[slot] + weight;
            scratch.candWeight[slot] = newWeight;
            if (newWeight > bestScore) {
                bestScore = newWeight;
                bestBlockId = blockId;
                bestBiomeId = scratch.candBiome[slot];
            }
        }

        int avgSky = count > 0 ? (skySum + (count >>> 1)) / count : 15;
        int avgBlock = count > 0 ? (blockSum + (count >>> 1)) / count : 0;
        return VoxelSection.pack(bestBlockId, bestBiomeId, avgSky, avgBlock, true, anySkyExposed, false);
    }

    private static final class MipScratch {
        final int[] c = new int[8];
        final int[] candBlock = new int[8];
        final int[] candBiome = new int[8];
        final int[] candBiomeWeight = new int[8];
        final boolean[] candSurface = new boolean[8];
        final int[] candWeight = new int[8];
        final int[] secBufA = new int[8 * 8 * 8];
        final int[] secBufB = new int[4 * 4 * 4];
        final byte[] dropA = new byte[4 * 4 * 4];
        final byte[] dropB = new byte[8 * 8 * 8];
    }
}
