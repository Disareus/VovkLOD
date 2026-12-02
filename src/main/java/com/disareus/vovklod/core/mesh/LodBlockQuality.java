package com.disareus.vovklod.core.mesh;

/**
 * Configurable 3D voxel resolution presets balancing isotropic LOD0..LOD3 fidelity against memory and build cost.
 */
public enum LodBlockQuality {
    LOW(8, 36, 88, 184, 0.80f),
    MEDIUM(18, 52, 112, 216, 0.95f),
    HIGH(28, 68, 136, 256, 1.05f),
    ULTRA(40, 96, 180, 320, 1.25f);

    private static final int HYSTERESIS_CHUNKS = 4;

    private final int nearStride1Limit;
    private final int stride2MaxDist;
    private final int stride4MaxDist;
    private final int stride8MaxDist;
    private final float textureDetailScale;

    LodBlockQuality(
            int nearStride1Limit,
            int stride2MaxDist,
            int stride4MaxDist,
            int stride8MaxDist,
            float textureDetailScale) {
        this.nearStride1Limit = nearStride1Limit;
        this.stride2MaxDist = stride2MaxDist;
        this.stride4MaxDist = stride4MaxDist;
        this.stride8MaxDist = stride8MaxDist;
        this.textureDetailScale = textureDetailScale;
    }

    public float textureDetailScale() {
        return textureDetailScale;
    }

    /**
     * Minimum chunk distance at which a {@code stride = 4} tile can exist before hysteresis forces a {@code stride = 2} rebuild.
     */
    public int stride4MinDistanceChunks() {
        return Math.max(0, stride2MaxDist - HYSTERESIS_CHUNKS);
    }

    /**
     * Maps nearest-chunk Chebyshev distance to isotropic 3D stride ({@code 1, 2, 4, 8, 16}) with {@code +-4} hysteresis.
     */
    public int selectStride(int nearestChunkDist, int currentStride) {
        int d = Math.max(0, nearestChunkDist);
        boolean allowStride1 = nearStride1Limit > 0;
        boolean allowStride2 = stride2MaxDist > nearStride1Limit;
        if (currentStride <= 0) {
            if (allowStride1 && d < nearStride1Limit) {
                return 1;
            }
            if (allowStride2 && d < stride2MaxDist) {
                return 2;
            }
            if (d < stride4MaxDist) {
                return 4;
            }
            if (d < stride8MaxDist) {
                return 8;
            }
            return 16;
        }
        return switch (currentStride) {
            case 1 -> (!allowStride1 || d >= nearStride1Limit + HYSTERESIS_CHUNKS) ? selectStride(d, 0) : 1;
            case 2 -> (allowStride1 && d < nearStride1Limit - HYSTERESIS_CHUNKS)
                    ? 1
                    : ((!allowStride2 || d >= stride2MaxDist + HYSTERESIS_CHUNKS) ? selectStride(d, 0) : 2);
            case 4 -> (allowStride2 && d < stride2MaxDist - HYSTERESIS_CHUNKS)
                    ? selectStride(d, 0)
                    : (d >= stride4MaxDist + HYSTERESIS_CHUNKS ? selectStride(d, 0) : 4);
            case 8 -> d < stride4MaxDist - HYSTERESIS_CHUNKS
                    ? selectStride(d, 0)
                    : (d >= stride8MaxDist + HYSTERESIS_CHUNKS ? 16 : 8);
            case 16 -> d < stride8MaxDist - HYSTERESIS_CHUNKS ? selectStride(d, 0) : 16;
            default -> selectStride(d, 0);
        };
    }
}
