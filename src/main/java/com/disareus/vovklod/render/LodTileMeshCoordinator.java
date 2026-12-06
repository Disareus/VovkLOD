package com.disareus.vovklod.render;

import com.disareus.vovklod.core.downsample.VoxelMipDownsampler;
import com.disareus.vovklod.core.mesh.ColorResolver;
import com.disareus.vovklod.core.mesh.LodBlockQuality;
import com.disareus.vovklod.core.mesh.VoxelGreedyMesher;
import com.disareus.vovklod.core.model.CanonicalPalette;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.render.memory.DirectStagingPool;
import com.disareus.vovklod.render.memory.TileArenaCache;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Coordinates {@code 4x4}-chunk 3D voxel tile states, nearest-first scheduling, {@code +-4} hysteresis, and bounded uploads.
 */
public final class LodTileMeshCoordinator implements AutoCloseable {
    public static final int MAX_UPLOADS_PER_FRAME = 16;
    public static final int MAX_IN_FLIGHT_BUILDS = 12;
    public static final int STARTUP_MAX_UPLOADS_PER_FRAME = 32;
    public static final int STARTUP_PREBUILT_BLAST_PER_FRAME = 128;
    public static final int STARTUP_MAX_IN_FLIGHT_BUILDS = 16;
    private static final long STARTUP_BURST_DURATION_NANOS = 4_500_000_000L;

    /**
     * Compact 12-byte vertex mesh pre-built on startup worker threads during world load, ready for Frame-1 GPU blast.
     */
    public record PrebuiltTileMesh(
            int tileX,
            int tileZ,
            int stride,
            byte[] vertexBytes,
            int indexCount,
            int opaqueIndexCount,
            int cutoutIndexCount,
            int minWorldY,
            int maxWorldY,
            int solidHorizonY,
            int[] opaqueDirQuads,
            int[] waterDirQuads) {
        public PrebuiltTileMesh(
                int tileX,
                int tileZ,
                int stride,
                byte[] vertexBytes,
                int indexCount,
                int opaqueIndexCount,
                int minWorldY,
                int maxWorldY,
                int solidHorizonY,
                int[] opaqueDirQuads,
                int[] waterDirQuads) {
            this(tileX, tileZ, stride, vertexBytes, indexCount, opaqueIndexCount, 0,
                    minWorldY, maxWorldY, solidHorizonY, opaqueDirQuads, waterDirQuads);
        }

        public PrebuiltTileMesh(
                int tileX,
                int tileZ,
                int stride,
                byte[] vertexBytes,
                int indexCount,
                int opaqueIndexCount,
                int minWorldY,
                int maxWorldY,
                int[] opaqueDirQuads,
                int[] waterDirQuads) {
            this(tileX, tileZ, stride, vertexBytes, indexCount, opaqueIndexCount, 0,
                    minWorldY, maxWorldY, Integer.MIN_VALUE, opaqueDirQuads, waterDirQuads);
        }
    }

    public enum TileState {
        UNLOADED,
        DIRTY,
        MESHING,
        READY
    }

    @FunctionalInterface
    public interface ChunkLoader {
        CompletableFuture<Optional<VoxelChunkSnapshot>> loadChunk(int chunkX, int chunkZ);
    }

    @FunctionalInterface
    public interface UploadConsumer {
        void accept(
                int tileX,
                int tileZ,
                int stride,
                ByteBuffer vertexData,
                ByteBuffer indexData,
                int indexCount,
                int opaqueIndexCount);
    }

    @FunctionalInterface
    public interface UploadTryConsumer {
        boolean tryAccept(
                int tileX,
                int tileZ,
                int stride,
                ByteBuffer vertexData,
                ByteBuffer indexData,
                int indexCount,
                int opaqueIndexCount);
    }

    @FunctionalInterface
    public interface BoundedUploadTryConsumer {
        boolean tryAccept(
                int tileX,
                int tileZ,
                int stride,
                ByteBuffer vertexData,
                ByteBuffer indexData,
                int indexCount,
                int opaqueIndexCount,
                int minWorldY,
                int maxWorldY);
    }

    @FunctionalInterface
    public interface DirectionalUploadTryConsumer {
        boolean tryAccept(
                int tileX,
                int tileZ,
                int stride,
                ByteBuffer vertexData,
                ByteBuffer indexData,
                int indexCount,
                int opaqueIndexCount,
                int minWorldY,
                int maxWorldY,
                int[] opaqueDirQuads,
                int[] waterDirQuads);
    }

    @FunctionalInterface
    public interface HorizonUploadTryConsumer {
        boolean tryAccept(
                int tileX,
                int tileZ,
                int stride,
                ByteBuffer quadData,
                ByteBuffer indexData,
                int indexCount,
                int opaqueIndexCount,
                int minWorldY,
                int maxWorldY,
                int solidHorizonY,
                int[] opaqueDirQuads,
                int[] waterDirQuads);
    }

    @FunctionalInterface
    public interface CutoutHorizonUploadTryConsumer {
        boolean tryAccept(
                int tileX,
                int tileZ,
                int stride,
                ByteBuffer quadData,
                ByteBuffer indexData,
                int indexCount,
                int opaqueIndexCount,
                int cutoutIndexCount,
                int minWorldY,
                int maxWorldY,
                int solidHorizonY,
                int[] opaqueDirQuads,
                int[] waterDirQuads);
    }

    public record TileCoord(int tileX, int tileZ) {
    }

    public static final class TileRecord {
        private TileState state = TileState.UNLOADED;
        private int stride;
        private long generation;
        private boolean queuedDirty;

        public synchronized TileState state() {
            return state;
        }

        public synchronized int stride() {
            return stride;
        }
    }

    private record CompletedUpload(
            int tileX,
            int tileZ,
            int stride,
            long invalidationEpoch,
            DirectStagingPool.StagingSlot slot,
            int indexCount,
            int opaqueIndexCount,
            int cutoutIndexCount,
            int minWorldY,
            int maxWorldY,
            int solidHorizonY,
            int[] opaqueDirQuads,
            int[] waterDirQuads) {
    }

    private final ChunkLoader chunkLoader;
    private final DirectStagingPool stagingPool;
    private final ColorResolver colorResolver;
    private final ExecutorService workerPool;
    private final Supplier<LodBlockQuality> qualitySupplier;
    private final IntSupplier maskedRdSupplier;

    private final ConcurrentHashMap<Long, TileRecord> tiles = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Long> dirtyPriorityQueue = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<CompletedUpload> completedUploads = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<PrebuiltTileMesh> prebuiltUploads = new ConcurrentLinkedQueue<>();
    private ByteBuffer prebuiltDirectScratch;
    private final AtomicLong epoch = new AtomicLong(1L);
    private final AtomicLong jobCounter = new AtomicLong(1L);
    private final AtomicInteger inFlightBuilds = new AtomicInteger(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile long startupBurstUntilNs;
    private volatile float screenSpaceScale = 1.0f;

    public LodTileMeshCoordinator(
            ChunkLoader chunkLoader,
            DirectStagingPool stagingPool,
            ColorResolver colorResolver,
            ExecutorService workerPool) {
        this(chunkLoader, stagingPool, colorResolver, workerPool, () -> LodBlockQuality.HIGH, () -> 0);
    }

    public LodTileMeshCoordinator(
            ChunkLoader chunkLoader,
            DirectStagingPool stagingPool,
            ColorResolver colorResolver,
            ExecutorService workerPool,
            Supplier<LodBlockQuality> qualitySupplier) {
        this(chunkLoader, stagingPool, colorResolver, workerPool, qualitySupplier, () -> 0);
    }

    public LodTileMeshCoordinator(
            ChunkLoader chunkLoader,
            DirectStagingPool stagingPool,
            ColorResolver colorResolver,
            ExecutorService workerPool,
            Supplier<LodBlockQuality> qualitySupplier,
            IntSupplier maskedRdSupplier) {
        this.chunkLoader = Objects.requireNonNull(chunkLoader, "chunkLoader");
        this.stagingPool = Objects.requireNonNull(stagingPool, "stagingPool");
        this.colorResolver = Objects.requireNonNull(colorResolver, "colorResolver");
        this.workerPool = Objects.requireNonNull(workerPool, "workerPool");
        this.qualitySupplier = Objects.requireNonNull(qualitySupplier, "qualitySupplier");
        this.maskedRdSupplier = Objects.requireNonNull(maskedRdSupplier, "maskedRdSupplier");
    }

    public TileState getTileState(int tileX, int tileZ) {
        TileRecord rec = tiles.get(TileArenaCache.packTileKey(tileX, tileZ));
        return rec != null ? rec.state() : TileState.UNLOADED;
    }

    public long currentEpoch() {
        return epoch.get();
    }

    public int pendingUploadCount() {
        return completedUploads.size() + prebuiltUploads.size();
    }

    /**
     * Updates the screen-space projected pixel scale ({@code 1.0} = 1080p @ 70° FOV) quantized to 0.1 steps so
     * high-res monitors (1440p/4K) keep crisp 1x1/2x2 voxels without triggering rebuild jitter on minor FOV changes.
     */
    public void setScreenSpaceScale(float rawScale) {
        float clamped = Math.max(0.70f, Math.min(2.50f, rawScale));
        float quantized = Math.round(clamped * 10.0f) * 0.1f;
        this.screenSpaceScale = quantized;
    }

    /**
     * Ingests pre-meshed startup tiles built during the world-loading screen so Frame 1 can blast them directly into VRAM.
     */
    public void ingestPrebuiltMeshes(Collection<PrebuiltTileMesh> meshes) {
        if (closed.get() || meshes == null || meshes.isEmpty()) {
            return;
        }
        for (PrebuiltTileMesh mesh : meshes) {
            if (mesh == null || mesh.vertexBytes() == null || mesh.vertexBytes().length == 0 || mesh.indexCount() <= 0) {
                continue;
            }
            long key = TileArenaCache.packTileKey(mesh.tileX(), mesh.tileZ());
            TileRecord rec = tiles.computeIfAbsent(key, k -> new TileRecord());
            synchronized (rec) {
                if (rec.state == TileState.UNLOADED) {
                    rec.state = TileState.READY;
                    rec.stride = mesh.stride();
                    rec.generation = jobCounter.incrementAndGet();
                    prebuiltUploads.add(mesh);
                }
            }
        }
    }

    /**
     * Drains up to {@code maxPerFrame} pre-built startup meshes directly to the GPU arena (zero worker/staging contention).
     */
    public int drainPrebuiltUploads(int maxPerFrame, DirectionalUploadTryConsumer consumer) {
        Objects.requireNonNull(consumer, "consumer");
        return drainPrebuiltUploadsHorizon(maxPerFrame,
                (tx, tz, stride, qBuf, iBuf, idxCount, opaqueIdxCount, minY, maxY, horizonY, opaqueDirs, waterDirs) ->
                        consumer.tryAccept(tx, tz, stride, qBuf, iBuf, idxCount, opaqueIdxCount, minY, maxY, opaqueDirs, waterDirs));
    }

    public int drainPrebuiltUploadsHorizon(int maxPerFrame, HorizonUploadTryConsumer consumer) {
        Objects.requireNonNull(consumer, "consumer");
        return drainPrebuiltUploadsCutout(maxPerFrame,
                (tx, tz, stride, qBuf, iBuf, idxCount, opaqueIdxCount, cutoutIdxCount, minY, maxY, horizonY, opaqueDirs, waterDirs) ->
                        consumer.tryAccept(tx, tz, stride, qBuf, iBuf, idxCount, opaqueIdxCount, minY, maxY, horizonY, opaqueDirs, waterDirs));
    }

    public int drainPrebuiltUploadsCutout(int maxPerFrame, CutoutHorizonUploadTryConsumer consumer) {
        if (closed.get() || prebuiltUploads.isEmpty()) {
            return 0;
        }
        Objects.requireNonNull(consumer, "consumer");
        int limit = Math.max(1, maxPerFrame);
        int uploaded = 0;

        ByteBuffer scratch = this.prebuiltDirectScratch;
        while (uploaded < limit) {
            PrebuiltTileMesh mesh = prebuiltUploads.poll();
            if (mesh == null) {
                break;
            }
            byte[] bytes = mesh.vertexBytes();
            if (scratch == null || scratch.capacity() < bytes.length) {
                int newCap = Math.max(256 * 1024, Integer.highestOneBit(bytes.length) << 1);
                scratch = ByteBuffer.allocateDirect(newCap).order(ByteOrder.nativeOrder());
                this.prebuiltDirectScratch = scratch;
            }
            scratch.clear();
            scratch.put(bytes);
            scratch.flip();

            boolean accepted = consumer.tryAccept(
                    mesh.tileX(),
                    mesh.tileZ(),
                    mesh.stride(),
                    scratch,
                    null,
                    mesh.indexCount(),
                    mesh.opaqueIndexCount(),
                    mesh.cutoutIndexCount(),
                    mesh.minWorldY(),
                    mesh.maxWorldY(),
                    mesh.solidHorizonY(),
                    mesh.opaqueDirQuads(),
                    mesh.waterDirQuads());
            if (accepted) {
                uploaded++;
            } else {
                markTileDirty(mesh.tileX(), mesh.tileZ());
            }
        }
        if (prebuiltUploads.isEmpty()) {
            this.prebuiltDirectScratch = null; // Release temporary direct upload scratch as soon as Frame-1 blast finishes
        }
        return uploaded;
    }

    public int inFlightCount() {
        return inFlightBuilds.get();
    }

    /**
     * Activates a short startup burst window so pre-warmed base-horizon tiles mesh and upload to VRAM within frames of world join.
     */
    public void beginStartupBurst() {
        this.startupBurstUntilNs = System.nanoTime() + STARTUP_BURST_DURATION_NANOS;
    }

    public boolean isStartupBurstActive() {
        long until = this.startupBurstUntilNs;
        return until != 0L && System.nanoTime() < until;
    }

    public int activeMaxInFlightBuilds() {
        return isStartupBurstActive() ? STARTUP_MAX_IN_FLIGHT_BUILDS : MAX_IN_FLIGHT_BUILDS;
    }

    public int activeMaxUploadsPerFrame() {
        return isStartupBurstActive() ? STARTUP_MAX_UPLOADS_PER_FRAME : MAX_UPLOADS_PER_FRAME;
    }

    /**
     * Eagerly schedules nearest-first base-horizon tiles for meshing (called on world entry while loading screen finishes).
     */
    public int scheduleStartupRing(int camChunkX, int camChunkZ, int radiusChunks, int minBuildHeight) {
        int maxInFlight = activeMaxInFlightBuilds();
        if (closed.get() || inFlightBuilds.get() >= maxInFlight || radiusChunks <= 0) {
            return 0;
        }
        int side = VoxelGreedyMesher.TILE_CHUNK_SIDE;
        int camTileX = Math.floorDiv(camChunkX, side);
        int camTileZ = Math.floorDiv(camChunkZ, side);
        int maxTileR = Math.floorDiv(radiusChunks + side - 1, side);
        int dispatched = 0;

        for (int r = 0; r <= maxTileR && inFlightBuilds.get() < maxInFlight; r++) {
            if (r == 0) {
                if (tryScheduleTile(camTileX, camTileZ, camChunkX, camChunkZ, minBuildHeight, false)) {
                    dispatched++;
                }
                continue;
            }
            for (int dx = -r; dx <= r && inFlightBuilds.get() < maxInFlight; dx++) {
                if (tryScheduleTile(camTileX + dx, camTileZ - r, camChunkX, camChunkZ, minBuildHeight, false)) {
                    dispatched++;
                }
            }
            for (int dz = -r + 1; dz <= r && inFlightBuilds.get() < maxInFlight; dz++) {
                if (tryScheduleTile(camTileX + r, camTileZ + dz, camChunkX, camChunkZ, minBuildHeight, false)) {
                    dispatched++;
                }
            }
            for (int dx = r - 1; dx >= -r && inFlightBuilds.get() < maxInFlight; dx--) {
                if (tryScheduleTile(camTileX + dx, camTileZ + r, camChunkX, camChunkZ, minBuildHeight, false)) {
                    dispatched++;
                }
            }
            for (int dz = r - 1; dz >= -r + 1 && inFlightBuilds.get() < maxInFlight; dz--) {
                if (tryScheduleTile(camTileX - r, camTileZ + dz, camChunkX, camChunkZ, minBuildHeight, false)) {
                    dispatched++;
                }
            }
        }
        return dispatched;
    }

    /**
     * Attempts to schedule a single tile if it is {@code UNLOADED}, {@code DIRTY}, or needs a stride transition.
     *
     * @return {@code true} if a build job was dispatched
     */
    public boolean tryScheduleTile(
            int tileX,
            int tileZ,
            int camChunkX,
            int camChunkZ,
            int minBuildHeight,
            boolean dirtyOnly) {
        if (closed.get() || inFlightBuilds.get() >= activeMaxInFlightBuilds()) {
            return false;
        }
        long invalidationEpoch = epoch.get();
        LodBlockQuality quality = qualitySupplier.get();
        long key = TileArenaCache.packTileKey(tileX, tileZ);
        TileRecord rec = tiles.get(key);
        if (dirtyOnly && (rec == null || rec.state() != TileState.DIRTY)) {
            return false;
        }
        if (rec == null) {
            rec = tiles.computeIfAbsent(key, k -> new TileRecord());
        }
        int nearestDist = VoxelGreedyMesher.nearestChunkChebyshevDistance(camChunkX, camChunkZ, tileX, tileZ);

        boolean shouldDispatch = false;
        int targetStride;
        long jobGeneration;

        synchronized (rec) {
            targetStride = (quality != null ? quality : LodBlockQuality.HIGH).selectStride(nearestDist, rec.stride, screenSpaceScale);
            if ((!dirtyOnly && rec.state == TileState.UNLOADED)
                    || rec.state == TileState.DIRTY
                    || (!dirtyOnly && rec.state == TileState.READY && rec.stride != targetStride)) {
                rec.state = TileState.MESHING;
                // Keep existing rec.stride intact until mesh succeeds so markEmptyReadyIfCurrent preserves coarse startup stride!
                rec.queuedDirty = false;
                jobGeneration = jobCounter.incrementAndGet();
                rec.generation = jobGeneration;
                shouldDispatch = true;
            } else {
                jobGeneration = rec.generation;
            }
        }

        if (shouldDispatch) {
            inFlightBuilds.incrementAndGet();
            dispatchTileBuild(key, tileX, tileZ, targetStride, minBuildHeight, rec, jobGeneration, invalidationEpoch);
            return true;
        }
        return false;
    }

    public void markChunkDirty(int chunkX, int chunkZ) {
        int tileX = Math.floorDiv(chunkX, VoxelGreedyMesher.TILE_CHUNK_SIDE);
        int tileZ = Math.floorDiv(chunkZ, VoxelGreedyMesher.TILE_CHUNK_SIDE);
        markTileDirty(tileX, tileZ);

        // Also mark neighboring tiles dirty when an edge chunk changes so inter-tile seam masks update
        int lx = Math.floorMod(chunkX, VoxelGreedyMesher.TILE_CHUNK_SIDE);
        int lz = Math.floorMod(chunkZ, VoxelGreedyMesher.TILE_CHUNK_SIDE);
        if (lx == 0) {
            markTileDirty(tileX - 1, tileZ);
        } else if (lx == VoxelGreedyMesher.TILE_CHUNK_SIDE - 1) {
            markTileDirty(tileX + 1, tileZ);
        }
        if (lz == 0) {
            markTileDirty(tileX, tileZ - 1);
        } else if (lz == VoxelGreedyMesher.TILE_CHUNK_SIDE - 1) {
            markTileDirty(tileX, tileZ + 1);
        }
    }

    /**
     * Marks a {@code 4x4}-chunk tile (and any active neighbor seam tiles) dirty after a background tile batch completes.
     * Transitions the generated tile itself directly to {@link TileState#DIRTY} even if currently {@code UNLOADED}
     * so newly generated Turbo tiles jump ahead of empty {@code UNLOADED} tiles in {@link #scheduleVisibleTiles}.
     */
    public void markTileBatchDirty(int tileX, int tileZ) {
        long key = TileArenaCache.packTileKey(tileX, tileZ);
        TileRecord rec = tiles.computeIfAbsent(key, k -> new TileRecord());
        boolean enqueued;
        synchronized (rec) {
            rec.state = TileState.DIRTY;
            rec.generation = jobCounter.incrementAndGet();
            enqueued = !rec.queuedDirty;
            rec.queuedDirty = true;
        }
        if (enqueued) {
            dirtyPriorityQueue.add(key);
        }
        markTileDirty(tileX - 1, tileZ);
        markTileDirty(tileX + 1, tileZ);
        markTileDirty(tileX, tileZ - 1);
        markTileDirty(tileX, tileZ + 1);
    }

    public void markTileDirty(int tileX, int tileZ) {
        long key = TileArenaCache.packTileKey(tileX, tileZ);
        TileRecord rec = tiles.get(key);
        if (rec == null) {
            return;
        }
        boolean enqueued = false;
        synchronized (rec) {
            if (rec.state != TileState.UNLOADED) {
                rec.state = TileState.DIRTY;
                rec.generation = jobCounter.incrementAndGet();
                enqueued = !rec.queuedDirty;
                rec.queuedDirty = true;
            }
        }
        if (enqueued) {
            dirtyPriorityQueue.add(key);
        }
    }

    /**
     * Drains freshly dirtied tiles (from Turbo preloader or live chunk captures) directly into worker slots in O(1),
     * and periodically trims very distant non-meshing tile metadata to keep heap memory flat on long flights.
     */
    public void scheduleDirtyQueue(int camChunkX, int camChunkZ, int lodRenderDistanceChunks, int minBuildHeight) {
        int maxInFlight = activeMaxInFlightBuilds();
        if (closed.get() || inFlightBuilds.get() >= maxInFlight) {
            return;
        }
        long invalidationEpoch = epoch.get();
        LodBlockQuality quality = qualitySupplier.get();
        int scans = 0;
        while (!closed.get() && inFlightBuilds.get() < maxInFlight && scans < 128) {
            Long keyObj = dirtyPriorityQueue.poll();
            if (keyObj == null) {
                break;
            }
            scans++;
            long key = keyObj;
            TileRecord rec = tiles.get(key);
            if (rec == null) {
                continue;
            }
            int tx = (int) (key >> 32);
            int tz = (int) key;
            int nearestDist = VoxelGreedyMesher.nearestChunkChebyshevDistance(camChunkX, camChunkZ, tx, tz);
            boolean shouldDispatch = false;
            int targetStride = 0;
            long jobGeneration = 0L;
            synchronized (rec) {
                rec.queuedDirty = false;
                if (nearestDist <= lodRenderDistanceChunks && rec.state == TileState.DIRTY) {
                    targetStride = (quality != null ? quality : LodBlockQuality.HIGH).selectStride(nearestDist, rec.stride, screenSpaceScale);
                    rec.state = TileState.MESHING;
                    jobGeneration = jobCounter.incrementAndGet();
                    rec.generation = jobGeneration;
                    shouldDispatch = true;
                }
            }
            if (shouldDispatch) {
                inFlightBuilds.incrementAndGet();
                dispatchTileBuild(key, tx, tz, targetStride, minBuildHeight, rec, jobGeneration, invalidationEpoch);
            }
        }

        if (tiles.size() > 8192) {
            int keepChunks = lodRenderDistanceChunks + 96;
            tiles.entrySet().removeIf(e -> {
                long k = e.getKey();
                int tx = (int) (k >> 32);
                int tz = (int) k;
                if (VoxelGreedyMesher.nearestChunkChebyshevDistance(camChunkX, camChunkZ, tx, tz) <= keepChunks) {
                    return false;
                }
                TileRecord rec = e.getValue();
                synchronized (rec) {
                    return rec.state != TileState.MESHING;
                }
            });
        }
    }

    /**
     * Resets a VRAM-evicted tile back to {@link TileState#UNLOADED} so it rebuilds cleanly when looked at again.
     */
    public void markTileUnloaded(int tileX, int tileZ) {
        TileRecord rec = tiles.get(TileArenaCache.packTileKey(tileX, tileZ));
        if (rec != null) {
            synchronized (rec) {
                if (rec.state == TileState.READY) {
                    rec.state = TileState.UNLOADED;
                    rec.stride = 0;
                    rec.generation = 0L;
                }
            }
        }
    }

    /**
     * Cancels in-flight tile builds and resets all active tiles to {@code UNLOADED} so re-enabling rendering rebuilds cleanly.
     */
    public void invalidateAllGpuTiles() {
        epoch.incrementAndGet();
        jobCounter.incrementAndGet();
        dirtyPriorityQueue.clear();
        prebuiltUploads.clear();
        drainStaleUploads();
        for (TileRecord rec : tiles.values()) {
            synchronized (rec) {
                if (rec.state != TileState.UNLOADED) {
                    rec.state = TileState.UNLOADED;
                    rec.stride = 0;
                    rec.queuedDirty = false;
                    rec.generation = 0L;
                }
            }
        }
    }

    public void scheduleVisibleTiles(
            int camChunkX,
            int camChunkZ,
            List<TileCoord> visibleTiles,
            int minBuildHeight) {
        if (closed.get() || visibleTiles == null || visibleTiles.isEmpty()
                || inFlightBuilds.get() >= MAX_IN_FLIGHT_BUILDS) {
            return;
        }
        long invalidationEpoch = epoch.get();
        LodBlockQuality quality = qualitySupplier.get();

        // Prioritize DIRTY tiles (freshly generated/updated data) before empty UNLOADED scans, nearest-first in each tier
        List<TileCoord> dirtyCandidates = new ArrayList<>();
        List<TileCoord> otherCandidates = new ArrayList<>();
        for (TileCoord tc : visibleTiles) {
            TileRecord rec = tiles.get(TileArenaCache.packTileKey(tc.tileX(), tc.tileZ()));
            if (rec == null) {
                otherCandidates.add(tc);
            } else {
                TileState st = rec.state();
                if (st == TileState.DIRTY) {
                    dirtyCandidates.add(tc);
                } else if (st == TileState.UNLOADED || st == TileState.READY) {
                    otherCandidates.add(tc);
                }
            }
        }

        Comparator<TileCoord> nearestFirst = Comparator.comparingInt(
                tc -> VoxelGreedyMesher.nearestChunkChebyshevDistance(camChunkX, camChunkZ, tc.tileX(), tc.tileZ()));
        dirtyCandidates.sort(nearestFirst);
        dispatchCandidateBatch(dirtyCandidates, camChunkX, camChunkZ, minBuildHeight, quality, invalidationEpoch);

        if (inFlightBuilds.get() < MAX_IN_FLIGHT_BUILDS && !otherCandidates.isEmpty()) {
            otherCandidates.sort(nearestFirst);
            dispatchCandidateBatch(otherCandidates, camChunkX, camChunkZ, minBuildHeight, quality, invalidationEpoch);
        }
    }

    private void dispatchCandidateBatch(
            List<TileCoord> candidates,
            int camChunkX,
            int camChunkZ,
            int minBuildHeight,
            LodBlockQuality quality,
            long invalidationEpoch) {
        for (TileCoord tc : candidates) {
            if (inFlightBuilds.get() >= MAX_IN_FLIGHT_BUILDS) {
                break;
            }
            long key = TileArenaCache.packTileKey(tc.tileX(), tc.tileZ());
            TileRecord rec = tiles.computeIfAbsent(key, k -> new TileRecord());
            int nearestDist = VoxelGreedyMesher.nearestChunkChebyshevDistance(
                    camChunkX, camChunkZ, tc.tileX(), tc.tileZ());

            boolean shouldDispatch = false;
            int targetStride;
            long jobGeneration;

            synchronized (rec) {
                targetStride = (quality != null ? quality : LodBlockQuality.HIGH).selectStride(nearestDist, rec.stride, screenSpaceScale);
                if (rec.state == TileState.UNLOADED
                        || rec.state == TileState.DIRTY
                        || (rec.state == TileState.READY && rec.stride != targetStride)) {
                    rec.state = TileState.MESHING;
                    rec.queuedDirty = false;
                    jobGeneration = jobCounter.incrementAndGet();
                    rec.generation = jobGeneration;
                    shouldDispatch = true;
                } else {
                    jobGeneration = rec.generation;
                }
            }

            if (shouldDispatch) {
                inFlightBuilds.incrementAndGet();
                dispatchTileBuild(key, tc.tileX(), tc.tileZ(), targetStride, minBuildHeight, rec, jobGeneration, invalidationEpoch);
            }
        }
    }

    public int drainCompletedUploads(int maxPerFrame, UploadConsumer consumer) {
        Objects.requireNonNull(consumer, "consumer");
        return drainCompletedUploadsChecked(maxPerFrame, (tx, tz, stride, vBuf, iBuf, idxCount, opaqueIdxCount) -> {
            consumer.accept(tx, tz, stride, vBuf, iBuf, idxCount, opaqueIdxCount);
            return true;
        });
    }

    public int drainCompletedUploadsChecked(int maxPerFrame, UploadTryConsumer consumer) {
        Objects.requireNonNull(consumer, "consumer");
        return drainCompletedUploadsWithBounds(maxPerFrame,
                (tx, tz, stride, vBuf, iBuf, idxCount, opaqueIdxCount, minY, maxY) ->
                        consumer.tryAccept(tx, tz, stride, vBuf, iBuf, idxCount, opaqueIdxCount));
    }

    public int drainCompletedUploadsWithBounds(int maxPerFrame, BoundedUploadTryConsumer consumer) {
        Objects.requireNonNull(consumer, "consumer");
        return drainCompletedUploadsDirectional(maxPerFrame,
                (tx, tz, stride, vBuf, iBuf, idxCount, opaqueIdxCount, minY, maxY, opaqueDirs, waterDirs) ->
                        consumer.tryAccept(tx, tz, stride, vBuf, iBuf, idxCount, opaqueIdxCount, minY, maxY));
    }

    public int drainCompletedUploadsDirectional(int maxPerFrame, DirectionalUploadTryConsumer consumer) {
        Objects.requireNonNull(consumer, "consumer");
        return drainCompletedUploadsHorizon(maxPerFrame,
                (tx, tz, stride, qBuf, iBuf, idxCount, opaqueIdxCount, minY, maxY, horizonY, opaqueDirs, waterDirs) ->
                        consumer.tryAccept(tx, tz, stride, qBuf, iBuf, idxCount, opaqueIdxCount, minY, maxY, opaqueDirs, waterDirs));
    }

    public int drainCompletedUploadsHorizon(int maxPerFrame, HorizonUploadTryConsumer consumer) {
        Objects.requireNonNull(consumer, "consumer");
        return drainCompletedUploadsCutout(maxPerFrame,
                (tx, tz, stride, qBuf, iBuf, idxCount, opaqueIdxCount, cutoutIdxCount, minY, maxY, horizonY, opaqueDirs, waterDirs) ->
                        consumer.tryAccept(tx, tz, stride, qBuf, iBuf, idxCount, opaqueIdxCount, minY, maxY, horizonY, opaqueDirs, waterDirs));
    }

    public int drainCompletedUploadsCutout(int maxPerFrame, CutoutHorizonUploadTryConsumer consumer) {
        Objects.requireNonNull(consumer, "consumer");
        int limit = Math.max(1, maxPerFrame);
        int uploaded = 0;

        while (uploaded < limit) {
            CompletedUpload upload = completedUploads.poll();
            if (upload == null) {
                break;
            }
            try {
                if (!closed.get() && upload.invalidationEpoch() >= epoch.get()) {
                    boolean accepted = consumer.tryAccept(
                            upload.tileX(),
                            upload.tileZ(),
                            upload.stride(),
                            upload.slot().vertexBuffer(),
                            upload.slot().indexBuffer(),
                            upload.indexCount(),
                            upload.opaqueIndexCount(),
                            upload.cutoutIndexCount(),
                            upload.minWorldY(),
                            upload.maxWorldY(),
                            upload.solidHorizonY(),
                            upload.opaqueDirQuads(),
                            upload.waterDirQuads());
                    if (accepted) {
                        uploaded++;
                    } else {
                        // VRAM budget rejected upload: mark tile dirty so it retries cleanly instead of staying an empty hole
                        markTileDirty(upload.tileX(), upload.tileZ());
                    }
                }
            } finally {
                stagingPool.release(upload.slot());
            }
        }
        return uploaded;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            epoch.incrementAndGet();
            prebuiltUploads.clear();
            prebuiltDirectScratch = null;
            drainStaleUploads();
            tiles.clear();
        }
    }

    /**
     * Final post-worker-termination drain ensuring zero native {@link DirectStagingPool.StagingSlot} leaks on shutdown.
     */
    public void drainPendingUploadsOnShutdown() {
        drainStaleUploads();
    }

    private void dispatchTileBuild(
            long tileKey,
            int tileX,
            int tileZ,
            int stride,
            int minBuildHeight,
            TileRecord rec,
            long jobGeneration,
            long invalidationEpoch) {
        try {
            int baseCx = tileX * VoxelGreedyMesher.TILE_CHUNK_SIDE;
            int baseCz = tileZ * VoxelGreedyMesher.TILE_CHUNK_SIDE;
            int side = VoxelGreedyMesher.TILE_CHUNK_SIDE;
            // 16 interior chunks + 16 immediate border chunks (negZ, posZ, negX, posX) for seam-free culling
            List<CompletableFuture<Optional<VoxelChunkSnapshot>>> futures = new ArrayList<>(side * side + side * 4);
            for (int dz = 0; dz < side; dz++) {
                for (int dx = 0; dx < side; dx++) {
                    futures.add(chunkLoader.loadChunk(baseCx + dx, baseCz + dz));
                }
            }
            for (int dx = 0; dx < side; dx++) {
                futures.add(chunkLoader.loadChunk(baseCx + dx, baseCz - 1));
            }
            for (int dx = 0; dx < side; dx++) {
                futures.add(chunkLoader.loadChunk(baseCx + dx, baseCz + side));
            }
            for (int dz = 0; dz < side; dz++) {
                futures.add(chunkLoader.loadChunk(baseCx - 1, baseCz + dz));
            }
            for (int dz = 0; dz < side; dz++) {
                futures.add(chunkLoader.loadChunk(baseCx + side, baseCz + dz));
            }

            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                    .whenCompleteAsync((ignored, err) -> {
                        try {
                            if (err != null) {
                                resetDirtyIfCurrent(tileKey, rec, jobGeneration);
                                return;
                            }
                            if (closed.get() || invalidationEpoch < epoch.get() || isStale(rec, jobGeneration)) {
                                return;
                            }
                            buildTileFromFutures(tileKey, tileX, tileZ, stride, minBuildHeight, rec, jobGeneration, invalidationEpoch, futures);
                        } catch (Throwable t) {
                            resetDirtyIfCurrent(tileKey, rec, jobGeneration);
                        } finally {
                            inFlightBuilds.decrementAndGet();
                        }
                    }, workerPool);
        } catch (Throwable t) {
            resetDirtyIfCurrent(tileKey, rec, jobGeneration);
            inFlightBuilds.decrementAndGet();
        }
    }

    private void buildTileFromFutures(
            long tileKey,
            int tileX,
            int tileZ,
            int stride,
            int minBuildHeight,
            TileRecord rec,
            long jobGeneration,
            long invalidationEpoch,
            List<CompletableFuture<Optional<VoxelChunkSnapshot>>> futures) {
        int side = VoxelGreedyMesher.TILE_CHUNK_SIDE;
        int interiorCount = side * side;
        VoxelChunkSnapshot[] chunks = new VoxelChunkSnapshot[interiorCount];
        boolean hasAnyData = false;
        for (int i = 0; i < interiorCount; i++) {
            Optional<VoxelChunkSnapshot> opt = futures.get(i).join();
            if (opt.isPresent()) {
                chunks[i] = opt.get();
                hasAnyData = true;
            }
        }
        if (!hasAnyData) {
            markEmptyReadyIfCurrent(rec, jobGeneration);
            return;
        }

        VoxelChunkSnapshot[] negZChunks = sliceChunks(futures, interiorCount, side);
        VoxelChunkSnapshot[] posZChunks = sliceChunks(futures, interiorCount + side, side);
        VoxelChunkSnapshot[] negXChunks = sliceChunks(futures, interiorCount + side * 2, side);
        VoxelChunkSnapshot[] posXChunks = sliceChunks(futures, interiorCount + side * 3, side);

        CanonicalPalette mergedBlocks = CanonicalPalette.forBlocks("minecraft:air");
        CanonicalPalette mergedBiomes = CanonicalPalette.forBiomes("minecraft:plains");
        VoxelMipDownsampler.VolumeWithWaterDrops coarse =
                VoxelGreedyMesher.buildCoarseTileVolume(chunks, mergedBlocks, mergedBiomes, stride);
        if (coarse == null) {
            markEmptyReadyIfCurrent(rec, jobGeneration);
            return;
        }

        Optional<DirectStagingPool.StagingSlot> slotOpt = stagingPool.tryAcquire();
        if (slotOpt.isEmpty()) {
            resetDirtyIfCurrent(tileKey, rec, jobGeneration);
            return;
        }

        DirectStagingPool.StagingSlot slot = slotOpt.get();
        boolean handoffOwnedByQueue = false;
        try {
            int effectiveStride = stride;
            VoxelMipDownsampler.VoxelVolume currentGrid = coarse.volume();
            byte[] currentDrops = coarse.waterTopDrops();
            // Skip writing per-tile index buffer on worker threads when using shared static Quad IBO (tiny stub buffer)
            ByteBuffer indexTarget = (slot.indexBuffer().capacity() >= 64 * 1024) ? slot.indexBuffer() : null;
            // Distant tiles guaranteed outside vanilla chunk-masking radius can merge quads across all 16 chunks & Y sections (3x-16x fewer tris)
            LodBlockQuality quality = qualitySupplier.get();
            int maskedRd = Math.max(0, maskedRdSupplier.getAsInt());
            boolean crossChunkMerge = (stride >= 8)
                    || (stride == 4 && quality != null && (maskedRd + 4) < quality.stride4MinDistanceChunks());

            VoxelGreedyMesher.TileBorderMasks borderMasks = VoxelGreedyMesher.buildBorderMasks(
                    negZChunks, posZChunks, negXChunks, posXChunks,
                    currentGrid.minWorldY(), currentGrid.sizeY(), effectiveStride);
            VoxelGreedyMesher.MeshResult res = VoxelGreedyMesher.buildTileMeshFromGrid(
                    currentGrid, currentDrops, mergedBlocks, mergedBiomes, colorResolver,
                    minBuildHeight, borderMasks, crossChunkMerge, slot.vertexBuffer(), indexTarget);

            while (res.overflowed() && effectiveStride < 16) {
                effectiveStride <<= 1;
                VoxelMipDownsampler.VolumeWithWaterDrops next =
                        VoxelMipDownsampler.downsampleStepWithWaterDrops(currentGrid, currentDrops);
                currentGrid = next.volume();
                currentDrops = next.waterTopDrops();
                slot.resetForWrite();
                borderMasks = VoxelGreedyMesher.buildBorderMasks(
                        negZChunks, posZChunks, negXChunks, posXChunks,
                        currentGrid.minWorldY(), currentGrid.sizeY(), effectiveStride);
                res = VoxelGreedyMesher.buildTileMeshFromGrid(
                        currentGrid, currentDrops, mergedBlocks, mergedBiomes, colorResolver,
                        minBuildHeight, borderMasks, crossChunkMerge, slot.vertexBuffer(), indexTarget);
            }

            if (res.overflowed() || res.indexCount() == 0 || invalidationEpoch < epoch.get()
                    || isStale(rec, jobGeneration) || closed.get()) {
                if (res.indexCount() == 0 && !res.overflowed()) {
                    markReadyIfCurrent(rec, jobGeneration, effectiveStride);
                } else if (res.overflowed() && effectiveStride >= 16) {
                    // Pathological tile still overflows even at coarsest stride 16: avoid infinite re-queue spin loop
                    markReadyIfCurrent(rec, jobGeneration, effectiveStride);
                } else {
                    resetDirtyIfCurrent(tileKey, rec, jobGeneration);
                }
                return;
            }

            slot.vertexBuffer().flip();
            slot.indexBuffer().flip();
            completedUploads.add(new CompletedUpload(
                    tileX, tileZ, effectiveStride, invalidationEpoch, slot,
                    res.indexCount(), res.opaqueIndexCount(), res.cutoutIndexCount(),
                    res.minWorldY(), res.maxWorldY(),
                    res.solidHorizonY(), res.opaqueDirQuads(), res.waterDirQuads()));
            handoffOwnedByQueue = true;
            // Re-check AFTER enqueue to close TOCTOU window where close()/invalidateAllGpuTiles() raced with add()
            if (closed.get() || invalidationEpoch < epoch.get()) {
                drainStaleUploads();
                return;
            }
            markReadyIfCurrent(rec, jobGeneration, effectiveStride);
        } finally {
            if (!handoffOwnedByQueue) {
                stagingPool.release(slot);
            }
        }
    }

    private static VoxelChunkSnapshot[] sliceChunks(
            List<CompletableFuture<Optional<VoxelChunkSnapshot>>> futures, int offset, int count) {
        VoxelChunkSnapshot[] out = new VoxelChunkSnapshot[count];
        for (int i = 0; i < count; i++) {
            out[i] = futures.get(offset + i).join().orElse(null);
        }
        return out;
    }

    private boolean isStale(TileRecord rec, long jobGeneration) {
        synchronized (rec) {
            return rec.state != TileState.MESHING || rec.generation != jobGeneration;
        }
    }

    private void markReadyIfCurrent(TileRecord rec, long jobGeneration, int finalStride) {
        synchronized (rec) {
            if (rec.state == TileState.MESHING && rec.generation == jobGeneration) {
                rec.stride = finalStride;
                rec.state = TileState.READY;
            }
        }
    }

    private void markEmptyReadyIfCurrent(TileRecord rec, long jobGeneration) {
        synchronized (rec) {
            if (rec.state == TileState.MESHING && rec.generation == jobGeneration) {
                // Preserve existing rec.stride (e.g. startup coarse mesh) so tile upgrades immediately once chunks arrive!
                rec.state = TileState.READY;
            }
        }
    }

    private void resetDirtyIfCurrent(long tileKey, TileRecord rec, long jobGeneration) {
        boolean enqueue = false;
        synchronized (rec) {
            if (rec.state == TileState.MESHING && rec.generation == jobGeneration) {
                rec.state = TileState.DIRTY;
                if (!rec.queuedDirty) {
                    rec.queuedDirty = true;
                    enqueue = true;
                }
            }
        }
        if (enqueue && !closed.get()) {
            dirtyPriorityQueue.add(tileKey);
        }
    }

    private void drainStaleUploads() {
        CompletedUpload item;
        while ((item = completedUploads.poll()) != null) {
            stagingPool.release(item.slot());
        }
    }
}
