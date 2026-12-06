package com.disareus.vovklod.core.readiness;

import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

import java.util.Arrays;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Tracks per-section Sodium upload readiness across a {@code 128x128} toroidal chunk window ({@code <= 32} vertical sections).
 */
public final class ChunkReadinessTracker {
    public static final int WINDOW_SIDE = 128;
    public static final int WINDOW_MASK = WINDOW_SIDE - 1;
    public static final int MAX_MASKED_SECTIONS = 32;
    public static final int MAX_MASKED_RD_CHUNKS = 63;

    @FunctionalInterface
    public interface DirtyTexelConsumer {
        void accept(int texelX, int texelZ, int bitmask);
    }

    private final int minSectionY;
    private final int sectionsCount;
    private final int fullSectionMask;
    private volatile int maskedRdChunks;
    private final int[] masks = new int[WINDOW_SIDE * WINDOW_SIDE];
    private final boolean[] dirtyFlags = new boolean[WINDOW_SIDE * WINDOW_SIDE];
    private final int[] dirtyIndices = new int[WINDOW_SIDE * WINDOW_SIDE];

    private int dirtyCount;
    private boolean fullUploadRequired = true;
    private int originChunkX = Integer.MIN_VALUE;
    private int originChunkZ = Integer.MIN_VALUE;
    private boolean initialized;

    public ChunkReadinessTracker(int minSectionY, int levelSectionsCount, int vanillaRenderDistance) {
        this(minSectionY, levelSectionsCount, vanillaRenderDistance, null);
    }

    public ChunkReadinessTracker(
            int minSectionY,
            int levelSectionsCount,
            int vanillaRenderDistance,
            Consumer<String> warningLogger) {
        this.minSectionY = minSectionY;
        if (levelSectionsCount > MAX_MASKED_SECTIONS) {
            if (warningLogger != null) {
                warningLogger.accept("Level sectionsCount (" + levelSectionsCount + ") exceeds "
                        + MAX_MASKED_SECTIONS + "; sections >= 32 above minSectionY will bypass GPU masking.");
            }
            this.sectionsCount = MAX_MASKED_SECTIONS;
        } else {
            this.sectionsCount = Math.max(1, levelSectionsCount);
        }
        this.fullSectionMask = (this.sectionsCount >= 32) ? 0xFFFFFFFF : ((1 << this.sectionsCount) - 1);
        this.maskedRdChunks = Math.max(0, Math.min(vanillaRenderDistance, MAX_MASKED_RD_CHUNKS));
    }

    public int minSectionY() {
        return minSectionY;
    }

    public int sectionsCount() {
        return sectionsCount;
    }

    public int fullSectionMask() {
        return fullSectionMask;
    }

    public int maskedRdChunks() {
        return maskedRdChunks;
    }

    public void setMaskedRenderDistance(int vanillaRenderDistance) {
        this.maskedRdChunks = Math.max(0, Math.min(vanillaRenderDistance, MAX_MASKED_RD_CHUNKS));
    }

    public synchronized int originChunkX() {
        return originChunkX;
    }

    public synchronized int originChunkZ() {
        return originChunkZ;
    }

    /**
     * Centers the {@code 128x128} min-corner window around {@code (camChunkX - 64, camChunkZ - 64)}, clearing wrapped stale rows/columns.
     *
     * @return {@code true} if the entire window was newly initialized or cleared (caller should replay committed chunks)
     */
    public synchronized boolean recenter(int camChunkX, int camChunkZ) {
        int newOriginX = camChunkX - 64;
        int newOriginZ = camChunkZ - 64;

        if (!initialized) {
            originChunkX = newOriginX;
            originChunkZ = newOriginZ;
            initialized = true;
            fullUploadRequired = true;
            return true;
        }
        if (newOriginX == originChunkX && newOriginZ == originChunkZ) {
            return false;
        }

        int dx = newOriginX - originChunkX;
        int dz = newOriginZ - originChunkZ;
        if (Math.abs(dx) >= WINDOW_SIDE || Math.abs(dz) >= WINDOW_SIDE) {
            originChunkX = newOriginX;
            originChunkZ = newOriginZ;
            clearAllInternal();
            return true;
        }

        if (dx > 0) {
            for (int x = originChunkX; x < newOriginX; x++) {
                clearColumn(x);
            }
        } else if (dx < 0) {
            for (int x = newOriginX + WINDOW_SIDE; x < originChunkX + WINDOW_SIDE; x++) {
                clearColumn(x);
            }
        }

        if (dz > 0) {
            for (int z = originChunkZ; z < newOriginZ; z++) {
                clearRow(z);
            }
        } else if (dz < 0) {
            for (int z = newOriginZ + WINDOW_SIDE; z < originChunkZ + WINDOW_SIDE; z++) {
                clearRow(z);
            }
        }

        originChunkX = newOriginX;
        originChunkZ = newOriginZ;
        return false;
    }

    public synchronized void onSectionCommitted(int cx, int cy, int cz) {
        if (!initialized || !isInWindow(cx, cz)) {
            return;
        }
        int sectionIdx = cy - minSectionY;
        if (sectionIdx < 0 || sectionIdx >= sectionsCount) {
            return;
        }
        int idx = toroidalIndex(cx, cz);
        int bit = 1 << sectionIdx;
        int prev = masks[idx];
        int next = prev | bit;
        if (next != prev) {
            masks[idx] = next;
            markDirty(idx);
        }
    }

    /**
     * ORs a bitmask of valid section indices into chunk {@code (cx, cz)} under a single monitor acquisition.
     */
    public synchronized void orChunkMask(int cx, int cz, int addMask) {
        int clipped = addMask & fullSectionMask;
        if (!initialized || clipped == 0 || !isInWindow(cx, cz)) {
            return;
        }
        int idx = toroidalIndex(cx, cz);
        int prev = masks[idx];
        int next = prev | clipped;
        if (next != prev) {
            masks[idx] = next;
            markDirty(idx);
        }
    }

    /**
     * Batch-replays a map of committed per-chunk section masks under a single monitor acquisition.
     */
    public synchronized void replayMasks(Long2IntOpenHashMap committedMasks) {
        if (!initialized || committedMasks == null || committedMasks.isEmpty()) {
            return;
        }
        int validMask = this.fullSectionMask;
        for (Long2IntMap.Entry entry : committedMasks.long2IntEntrySet()) {
            int addMask = entry.getIntValue() & validMask;
            if (addMask == 0) {
                continue;
            }
            long key = entry.getLongKey();
            int cx = (int) key;
            int cz = (int) (key >>> 32);
            if (!isInWindow(cx, cz)) {
                continue;
            }
            int idx = toroidalIndex(cx, cz);
            int prev = masks[idx];
            int next = prev | addMask;
            if (next != prev) {
                masks[idx] = next;
                markDirty(idx);
            }
        }
    }

    /**
     * Marks all vertical sections of chunk {@code (cx, cz)} masked so downsampled LOD vertices and translucent water
     * cannot poke through a chunk whose real Sodium sections have already been committed.
     */
    public synchronized void onChunkCommitted(int cx, int cz) {
        if (!initialized || !isInWindow(cx, cz)) {
            return;
        }
        int idx = toroidalIndex(cx, cz);
        if (masks[idx] != 0xFFFFFFFF) {
            masks[idx] = 0xFFFFFFFF;
            markDirty(idx);
        }
    }

    public synchronized void onChunkUnloaded(int cx, int cz) {
        if (!initialized || !isInWindow(cx, cz)) {
            return;
        }
        int idx = toroidalIndex(cx, cz);
        if (masks[idx] != 0) {
            masks[idx] = 0;
            markDirty(idx);
        }
    }

    public synchronized void reset() {
        initialized = false;
        originChunkX = Integer.MIN_VALUE;
        originChunkZ = Integer.MIN_VALUE;
        clearAllInternal();
    }

    public synchronized int getChunkMask(int cx, int cz) {
        if (!initialized || !isInWindow(cx, cz)) {
            return 0;
        }
        return masks[toroidalIndex(cx, cz)];
    }

    public synchronized boolean hasPendingUpdates() {
        return fullUploadRequired || dirtyCount > 0;
    }

    public synchronized int pendingDirtyCount() {
        return dirtyCount;
    }

    /**
     * Checks in a single synchronized call whether all 16 chunks of a {@code 4x4} tile are fully inside the
     * masked radius and have all 32 vertical sections committed.
     */
    public synchronized boolean isTileFullyMasked(int tileX, int tileZ) {
        int rd = this.maskedRdChunks;
        if (!initialized || rd < 3) {
            return false;
        }
        int baseCx = tileX * 4;
        int baseCz = tileZ * 4;
        // Fast tile-level window bounds check (1 check instead of 16)
        int wx0 = baseCx - originChunkX;
        int wz0 = baseCz - originChunkZ;
        if (wx0 < 0 || wx0 + 3 >= WINDOW_SIDE || wz0 < 0 || wz0 + 3 >= WINDOW_SIDE) {
            return false;
        }
        int centerX = originChunkX + 64;
        int centerZ = originChunkZ + 64;
        float maxR = rd - 0.5f;
        float maxR2 = maxR * maxR;
        int requiredMask = this.fullSectionMask;
        for (int dz = 0; dz < 4; dz++) {
            int cz = baseCz + dz;
            int rz = cz - centerZ;
            int rz2 = rz * rz;
            int rowOff = (cz & WINDOW_MASK) << 7;
            for (int dx = 0; dx < 4; dx++) {
                int cx = baseCx + dx;
                int rx = cx - centerX;
                if ((rx * rx) + rz2 > maxR2) {
                    return false;
                }
                if ((masks[rowOff | (cx & WINDOW_MASK)] & requiredMask) != requiredMask) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Copies the full {@code 128x128} mask array directly into {@code dst} (zero heap allocation) and clears pending flags.
     */
    public synchronized void copyFullMasksAndClearPending(java.nio.IntBuffer dst) {
        fullUploadRequired = false;
        Arrays.fill(dirtyFlags, false);
        dirtyCount = 0;
        dst.clear();
        dst.put(masks);
        dst.flip();
    }

    public synchronized boolean consumeFullUploadRequired() {
        boolean result = fullUploadRequired;
        fullUploadRequired = false;
        if (result) {
            Arrays.fill(dirtyFlags, false);
            dirtyCount = 0;
        }
        return result;
    }

    public synchronized int[] snapshotFullMasksCopy() {
        return masks.clone();
    }

    /**
     * Atomically snapshots the full {@code 128x128} mask array and clears all pending full/incremental dirty state.
     * Used when a newly created {@code ReadinessTextureMask} performs its mandatory initial GPU upload.
     */
    public synchronized int[] snapshotFullMasksAndClearPending() {
        fullUploadRequired = false;
        Arrays.fill(dirtyFlags, false);
        dirtyCount = 0;
        return masks.clone();
    }

    public synchronized int drainDirtyTexels(DirtyTexelConsumer consumer) {
        Objects.requireNonNull(consumer, "consumer");
        int count = dirtyCount;
        int i = 0;
        try {
            for (; i < count; i++) {
                int idx = dirtyIndices[i];
                dirtyFlags[idx] = false;
                int tx = idx & WINDOW_MASK;
                int tz = idx >>> 7;
                consumer.accept(tx, tz, masks[idx]);
            }
            return count;
        } finally {
            for (; i < count; i++) {
                dirtyFlags[dirtyIndices[i]] = false;
            }
            dirtyCount = 0;
        }
    }

    private void clearAllInternal() {
        Arrays.fill(masks, 0);
        Arrays.fill(dirtyFlags, false);
        dirtyCount = 0;
        fullUploadRequired = true;
    }

    private void clearColumn(int worldChunkX) {
        int tx = worldChunkX & WINDOW_MASK;
        for (int tz = 0; tz < WINDOW_SIDE; tz++) {
            int idx = (tz << 7) | tx;
            if (masks[idx] != 0) {
                masks[idx] = 0;
                markDirty(idx);
            }
        }
    }

    private void clearRow(int worldChunkZ) {
        int tz = worldChunkZ & WINDOW_MASK;
        int rowOffset = tz << 7;
        for (int tx = 0; tx < WINDOW_SIDE; tx++) {
            int idx = rowOffset | tx;
            if (masks[idx] != 0) {
                masks[idx] = 0;
                markDirty(idx);
            }
        }
    }

    private boolean isInWindow(int cx, int cz) {
        int rx = cx - originChunkX;
        int rz = cz - originChunkZ;
        return rx >= 0 && rx < WINDOW_SIDE && rz >= 0 && rz < WINDOW_SIDE;
    }

    private static int toroidalIndex(int cx, int cz) {
        int tx = cx & WINDOW_MASK;
        int tz = cz & WINDOW_MASK;
        return (tz << 7) | tx;
    }

    private void markDirty(int idx) {
        if (!fullUploadRequired && !dirtyFlags[idx]) {
            dirtyFlags[idx] = true;
            dirtyIndices[dirtyCount++] = idx;
        }
    }
}
