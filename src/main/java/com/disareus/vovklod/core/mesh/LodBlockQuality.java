package com.disareus.vovklod.core.mesh;

/**
 * Configurable 3D voxel resolution presets balancing isotropic LOD0..LOD3 fidelity against memory and build cost.
 */
public enum LodBlockQuality {
    LOW(20, 64, 160, 320, 0.95f),
    MEDIUM(36, 104, 224, 416, 1.10f),
    HIGH(64, 176, 352, 512, 1.25f),
    ULTRA(96, 256, 512, 512, 1.45f);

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
        return selectStride(nearestChunkDist, currentStride, 1.0f);
    }

    /**
     * Maps nearest-chunk Chebyshev distance to isotropic 3D stride using a screen-space projected pixel scale
     * ({@code sseScale}, where {@code 1.0} = 1080p @ 70° FOV, {@code >1.0} = 1440p/4K or zoomed FOV).
     */
    public int selectStride(int nearestChunkDist, int currentStride, float sseScale) {
        float clampedScale = Math.max(0.70f, Math.min(2.50f, sseScale));
        int d = Math.max(0, Math.round(nearestChunkDist / clampedScale));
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
            case 1 -> (!allowStride1 || d >= nearStride1Limit + HYSTERESIS_CHUNKS) ? selectStride(nearestChunkDist, 0, clampedScale) : 1;
            case 2 -> (allowStride1 && d < nearStride1Limit - HYSTERESIS_CHUNKS)
                    ? 1
                    : ((!allowStride2 || d >= stride2MaxDist + HYSTERESIS_CHUNKS) ? selectStride(nearestChunkDist, 0, clampedScale) : 2);
            case 4 -> (allowStride2 && d < stride2MaxDist - HYSTERESIS_CHUNKS)
                    ? selectStride(nearestChunkDist, 0, clampedScale)
                    : (d >= stride4MaxDist + HYSTERESIS_CHUNKS ? selectStride(nearestChunkDist, 0, clampedScale) : 4);
            case 8 -> d < stride4MaxDist - HYSTERESIS_CHUNKS
                    ? selectStride(nearestChunkDist, 0, clampedScale)
                    : (d >= stride8MaxDist + HYSTERESIS_CHUNKS ? 16 : 8);
            case 16 -> d < stride8MaxDist - HYSTERESIS_CHUNKS ? selectStride(nearestChunkDist, 0, clampedScale) : 16;
            default -> selectStride(nearestChunkDist, 0, clampedScale);
        };
    }
}
