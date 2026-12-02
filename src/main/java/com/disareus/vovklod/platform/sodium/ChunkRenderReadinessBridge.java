package com.disareus.vovklod.platform.sodium;

import com.disareus.vovklod.core.readiness.ChunkReadinessTracker;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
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
        int baseSecY = tracker.minSectionY();
        int maxBits = tracker.sectionsCount();
        for (Long2IntMap.Entry entry : COMMITTED_SECTION_MASKS.long2IntEntrySet()) {
            int mask = entry.getIntValue();
            if (mask == 0) {
                continue;
            }
            long key = entry.getLongKey();
            int cx = ChunkPos.getX(key);
            int cz = ChunkPos.getZ(key);
            int remaining = mask;
            while (remaining != 0) {
                int bit = Integer.numberOfTrailingZeros(remaining);
                if (bit < maxBits) {
                    tracker.onSectionCommitted(cx, baseSecY + bit, cz);
                }
                remaining &= remaining - 1;
            }
        }
    }

    public static void detach(ChunkReadinessTracker tracker) {
        synchronized (LOCK) {
            if (activeTracker == tracker) {
                activeTracker = null;
            }
        }
    }

    public static void onSectionCommitted(int chunkX, int sectionY, int chunkZ) {
        ChunkReadinessTracker tracker;
        long key = ChunkPos.asLong(chunkX, chunkZ);
        synchronized (LOCK) {
            tracker = activeTracker;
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
                COMMITTED_SECTION_MASKS.put(key, COMMITTED_SECTION_MASKS.get(key) | addMask);
            }
        }
        if (tracker != null) {
            // Mask only the actually uploaded section (+1 above for stride bleed), never unbuilt sections below
            tracker.onSectionCommitted(chunkX, sectionY, chunkZ);
            tracker.onSectionCommitted(chunkX, sectionY + 1, chunkZ);
        }
    }

    public static void onChunkUnloaded(int chunkX, int chunkZ) {
        ChunkReadinessTracker tracker;
        synchronized (LOCK) {
            COMMITTED_SECTION_MASKS.remove(ChunkPos.asLong(chunkX, chunkZ));
            tracker = activeTracker;
        }
        if (tracker != null) {
            tracker.onChunkUnloaded(chunkX, chunkZ);
        }
    }

    public static void onRendererReset() {
        ChunkReadinessTracker tracker;
        synchronized (LOCK) {
            COMMITTED_SECTION_MASKS.clear();
            tracker = activeTracker;
        }
        if (tracker != null) {
            tracker.reset();
        }
    }
}
