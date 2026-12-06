package com.disareus.vovklod.core.mesh;

/**
 * Pure-Java callback resolving client block/biome RGB colors and texture layers without exposing Minecraft classes to {@code core}.
 */
@FunctionalInterface
public interface ColorResolver {
    byte FLAG_WATER = 0x04;

    int NORMAL_POS_Y = 0;
    int NORMAL_NEG_Y = 1;
    int NORMAL_POS_Z = 2;
    int NORMAL_NEG_Z = 3;
    int NORMAL_POS_X = 4;
    int NORMAL_NEG_X = 5;

    /**
     * Resolves an {@code 0xRRGGBB} color for the given canonical block ID, biome ID, flags, and face orientation.
     */
    int resolveRgb(String blockId, String biomeId, byte spanFlags, boolean isTopFace);

    /**
     * Resolves an {@code 0xRRGGBB} vertex multiplier tint ({@code 0xFFFFFF} when untinted) for a specific 3D face normal.
     */
    default int resolveVertexTintRgb(String blockId, String biomeId, boolean isWater, int normalIdx) {
        return resolveVertexTintRgb(blockId, biomeId, isWater ? FLAG_WATER : 0, normalIdx == NORMAL_POS_Y);
    }

    /**
     * Resolves the vertex multiplier color applied on top of the sampled texture layer ({@code 0xFFFFFF} when untinted).
     */
    default int resolveVertexTintRgb(String blockId, String biomeId, byte spanFlags, boolean isTopFace) {
        return resolveRgb(blockId, biomeId, spanFlags, isTopFace);
    }

    /**
     * Resolves the {@code GL_TEXTURE_2D_ARRAY} layer index ({@code 0..4095}; {@code 0} = solid white fallback) for a 3D face normal.
     */
    default int resolveTextureLayer(String blockId, boolean isWater, int normalIdx) {
        return resolveTextureLayer(blockId, isWater ? FLAG_WATER : 0, normalIdx == NORMAL_POS_Y);
    }

    /**
     * Resolves the {@code GL_TEXTURE_2D_ARRAY} layer index ({@code 0..4095}; {@code 0} = solid white fallback).
     */
    default int resolveTextureLayer(String blockId, byte spanFlags, boolean isTopFace) {
        return 0;
    }

    /**
     * Resolves perceptual texture roughness in {@code [0..15]} for a 3D face normal.
     */
    default int resolveRoughness(String blockId, boolean isWater, int normalIdx) {
        return resolveRoughness(blockId, isWater ? FLAG_WATER : 0, normalIdx == NORMAL_POS_Y);
    }

    /**
     * Resolves perceptual texture roughness in {@code [0..15]} used to drive subtle surface micro-detail.
     */
    default int resolveRoughness(String blockId, byte spanFlags, boolean isTopFace) {
        return (spanFlags & FLAG_WATER) != 0 ? 3 : 7;
    }

    /**
     * Returns {@code true} when the face uses an alpha-masked biome tint overlay (e.g., {@code grass_block_side}).
     */
    default boolean isGrassOverlaySide(String blockId, int normalIdx) {
        return isGrassOverlaySide(blockId, normalIdx == NORMAL_POS_Y);
    }

    /**
     * Returns {@code true} when the face uses an alpha-masked biome tint overlay (e.g., {@code grass_block_side}).
     */
    default boolean isGrassOverlaySide(String blockId, boolean isTopFace) {
        return false;
    }

    /**
     * Returns {@code true} when the block is leaf/foliage geometry eligible for sunlit canopy shading.
     */
    default boolean isFoliage(String blockId) {
        return false;
    }

    /**
     * Returns a vertical top-surface drop in {@code 1/16} block increments ({@code 0..14}) for low-profile flora
     * (short grass, flowers, petals, carpets, crops) so they render crisply at LOD0 without bloating into full cubes.
     */
    default int resolveSubBlockDrop(String blockId) {
        return 0;
    }

    /**
     * Returns {@code true} when the block renders as a 2-quad crossed alpha-cutout sprite (grass, ferns, flowers,
     * crops, saplings, bushes) in the dedicated Cutout pass instead of a solid opaque cube.
     */
    default boolean isCutoutCross(String blockId) {
        return false;
    }
}
