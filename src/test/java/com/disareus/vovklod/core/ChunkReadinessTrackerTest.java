package com.disareus.vovklod.core;

import com.disareus.vovklod.core.readiness.ChunkReadinessTracker;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ChunkReadinessTrackerTest {

    @Test
    void tracksNegativeSectionsClampsTo32AndResetsWrappedRowsAndTeleports() {
        AtomicInteger warnCount = new AtomicInteger();
        // Overworld-style minSectionY = -4, tall custom sections = 40 (> 32 clamp), render distance = 96 (> 63 clamp)
        ChunkReadinessTracker tracker = new ChunkReadinessTracker(-4, 40, 96, msg -> warnCount.incrementAndGet());
        assertEquals(1, warnCount.get());
        assertEquals(32, tracker.sectionsCount());
        assertEquals(ChunkReadinessTracker.MAX_MASKED_RD_CHUNKS, tracker.maskedRdChunks());

        assertTrue(tracker.recenter(0, 0));
        assertFalse(tracker.recenter(0, 0));
        assertEquals(-64, tracker.originChunkX());
        assertEquals(-64, tracker.originChunkZ());
        assertTrue(tracker.consumeFullUploadRequired());
        assertFalse(tracker.consumeFullUploadRequired());

        // Commit empty/solid sections in negative chunk coords & top sections
        tracker.onSectionCommitted(-1, -4, -1); // bit 0
        tracker.onSectionCommitted(-1, 19, -1); // bit 23 (surface stays masked even if caves below didn't commit)
        tracker.onSectionCommitted(-1, 30, -1); // sectionIdx = 34 (>= 32) must be ignored cleanly
        int mask = tracker.getChunkMask(-1, -1);
        assertEquals((1 << 0) | (1 << 23), mask);

        // Out-of-window coordinate at origin + 128 must NOT alias onto origin (-64)
        tracker.onSectionCommitted(64, 0, -64);
        assertEquals(0, tracker.getChunkMask(-64, -64));
        assertEquals(0, tracker.getChunkMask(64, -64));

        // Drain dirty texels checks negative bitwise & 127 wrap (-1 & 127 == 127)
        AtomicInteger dirtySeen = new AtomicInteger();
        int drained = tracker.drainDirtyTexels((tx, tz, bitmask) -> {
            assertEquals(127, tx);
            assertEquals(127, tz);
            assertEquals(mask, bitmask);
            dirtySeen.incrementAndGet();
        });
        assertEquals(1, drained);
        assertEquals(1, dirtySeen.get());

        // Recenter eastward by 1 chunk -> column -64 leaves window and wraps cleanly to 0 before chunk +64 arrives
        tracker.onSectionCommitted(-64, 0, 0);
        assertNotEquals(0, tracker.getChunkMask(-64, 0));
        assertFalse(tracker.recenter(1, 0));
        assertEquals(-63, tracker.originChunkX());
        assertEquals(0, tracker.getChunkMask(-64, 0));
        assertEquals(0, tracker.getChunkMask(64, 0)); // cleared before reuse

        // Chunk unload clears remaining bits
        tracker.onChunkUnloaded(-1, -1);
        assertEquals(0, tracker.getChunkMask(-1, -1));

        // Teleport >= 128 chunks forces full mask clear
        tracker.onSectionCommitted(0, 0, 0);
        assertNotEquals(0, tracker.getChunkMask(0, 0));
        assertTrue(tracker.recenter(500, -500));
        assertTrue(tracker.consumeFullUploadRequired());
        assertEquals(0, tracker.getChunkMask(500, -500));

        // Whole-column commit masks every section bit (0xFFFFFFFF) and full snapshot clears pending state cleanly
        tracker.onChunkCommitted(500, -500);
        assertEquals(0xFFFFFFFF, tracker.getChunkMask(500, -500));
        assertTrue(tracker.hasPendingUpdates());
        int[] fullSnapshot = tracker.snapshotFullMasksAndClearPending();
        assertFalse(tracker.hasPendingUpdates());
        int tx = 500 & ChunkReadinessTracker.WINDOW_MASK;
        int tz = (-500) & ChunkReadinessTracker.WINDOW_MASK;
        assertEquals(0xFFFFFFFF, fullSnapshot[(tz << 7) | tx]);

        // Dynamic render distance updates clamp cleanly
        tracker.setMaskedRenderDistance(12);
        assertEquals(12, tracker.maskedRdChunks());
        tracker.setMaskedRenderDistance(100);
        assertEquals(ChunkReadinessTracker.MAX_MASKED_RD_CHUNKS, tracker.maskedRdChunks());
        tracker.setMaskedRenderDistance(-5);
        assertEquals(0, tracker.maskedRdChunks());

        // Single-lock isTileFullyMasked check & zero-allocation IntBuffer full copy
        tracker.setMaskedRenderDistance(12);
        tracker.recenter(0, 0);
        assertFalse(tracker.isTileFullyMasked(0, 0));
        for (int dz = 0; dz < 4; dz++) {
            for (int dx = 0; dx < 4; dx++) {
                tracker.onChunkCommitted(dx, dz);
            }
        }
        assertTrue(tracker.isTileFullyMasked(0, 0));
        tracker.onChunkUnloaded(3, 3);
        assertFalse(tracker.isTileFullyMasked(0, 0));

        java.nio.IntBuffer directCopy = java.nio.ByteBuffer
                .allocateDirect(ChunkReadinessTracker.WINDOW_SIDE * ChunkReadinessTracker.WINDOW_SIDE * Integer.BYTES)
                .order(java.nio.ByteOrder.nativeOrder())
                .asIntBuffer();
        tracker.copyFullMasksAndClearPending(directCopy);
        assertFalse(tracker.hasPendingUpdates());
        assertEquals(0xFFFFFFFF, directCopy.get(0));
        assertEquals(0, directCopy.get((3 << 7) | 3));
    }

    @Test
    void tileFullyMaskedMatchesOverworld24SectionMaskAndResetForcesReinit() {
        ChunkReadinessTracker tracker = new ChunkReadinessTracker(-4, 24, 12);
        assertEquals(0x00FFFFFF, tracker.fullSectionMask());
        assertTrue(tracker.recenter(0, 0));

        // Commit only the 24 real Overworld sections (0x00FFFFFF, not 0xFFFFFFFF) for all 16 chunks of tile (0, 0)
        int overworld24Mask = (1 << 24) - 1;
        for (int dz = 0; dz < 4; dz++) {
            for (int dx = 0; dx < 4; dx++) {
                tracker.orChunkMask(dx, dz, overworld24Mask);
            }
        }
        assertTrue(tracker.isTileFullyMasked(0, 0),
                "Tile with all 24 Overworld sections committed must report fully masked");

        // After reset(), recentering on the SAME origin (0, 0) must re-initialize and return true
        tracker.reset();
        assertTrue(tracker.recenter(0, 0), "recenter after reset() at same origin must return true");
        assertFalse(tracker.isTileFullyMasked(0, 0));
    }
}
