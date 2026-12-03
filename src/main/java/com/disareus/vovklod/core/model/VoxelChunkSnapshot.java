package com.disareus.vovklod.core.model;

import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable pure-Java 3D voxel snapshot of one chunk column partitioned into {@code 16x16x16} {@link VoxelSection}s.
 */
public final class VoxelChunkSnapshot {
    private static final CanonicalPalette EMPTY_BLOCK_PALETTE = CanonicalPalette.forBlocks("minecraft:air");
    private static final CanonicalPalette EMPTY_BIOME_PALETTE = CanonicalPalette.forBiomes("minecraft:plains");

    private final int chunkX;
    private final int chunkZ;
    private final int minSectionY;
    private final int sectionCount;
    private final CanonicalPalette blockPalette;
    private final CanonicalPalette biomePalette;
    private final VoxelSection[] sections;
    private final int nonEmptySectionCount;

    public VoxelChunkSnapshot(
            int chunkX,
            int chunkZ,
            int minSectionY,
            int sectionCount,
            CanonicalPalette blockPalette,
            CanonicalPalette biomePalette,
            VoxelSection[] sections) {
        if (sectionCount <= 0) {
            throw new IllegalArgumentException("sectionCount must be > 0: " + sectionCount);
        }
        Objects.requireNonNull(sections, "sections");
        if (sections.length != sectionCount) {
            throw new IllegalArgumentException(
                    "sections.length (" + sections.length + ") != sectionCount (" + sectionCount + ")");
        }
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.minSectionY = minSectionY;
        this.sectionCount = sectionCount;
        this.blockPalette = Objects.requireNonNull(blockPalette, "blockPalette");
        this.biomePalette = Objects.requireNonNull(biomePalette, "biomePalette");
        this.sections = new VoxelSection[sectionCount];
        int nonEmpty = 0;
        for (int i = 0; i < sectionCount; i++) {
            VoxelSection s = sections[i] != null ? sections[i] : VoxelSection.EMPTY;
            this.sections[i] = s;
            if (!s.isEmpty()) {
                nonEmpty++;
            }
        }
        this.nonEmptySectionCount = nonEmpty;
    }

    public static VoxelChunkSnapshot empty(int chunkX, int chunkZ, int minSectionY, int sectionCount) {
        VoxelSection[] emptySections = new VoxelSection[sectionCount];
        Arrays.fill(emptySections, VoxelSection.EMPTY);
        return new VoxelChunkSnapshot(
                chunkX,
                chunkZ,
                minSectionY,
                sectionCount,
                EMPTY_BLOCK_PALETTE,
                EMPTY_BIOME_PALETTE,
                emptySections);
    }

    public int chunkX() {
        return chunkX;
    }

    public int chunkZ() {
        return chunkZ;
    }

    public int minSectionY() {
        return minSectionY;
    }

    public int sectionCount() {
        return sectionCount;
    }

    public int minBuildHeight() {
        return minSectionY * VoxelSection.SIDE;
    }

    public int maxBuildHeight() {
        return (minSectionY + sectionCount) * VoxelSection.SIDE;
    }

    public CanonicalPalette blockPalette() {
        return blockPalette;
    }

    public CanonicalPalette biomePalette() {
        return biomePalette;
    }

    public VoxelSection section(int sectionIndex) {
        if (sectionIndex < 0 || sectionIndex >= sectionCount) {
            return VoxelSection.EMPTY;
        }
        return sections[sectionIndex];
    }

    public VoxelSection sectionAtY(int sectionY) {
        return section(sectionY - minSectionY);
    }

    public int voxelAtWorldY(int lx, int worldY, int lz) {
        int secIdx = (worldY >> 4) - minSectionY;
        if (secIdx < 0 || secIdx >= sectionCount) {
            return 0;
        }
        return sections[secIdx].get(lx, worldY & 15, lz);
    }

    public int nonEmptySectionCount() {
        return nonEmptySectionCount;
    }
}
