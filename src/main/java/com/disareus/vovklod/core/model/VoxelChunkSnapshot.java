package com.disareus.vovklod.core.model;

import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable pure-Java 3D voxel snapshot of one chunk column partitioned into {@code 16x16x16} {@link VoxelSection}s.
 */
public final class VoxelChunkSnapshot {
    private final int chunkX;
    private final int chunkZ;
    private final int minSectionY;
    private final int sectionCount;
    private final CanonicalPalette blockPalette;
    private final CanonicalPalette biomePalette;
    private final VoxelSection[] sections;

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
        for (int i = 0; i < sectionCount; i++) {
            this.sections[i] = sections[i] != null ? sections[i] : VoxelSection.EMPTY;
        }
    }

    public static VoxelChunkSnapshot empty(int chunkX, int chunkZ, int minSectionY, int sectionCount) {
        VoxelSection[] emptySections = new VoxelSection[sectionCount];
        Arrays.fill(emptySections, VoxelSection.EMPTY);
        return new VoxelChunkSnapshot(
                chunkX,
                chunkZ,
                minSectionY,
                sectionCount,
                new CanonicalPalette("minecraft:air"),
                new CanonicalPalette("minecraft:plains"),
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
        int count = 0;
        for (VoxelSection s : sections) {
            if (!s.isEmpty()) {
                count++;
            }
        }
        return count;
    }
}
