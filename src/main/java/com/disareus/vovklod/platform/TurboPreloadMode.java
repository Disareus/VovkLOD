package com.disareus.vovklod.platform;

/**
 * Background LOD preloading intensity presets.
 *
 * <p>Disabled ({@link #OFF}) by default so VovKLod behaves like Voxy — caching 100% authentic visited chunks
 * with zero background CPU/TPS overhead until the player explicitly opts into Turbo preloading.
 */
public enum TurboPreloadMode {
    /**
     * Disabled (default): only captures real chunks loaded by player movement.
     */
    OFF(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
    /**
     * Minimal CPU/TPS footprint: off-server noise + real SurfaceRules + targeted surface-structure hunter (villages/castles/ships).
     */
    LOW(2, 16, 32, 64, 192, Integer.MAX_VALUE, 64, 0, 80, 1, 4),
    /**
     * Balanced speed and block accuracy: high-res off-server SurfaceRules + surface-structure hunter + nearby ChunkStatus.FEATURES upgrades.
     */
    MEDIUM(4, 36, 56, 96, Integer.MAX_VALUE, Integer.MAX_VALUE, 96, 72, 112, 2, 3),
    /**
     * High fidelity and throughput: dense anchor grid + wide surface-structure hunter + active ChunkStatus.FEATURES upgrading.
     */
    HIGH(6, 56, 84, 144, Integer.MAX_VALUE, Integer.MAX_VALUE, 144, 112, 144, 3, 2),
    /**
     * Maximum Voxy-grade horizon fidelity: ultra-dense anchors + full-radius progressive ChunkStatus.FEATURES &amp; structure upgrading.
     */
    EXTREME(8, 80, 112, 192, Integer.MAX_VALUE, Integer.MAX_VALUE, 192, Integer.MAX_VALUE, 192, 4, 1);

    private final int maxNoiseBatches;
    private final int anchor4RadiusChunks;
    private final int anchor8Fill1RadiusChunks;
    private final int anchor8Fill2RadiusChunks;
    private final int anchor16Fill2RadiusChunks;
    private final int anchor16Fill4RadiusChunks;
    private final int fastFarModeMinChunks;
    private final int featuresMaxRadiusChunks;
    private final int structureHuntMaxRadiusChunks;
    private final int maxServerFeatureJobs;
    private final int featureDispatchIntervalTicks;

    TurboPreloadMode(
            int maxNoiseBatches,
            int anchor4RadiusChunks,
            int anchor8Fill1RadiusChunks,
            int anchor8Fill2RadiusChunks,
            int anchor16Fill2RadiusChunks,
            int anchor16Fill4RadiusChunks,
            int fastFarModeMinChunks,
            int featuresMaxRadiusChunks,
            int structureHuntMaxRadiusChunks,
            int maxServerFeatureJobs,
            int featureDispatchIntervalTicks) {
        this.maxNoiseBatches = maxNoiseBatches;
        this.anchor4RadiusChunks = anchor4RadiusChunks;
        this.anchor8Fill1RadiusChunks = anchor8Fill1RadiusChunks;
        this.anchor8Fill2RadiusChunks = anchor8Fill2RadiusChunks;
        this.anchor16Fill2RadiusChunks = anchor16Fill2RadiusChunks;
        this.anchor16Fill4RadiusChunks = anchor16Fill4RadiusChunks;
        this.fastFarModeMinChunks = fastFarModeMinChunks;
        this.featuresMaxRadiusChunks = featuresMaxRadiusChunks;
        this.structureHuntMaxRadiusChunks = structureHuntMaxRadiusChunks;
        this.maxServerFeatureJobs = maxServerFeatureJobs;
        this.featureDispatchIntervalTicks = featureDispatchIntervalTicks;
    }

    public boolean isEnabled() {
        return this != OFF;
    }

    public int maxNoiseBatches() {
        return maxNoiseBatches;
    }

    public boolean usesServerFeatures() {
        return featuresMaxRadiusChunks > 0 && maxServerFeatureJobs > 0;
    }

    public boolean usesStructureHunt() {
        return structureHuntMaxRadiusChunks > 0 && maxServerFeatureJobs > 0;
    }

    public int featuresMaxRadiusChunks() {
        return featuresMaxRadiusChunks;
    }

    public int structureHuntMaxRadiusChunks() {
        return structureHuntMaxRadiusChunks;
    }

    public int maxServerFeatureJobs() {
        return maxServerFeatureJobs;
    }

    public int featureDispatchIntervalTicks() {
        return featureDispatchIntervalTicks;
    }

    public boolean useFastFarMode(int tileDistChunks) {
        return fastFarModeMinChunks > 0 && tileDistChunks >= fastFarModeMinChunks;
    }

    public int selectAnchorStep(int tileDistChunks) {
        if (anchor4RadiusChunks > 0 && tileDistChunks <= anchor4RadiusChunks) {
            return 4;
        }
        if (tileDistChunks <= anchor8Fill2RadiusChunks) {
            return 8;
        }
        return 16;
    }

    public int selectFillStep(int tileDistChunks) {
        if (anchor4RadiusChunks > 0 && tileDistChunks <= anchor4RadiusChunks) {
            return 1;
        }
        if (tileDistChunks <= anchor8Fill1RadiusChunks) {
            return 1;
        }
        if (tileDistChunks <= anchor16Fill2RadiusChunks) {
            return 2;
        }
        if (tileDistChunks <= anchor16Fill4RadiusChunks) {
            return 4;
        }
        return 4;
    }
}
