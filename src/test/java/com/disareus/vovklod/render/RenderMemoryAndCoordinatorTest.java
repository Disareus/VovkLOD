package com.disareus.vovklod.render;

import com.disareus.vovklod.core.mesh.ColorResolver;
import com.disareus.vovklod.core.model.CanonicalPalette;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.core.model.VoxelSection;
import com.disareus.vovklod.render.memory.BufferArenaAllocator;
import com.disareus.vovklod.render.memory.DirectStagingPool;
import com.disareus.vovklod.render.memory.TileVramCache;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RenderMemoryAndCoordinatorTest {

    @Test
    void directStagingPoolAllocatesReusablePairsAndFreesAllOnClose() {
        DirectStagingPool pool = new DirectStagingPool(2);
        long expectedBytes = 2L * (DirectStagingPool.DEFAULT_VERTEX_SLOT_BYTES + DirectStagingPool.DEFAULT_INDEX_SLOT_BYTES);
        assertEquals(expectedBytes, pool.stagingOffheapBytes());
        assertTrue(pool.stagingOffheapBytes() <= DirectStagingPool.MAX_STAGING_CAP_BYTES);

        var slot1 = pool.tryAcquire();
        var slot2 = pool.tryAcquire();
        var slot3 = pool.tryAcquire();
        assertTrue(slot1.isPresent());
        assertTrue(slot2.isPresent());
        assertTrue(slot3.isEmpty());

        pool.release(slot1.get());
        assertTrue(pool.tryAcquire().isPresent());

        // Closing while slot2 is still checked out must defer native free until release(slot2) (zero use-after-free)
        pool.close();
        assertEquals(0L, pool.stagingOffheapBytes());
        slot2.get().vertexBuffer().putInt(0, 42);
        assertEquals(42, slot2.get().vertexBuffer().getInt(0));
        pool.release(slot2.get());
    }

    @Test
    void bufferArenaAllocatorSubAllocatesAndCoalescesAdjacentSpansWithoutFragmentation() {
        BufferArenaAllocator alloc = new BufferArenaAllocator(1000);
        int a = alloc.allocate(300);
        int b = alloc.allocate(400);
        int c = alloc.allocate(300);
        assertEquals(0, a);
        assertEquals(300, b);
        assertEquals(700, c);
        assertEquals(1000, alloc.used());
        assertEquals(-1, alloc.allocate(1), "Full arena must reject further allocations");
        assertEquals(0, alloc.freeSpanCount());

        // Free left and right first (2 disconnected spans), then middle -> must coalesce into 1 single span!
        alloc.free(a, 300);
        alloc.free(c, 300);
        assertEquals(2, alloc.freeSpanCount());
        assertEquals(400, alloc.used());

        alloc.free(b, 400);
        assertEquals(1, alloc.freeSpanCount(), "Adjacent freed spans must coalesce into one contiguous span");
        assertTrue(alloc.isEmpty());
        assertEquals(0, alloc.allocate(1000), "Full 1000-element allocation must succeed after coalescing");
    }

    @Test
    void tileVramCacheProtectsVisibleDrawsEvictsOffscreenLruAndDrainsDeletions() {
        AtomicInteger deletedBuffers = new AtomicInteger();
        AtomicInteger deletedVaos = new AtomicInteger();
        AtomicInteger evictedCallbacks = new AtomicInteger();
        TileVramCache cache = new TileVramCache(1000L, id -> deletedBuffers.incrementAndGet(), id -> deletedVaos.incrementAndGet());
        cache.setEvictionListener((tx, tz) -> {
            assertEquals(1, tx);
            assertEquals(0, tz);
            evictedCallbacks.incrementAndGet();
        });

        long k0 = TileVramCache.packTileKey(0, 0);
        long k1 = TileVramCache.packTileKey(1, 0);
        long k2 = TileVramCache.packTileKey(2, 0);

        cache.putEntry(new TileVramCache.TileGpuEntry(k0, 0, 0, 1, 10, 11, 6, 2, 400L));
        cache.putEntry(new TileVramCache.TileGpuEntry(k1, 1, 0, 2, 12, 13, 6, 2, 400L));
        assertEquals(800L, cache.vramAllocatedBytes());

        cache.beginFrame(List.of(k0));
        assertTrue(cache.canFitUpload(k2, 400L));
        cache.putEntry(new TileVramCache.TileGpuEntry(k2, 2, 0, 3, 14, 15, 6, 2, 400L));
        assertTrue(cache.contains(k0));
        assertFalse(cache.contains(k1));
        assertEquals(1, evictedCallbacks.get());
        assertEquals(800L, cache.vramAllocatedBytes());

        assertEquals(3, cache.drainDeletionsOnRenderThread());
        assertEquals(1, deletedVaos.get());
        assertEquals(2, deletedBuffers.get());

        cache.beginFrame(List.of(k0, k2));
        assertFalse(cache.canFitUpload(TileVramCache.packTileKey(3, 0), 400L));

        cache.close();
        assertEquals(0L, cache.vramAllocatedBytes());
        assertEquals(3, deletedVaos.get());
        assertEquals(6, deletedBuffers.get());
    }

    @Test
    void coordinatorSchedulesAsyncContinuationsLimitsUploadsAndHandlesEpochInvalidation() throws Exception {
        DirectStagingPool pool = new DirectStagingPool(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            CanonicalPalette blocks = new CanonicalPalette("minecraft:air");
            CanonicalPalette biomes = new CanonicalPalette("minecraft:plains");
            int stone = blocks.getOrRegister("minecraft:stone");
            int plains = biomes.getOrRegister("minecraft:plains");
            int solidVoxel = VoxelSection.pack(stone, plains, 15, 0, false, true);

            LodTileMeshCoordinator.ChunkLoader loader = (cx, cz) -> {
                if (cx >= 0 && cx < 4 && cz >= 0 && cz < 4) {
                    VoxelSection[] sections = new VoxelSection[8];
                    for (int i = 0; i < 4; i++) {
                        sections[i] = VoxelSection.EMPTY;
                    }
                    for (int i = 4; i < 8; i++) {
                        sections[i] = VoxelSection.ofUniform(solidVoxel);
                    }
                    return CompletableFuture.completedFuture(
                            Optional.of(new VoxelChunkSnapshot(cx, cz, -4, 8, blocks, biomes, sections)));
                }
                return CompletableFuture.completedFuture(Optional.empty());
            };

            ColorResolver resolver = (b, bio, flags, top) -> 0x606060;
            try (LodTileMeshCoordinator coordinator = new LodTileMeshCoordinator(loader, pool, resolver, workers)) {
                coordinator.scheduleVisibleTiles(0, 0, List.of(new LodTileMeshCoordinator.TileCoord(0, 0)), -64);

                long deadline = System.currentTimeMillis() + 5000L;
                while (coordinator.pendingUploadCount() == 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10L);
                }
                assertEquals(1, coordinator.pendingUploadCount());

                AtomicInteger uploaded = new AtomicInteger();
                int drained = coordinator.drainCompletedUploads(
                        LodTileMeshCoordinator.MAX_UPLOADS_PER_FRAME,
                        (tx, tz, stride, vBuf, iBuf, idxCount, opaqueIdxCount) -> {
                            assertEquals(0, tx);
                            assertEquals(0, tz);
                            assertEquals(1, stride);
                            assertTrue(idxCount > 0);
                            assertEquals(idxCount, opaqueIdxCount);
                            uploaded.incrementAndGet();
                        });
                assertEquals(1, drained);
                assertEquals(1, uploaded.get());
                assertEquals(LodTileMeshCoordinator.TileState.READY, coordinator.getTileState(0, 0));

                // Marking a DIFFERENT tile dirty must NOT invalidate Tile (0, 0)'s completed upload
                coordinator.invalidateAllGpuTiles();
                coordinator.scheduleVisibleTiles(0, 0, List.of(new LodTileMeshCoordinator.TileCoord(0, 0)), -64);
                coordinator.markChunkDirty(8, 8); // 4x4 tile (2, 2), separate from tile (0, 0)
                deadline = System.currentTimeMillis() + 5000L;
                while (coordinator.pendingUploadCount() == 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(10L);
                }
                assertEquals(1, coordinator.pendingUploadCount());
                int drainedAfterOtherDirty = coordinator.drainCompletedUploads(
                        LodTileMeshCoordinator.MAX_UPLOADS_PER_FRAME,
                        (tx, tz, stride, vBuf, iBuf, idxCount, opaqueIdxCount) -> assertEquals(0, tx));
                assertEquals(1, drainedAfterOtherDirty);

                long prevEpoch = coordinator.currentEpoch();
                coordinator.invalidateAllGpuTiles();
                assertTrue(coordinator.currentEpoch() > prevEpoch);
                assertEquals(LodTileMeshCoordinator.TileState.UNLOADED, coordinator.getTileState(0, 0));
            }
        } finally {
            workers.shutdownNow();
            pool.close();
        }
    }
}
