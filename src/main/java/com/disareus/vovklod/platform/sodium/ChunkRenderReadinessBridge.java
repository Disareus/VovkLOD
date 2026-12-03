package com.disareus.vovklod.platform.sodium;

import com.disareus.vovklod.core.readiness.ChunkReadinessTracker;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.world.level.ChunkPos;

/**
 * Thread-safe bridge forwarding exact per-section Sodium 0.6.x–0.8.x render-thread section commits, unloads, and
 * reload resets to the active {@link ChunkReadinessTracker}, replaying committed sections prior to attach/teleport.
 */
public final class ChunkRenderReadinessBridge {
    private static final Object LOCK = new Object();
    private static final Long2IntOpenHashMap COMMITTED_SECTION_MASKS = new Long2IntOpenHashMap();
    private static volatile ChunkReadinessTracker activeTracker;
    private static volatile int minSectionY = -4;

    private ChunkRenderReadinessBridge() {
    }

    public static void attach(ChunkReadinessTracker tracker) {
        synchronized (LOCK) {
            activeTracker = tracker;
            if (tracker != null) {
                minSectionY = tracker.minSectionY();
                replayIntoLocked(tracker);
            }
        }
    }

    public static void replayInto(ChunkReadinessTracker tracker) {
        synchronized (LOCK) {
            if (tracker != null) {
                minSectionY = tracker.minSectionY();
                replayIntoLocked(tracker);
            }
        }
    }

    private static void replayIntoLocked(ChunkReadinessTracker tracker) {
        if (tracker == null || COMMITTED_SECTION_MASKS.isEmpty()) {
            return;
        }
        tracker.replayMasks(COMMITTED_SECTION_MASKS);
    }

    public static void detach(ChunkReadinessTracker tracker) {
        synchronized (LOCK) {
            if (activeTracker == tracker) {
                activeTracker = null;
                COMMITTED_SECTION_MASKS.clear();
                COMMITTED_SECTION_MASKS.trim(256);
            }
        }
    }

    public static void onSectionCommitted(int chunkX, int sectionY, int chunkZ) {
        long key = ChunkPos.asLong(chunkX, chunkZ);
        synchronized (LOCK) {
            ChunkReadinessTracker tracker = activeTracker;
            int baseSecY = (tracker != null) ? tracker.minSectionY() : minSectionY;
            int idx = sectionY - baseSecY;
            int addMask = 0;
            if (idx >= 0 && idx < ChunkReadinessTracker.MAX_MASKED_SECTIONS) {
                addMask |= (1 << idx);
            }
            if (idx + 1 >= 0 && idx + 1 < ChunkReadinessTracker.MAX_MASKED_SECTIONS) {
                addMask |= (1 << (idx + 1));
            }
            if (addMask != 0) {
                int prev = COMMITTED_SECTION_MASKS.get(key);
                int next = prev | addMask;
                if (next != prev) {
                    COMMITTED_SECTION_MASKS.put(key, next);
                }
                if (tracker != null) {
                    tracker.orChunkMask(chunkX, chunkZ, addMask);
                }
            }
        }
    }

    public static void onChunkUnloaded(int chunkX, int chunkZ) {
        synchronized (LOCK) {
            COMMITTED_SECTION_MASKS.remove(ChunkPos.asLong(chunkX, chunkZ));
            ChunkReadinessTracker tracker = activeTracker;
            if (tracker != null) {
                tracker.onChunkUnloaded(chunkX, chunkZ);
            }
        }
    }

    public static void onRendererReset() {
        synchronized (LOCK) {
            COMMITTED_SECTION_MASKS.clear();
            COMMITTED_SECTION_MASKS.trim(256);
            ChunkReadinessTracker tracker = activeTracker;
            if (tracker != null) {
                tracker.reset();
            }
        }
    }
}
