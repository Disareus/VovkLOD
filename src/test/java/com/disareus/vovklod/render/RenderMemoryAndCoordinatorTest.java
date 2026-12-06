package com.disareus.vovklod.render;

import com.disareus.vovklod.core.mesh.ColorResolver;
import com.disareus.vovklod.core.model.CanonicalPalette;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.core.model.VoxelSection;
import com.disareus.vovklod.render.memory.BufferArenaAllocator;
import com.disareus.vovklod.render.memory.DirectStagingPool;
import com.disareus.vovklod.render.memory.TileArenaCache;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
    void tileArenaCacheAllocatesEvictsOffscreenLruReplacesWithoutHolesAndReclaimsEmptyArenas() {
        AtomicInteger nextId = new AtomicInteger(1);
        AtomicInteger deletedArenas = new AtomicInteger();
        AtomicInteger batchBegins = new AtomicInteger();
        AtomicInteger batchEnds = new AtomicInteger();
        AtomicInteger copyCalls = new AtomicInteger();
        AtomicInteger evictedCallbacks = new AtomicInteger();

        TileArenaCache.ArenaBackend fakeBackend = new TileArenaCache.ArenaBackend() {
            @Override
            public int createQuadBuffer(long byteSize) {
                return nextId.getAndIncrement();
            }

            @Override
            public int createQuadTexBuffer(int quadBuffer) {
                return nextId.getAndIncrement();
            }

            @Override
            public void copyQuads(int dstQuadBuffer, long dstByteOffset, ByteBuffer quadData, int byteCount) {
                copyCalls.incrementAndGet();
            }

            @Override
            public void deleteArena(int quadBuffer, int quadTexBuffer) {
                deletedArenas.incrementAndGet();
            }

            @Override
            public int createEmptyVao() {
                return nextId.getAndIncrement();
            }

            @Override
            public void deleteEmptyVao(int vaoId) {
            }

            @Override
            public void beginUploadBatch() {
                batchBegins.incrementAndGet();
            }

            @Override
            public void endUploadBatch() {
                batchEnds.incrementAndGet();
            }
        };

        // 2 arenas max, each holding 10 quads (160 bytes/arena, 320 bytes max VRAM)
        TileArenaCache cache = new TileArenaCache(320L, 10, fakeBackend);
        cache.setEvictionListener((tx, tz) -> evictedCallbacks.incrementAndGet());

        ByteBuffer sixQuads = ByteBuffer.allocate(6 * 16);
        ByteBuffer fourQuads = ByteBuffer.allocate(4 * 16);

        cache.beginUploadBatch();
        var e0 = cache.uploadTile(0, 0, 1, sixQuads.duplicate(), null, 36, 36, 0, 0, 64, 0, null, null);
        var e1 = cache.uploadTile(1, 0, 1, sixQuads.duplicate(), null, 36, 36, 0, 0, 64, 0, null, null);
        cache.endUploadBatch();
        assertNotNull(e0);
        assertNotNull(e1);
        assertEquals(2, cache.arenas().size());
        assertEquals(320L, cache.vramAllocatedBytes());
        assertEquals(1, batchBegins.get());
        assertEquals(1, batchEnds.get());
        assertEquals(2, copyCalls.get());

        // Mark tile (0,0) visible on the new frame; (1,0) is offscreen and eligible for LRU eviction
        long stamp = cache.advanceFrameStamp();
        TileArenaCache.markSeen(e0, stamp);

        // Uploading tile (2,0) (6 quads) must evict offscreen (1,0), NOT visible (0,0)
        var e2 = cache.uploadTile(2, 0, 1, sixQuads.duplicate(), null, 36, 36, 0, 0, 64, 0, null, null);
        assertNotNull(e2);
        assertEquals(1, evictedCallbacks.get());
        assertEquals(2, cache.tileCount());

        // Mark both (0,0) and (2,0) visible -> VRAM cap protects visible tiles, rejecting (3,0) cleanly
        long stamp2 = cache.advanceFrameStamp();
        TileArenaCache.markSeen(e0, stamp2);
        TileArenaCache.markSeen(e2, stamp2);
        assertNull(cache.uploadTile(3, 0, 1, sixQuads.duplicate(), null, 36, 36, 0, 0, 64, 0, null, null));

        // Replacing visible (0,0) with a smaller/equal mesh (4 quads) succeeds cleanly without leaving a hole
        var e0Updated = cache.uploadTile(0, 0, 1, fourQuads.duplicate(), null, 24, 24, 0, 0, 64, 0, null, null);
        assertNotNull(e0Updated);
        assertEquals(2, cache.tileCount());

        // Close must release all arenas cleanly
        cache.close();
        assertEquals(0L, cache.vramAllocatedBytes());
        assertEquals(0, cache.tileCount());
        assertTrue(deletedArenas.get() >= 2);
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

    @Test
    void horizonOccluderCullsHiddenValleysAndPreservesPeaks() {
        var occluder = new LodWorldRenderer.HorizonOccluder();
        occluder.reset();

        // Standard upright forward perspective looking down -Z (camera at origin, 70 deg FOV)
        var vp = new org.joml.Matrix4f()
                .perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 4.0f, 4096.0f)
                .lookAt(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, -1.0f, 0.0f, 1.0f, 0.0f);

        // Closer solid mountain plateau spanning X=[-120..120], Z=[-260..-200] at relative height Y=+40
        occluder.rasterizeSolidPlane(vp, -120.0f, 120.0f, 40.0f, -260.0f, -200.0f);

        // Distant valley strictly behind the ridge at Z=[-700..-636], Y=[-20..+30] MUST be occluded!
        assertTrue(
                occluder.isBoxOccluded(vp, -32.0f, 32.0f, -20.0f, 30.0f, -700.0f, -636.0f),
                "Distant valley hidden behind closer solid mountain wall must be culled by HorizonOccluder");

        // Tall alpine peak rising high above the ridge (Y=+220 at Z=-700) MUST NOT be occluded!
        assertFalse(
                occluder.isBoxOccluded(vp, -32.0f, 32.0f, -20.0f, 220.0f, -700.0f, -636.0f),
                "Tall mountain peak rising above the closer ridge must never be culled");

        // Side valley outside the mountain's horizontal span (X=[300..364]) MUST NOT be occluded!
        assertFalse(
                occluder.isBoxOccluded(vp, 300.0f, 364.0f, -20.0f, 30.0f, -700.0f, -636.0f),
                "Tile outside the horizontal silhouette of the mountain ridge must never be culled");
    }

    @Test
    void bufferArenaAllocatorChecksContiguousSpansAndRejectsDoubleFree() {
        BufferArenaAllocator alloc = new BufferArenaAllocator(10);
        int a = alloc.allocate(3);
        int b = alloc.allocate(3);
        int c = alloc.allocate(3);
        assertEquals(0, a);
        assertEquals(3, b);
        assertEquals(6, c);

        // Free 'a' (3 slots) and 'c' (3 slots) -> total free = 7 (3 + 4), max contiguous = 4
        alloc.free(a, 3);
        alloc.free(c, 3);
        assertTrue(alloc.hasContiguousSpan(4));
        assertFalse(alloc.hasContiguousSpan(5));

        // Double-freeing an already-free span must throw instead of corrupting used
        assertThrows(IllegalStateException.class, () -> alloc.free(a, 3));
        assertEquals(3, alloc.used());
    }

    @Test
    void directStagingPoolDoubleReleaseIsIdempotent() {
        DirectStagingPool pool = new DirectStagingPool(2);
        try {
            var slot1 = pool.tryAcquire().orElseThrow();
            var slot2 = pool.tryAcquire().orElseThrow();
            assertTrue(pool.tryAcquire().isEmpty());

            pool.release(slot1);
            pool.release(slot1); // Duplicate release must be ignored

            var re1 = pool.tryAcquire();
            assertTrue(re1.isPresent());
            assertTrue(pool.tryAcquire().isEmpty(), "Double release must not enqueue duplicate slot");

            pool.release(re1.orElseThrow());
            pool.release(slot2);
        } finally {
            pool.close();
        }
    }

    @Test
    void permanentStagingOverflowAtStride16StopsInfiniteRetryLoop() throws Exception {
        // Tiny 16-byte vertex staging buffer guarantees overflow even at stride=16 (1 quad = 16B, cube needs 6 quads = 96B)
        DirectStagingPool tinyPool = new DirectStagingPool(2, 16, 64);
        ExecutorService workers = Executors.newSingleThreadExecutor();
        try {
            CanonicalPalette blocks = CanonicalPalette.forBlocks("minecraft:air");
            CanonicalPalette biomes = CanonicalPalette.forBiomes("minecraft:plains");
            int stone = blocks.getOrRegister("minecraft:stone");
            int plains = biomes.getOrRegister("minecraft:plains");
            VoxelSection solid = VoxelSection.ofUniform(VoxelSection.pack(stone, plains, 15, 0, false, true));
            VoxelChunkSnapshot snap = new VoxelChunkSnapshot(0, 0, 0, 1, blocks, biomes, new VoxelSection[]{solid});

            LodTileMeshCoordinator coord = new LodTileMeshCoordinator(
                    (cx, cz) -> CompletableFuture.completedFuture(
                            (cx == 0 && cz == 0) ? Optional.of(snap) : Optional.empty()),
                    tinyPool,
                    (blk, bio, flags, top) -> 0x808080,
                    workers);
            try {
                assertTrue(coord.tryScheduleTile(0, 0, 0, 0, 0, false));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (coord.inFlightCount() > 0 && System.nanoTime() < deadline) {
                    Thread.sleep(5);
                }
                assertEquals(0, coord.inFlightCount());
                assertEquals(LodTileMeshCoordinator.TileState.READY, coord.getTileState(0, 0),
                        "Permanent overflow at stride 16 must settle to READY instead of spinning endlessly as DIRTY");
            } finally {
                coord.close();
            }
        } finally {
            workers.shutdownNow();
            tinyPool.close();
        }
    }
}
