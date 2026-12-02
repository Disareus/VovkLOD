package com.disareus.vovklod.platform;

/**
 * Background LOD preloading modes modeled after Turbo Distant Horizons.
 */
public enum TurboPreloadMode {
    /**
     * Only captures chunks loaded by vanilla/player movement.
     */
    OFF,
    /**
     * Ultra-fast multi-threaded off-server noise/biome tile synthesis ({@code ~0 ms} server MSPT).
     */
    TURBO,
    /**
     * Fills the entire horizon in seconds with {@link #TURBO}, then progressively refines nearby rings via {@code FEATURES}.
     */
    HYBRID,
    /**
     * Full server {@code ChunkStatus.FEATURES} pre-generation (slower, preserves all trees and structures).
     */
    FEATURES
}
