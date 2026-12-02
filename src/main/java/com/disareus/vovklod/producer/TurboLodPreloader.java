package com.disareus.vovklod.producer;

import com.disareus.vovklod.core.mesh.VoxelGreedyMesher;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.platform.TurboPreloadMode;
import com.disareus.vovklod.storage.LodRegionStore;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.RandomState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Turbo Distant Horizons-style background LOD pregenerator.
 *
 * <p>All active modes ({@code TURBO}, {@code HYBRID}, {@code FEATURES}) run the ultra-fast off-server
 * {@link NoiseColumnLodGenerator} first pass so the entire horizon renders within seconds.
 * {@code HYBRID} and {@code FEATURES} additionally upgrade chunks with full MSPT-guarded
 * {@code ChunkStatus.FEATURES} server generation (trees, villages, structures) progressively in the background.
 */
public final class TurboLodPreloader implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("VovKLod");
    private static final int MAX_CACHE_SCANS_PER_TICK = 128;
    private static final int MAX_TILE_SCANS_PER_TICK = 64;
    private static final int RECENTER_THRESHOLD_CHUNKS = 4;
    private static final int RECENTER_THRESHOLD_TILES = 2;
    private static final int NEAR_TURBO_ANCHOR8_RADIUS_CHUNKS = 36;
    private static final int MID_TURBO_ANCHOR8_FILL2_RADIUS_CHUNKS = 56;
    private static final int MID_TURBO_FILL2_RADIUS_CHUNKS = 72;
    private static final int FAR_TURBO_ANCHOR16_RADIUS_CHUNKS = 128;
    private static final int HYBRID_FEATURE_RADIUS_CHUNKS = 48;

    private final LodRegionStore regionStore;
    private final LiveChunkSnapshotExtractor extractor;
    private final Consumer<VoxelChunkSnapshot> onChunkReady;
    private final BiConsumer<Integer, Integer> onTileBatchReady;
    private final ExecutorService turboPool;

    private final LongOpenHashSet attemptedChunks = new LongOpenHashSet();
    private final LongOpenHashSet attemptedTiles = new LongOpenHashSet();

    private final AtomicInteger serverInFlight = new AtomicInteger();
    private final AtomicInteger turboInFlight = new AtomicInteger();
    private final AtomicLong generatedCount = new AtomicLong();
    private final AtomicLong completedTileBatches = new AtomicLong();
    private final AtomicLong resetEpoch = new AtomicLong(1L);
    private final AtomicBoolean loggedTurboError = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    // Server FEATURES spiral state
    private int anchorCx = Integer.MIN_VALUE;
    private int anchorCz = Integer.MIN_VALUE;
    private int cachedMinR = -1;
    private int cachedMaxR = -1;
    private long[] spiralOffsets = new long[0];
    private int spiralCursor;

    // Fast tile-batch spiral state
    private int anchorTileX = Integer.MIN_VALUE;
    private int anchorTileZ = Integer.MIN_VALUE;
    private int cachedMinTileR = -1;
    private int cachedMaxTileR = -1;
    private long[] tileSpiralOffsets = new long[0];
    private int tileSpiralCursor;

    private volatile boolean pausedByMspt;

    public TurboLodPreloader(
            LodRegionStore regionStore,
            LiveChunkSnapshotExtractor extractor,
            Consumer<VoxelChunkSnapshot> onChunkReady,
            BiConsumer<Integer, Integer> onTileBatchReady) {
        this.regionStore = Objects.requireNonNull(regionStore, "regionStore");
        this.extractor = Objects.requireNonNull(extractor, "extractor");
        this.onChunkReady = Objects.requireNonNull(onChunkReady, "onChunkReady");
        this.onTileBatchReady = Objects.requireNonNull(onTileBatchReady, "onTileBatchReady");

        int turboThreads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 3));
        AtomicInteger idx = new AtomicInteger(1);
        this.turboPool = Executors.newFixedThreadPool(turboThreads, r -> {
            Thread t = new Thread(r, "vovklod-turbo-" + idx.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
    }

    /**
     * Builds deterministic nearest-first Chebyshev ring offsets inside circular radius {@code maxRadius}.
     */
    public static long[] buildSpiralOffsets(int minRadius, int maxRadius) {
        if (maxRadius < 0 || minRadius > maxRadius) {
            return new long[0];
        }
        int startR = Math.max(0, minRadius);
        long maxR2 = (long) maxRadius * maxRadius;
        LongArrayList list = new LongArrayList(Math.max(16, (maxRadius * maxRadius * 3) / 4));

        for (int r = startR; r <= maxRadius; r++) {
            appendChebyshevRing(list, r, maxR2);
        }
        return list.toLongArray();
    }

    /**
     * Builds deterministic nearest-first {@code 4x4}-chunk tile ring offsets inside circular radius {@code maxTileRadius}.
     */
    public static long[] buildTileSpiralOffsets(int minTileRadius, int maxTileRadius) {
        return buildSpiralOffsets(minTileRadius, maxTileRadius);
    }

    /**
     * Prioritizes immediately visible rings right outside vanilla render distance, then backfills the player's
     * inner corridor ({@code 0..minVisibleR - 1}) so fast Elytra flights never leave uncaptured holes behind the route,
     * then expands outward to {@code maxTileRadius}.
     */
    public static long[] buildFlightSafeTileSpiral(int minVisibleR, int maxTileRadius) {
        if (maxTileRadius < 0) {
            return new long[0];
        }
        int clampedMin = Math.max(0, Math.min(minVisibleR, maxTileRadius));
        if (clampedMin == 0) {
            return buildSpiralOffsets(0, maxTileRadius);
        }
        long maxR2 = (long) maxTileRadius * maxTileRadius;
        LongArrayList list = new LongArrayList(Math.max(16, (maxTileRadius * maxTileRadius * 3) / 4));
        int immediateEnd = Math.min(maxTileRadius, clampedMin + 1);
        for (int r = clampedMin; r <= immediateEnd; r++) {
            appendChebyshevRing(list, r, maxR2);
        }
        for (int r = 0; r < clampedMin; r++) {
            appendChebyshevRing(list, r, maxR2);
        }
        for (int r = immediateEnd + 1; r <= maxTileRadius; r++) {
            appendChebyshevRing(list, r, maxR2);
        }
        return list.toLongArray();
    }

    private static void appendChebyshevRing(LongArrayList list, int r, long maxR2) {
        if (r == 0) {
            list.add(ChunkPos.asLong(0, 0));
            return;
        }
        for (int dx = -r; dx <= r; dx++) {
            if ((long) dx * dx + (long) r * r <= maxR2) {
                list.add(ChunkPos.asLong(dx, -r));
            }
        }
        for (int dz = -r + 1; dz <= r; dz++) {
            if ((long) r * r + (long) dz * dz <= maxR2) {
                list.add(ChunkPos.asLong(r, dz));
            }
        }
        for (int dx = r - 1; dx >= -r; dx--) {
            if ((long) dx * dx + (long) r * r <= maxR2) {
                list.add(ChunkPos.asLong(dx, r));
            }
        }
        for (int dz = r - 1; dz >= -r + 1; dz--) {
            if ((long) r * r + (long) dz * dz <= maxR2) {
                list.add(ChunkPos.asLong(-r, dz));
            }
        }
    }

    public void tick(
            IntegratedServer server,
            int camCx,
            int camCz,
            int vanillaRd,
            int lodRd,
            TurboPreloadMode mode,
            int maxRadiusCfg,
            int concurrency,
            int maxMspt) {
        if (closed.get() || mode == null || mode == TurboPreloadMode.OFF || server == null || !server.isRunning()) {
            return;
        }
        ServerLevel overworld = server.overworld();
        if (overworld == null) {
            return;
        }

        // All active modes run instant off-server noise/biome tile synthesis first so horizons appear in seconds
        tickFastNoiseTiles(overworld, camCx, camCz, vanillaRd, lodRd, maxRadiusCfg, concurrency);

        if (mode == TurboPreloadMode.HYBRID) {
            int hybridMaxR = Math.min(Math.min(lodRd, maxRadiusCfg), HYBRID_FEATURE_RADIUS_CHUNKS);
            int hybridJobs = Math.max(1, Math.min(4, concurrency / 2));
            tickServerFeaturesSpiral(server, overworld, camCx, camCz, vanillaRd, hybridMaxR, hybridJobs, maxMspt);
        } else if (mode == TurboPreloadMode.FEATURES) {
            int fullMaxR = Math.min(lodRd, maxRadiusCfg);
            int featureJobs = Math.max(1, Math.min(8, concurrency));
            tickServerFeaturesSpiral(server, overworld, camCx, camCz, vanillaRd, fullMaxR, featureJobs, maxMspt);
        }
    }

    private void tickFastNoiseTiles(
            ServerLevel overworld,
            int camCx,
            int camCz,
            int vanillaRd,
            int lodRd,
            int maxRadiusCfg,
            int concurrency) {
        int side = VoxelGreedyMesher.TILE_CHUNK_SIDE;
        int camTileX = Math.floorDiv(camCx, side);
        int camTileZ = Math.floorDiv(camCz, side);
        int effectiveChunkRadius = Math.min(lodRd, maxRadiusCfg);
        // Start right at the visible edge outside vanilla Sodium render distance (inner chunks are captured live)
        int minTileR = Math.max(0, Math.floorDiv(Math.max(0, vanillaRd - 2), side));
        int maxTileR = Math.max(minTileR, Math.floorDiv(effectiveChunkRadius + side - 1, side));

        boolean shifted = anchorTileX == Integer.MIN_VALUE
                || Math.max(Math.abs(camTileX - anchorTileX), Math.abs(camTileZ - anchorTileZ)) >= RECENTER_THRESHOLD_TILES;
        if (shifted || cachedMinTileR != minTileR || cachedMaxTileR != maxTileR) {
            anchorTileX = camTileX;
            anchorTileZ = camTileZ;
            cachedMinTileR = minTileR;
            cachedMaxTileR = maxTileR;
            tileSpiralOffsets = buildFlightSafeTileSpiral(minTileR, maxTileR);
            tileSpiralCursor = 0;
            synchronized (this) {
                if (attemptedTiles.size() > 16384) {
                    int keepTileR = maxTileR + 24;
                    attemptedTiles.removeIf(k -> Math.max(
                            Math.abs(ChunkPos.getX(k) - camTileX), Math.abs(ChunkPos.getZ(k) - camTileZ)) > keepTileR);
                }
            }
        }

        ServerChunkCache chunkSource = overworld.getChunkSource();
        ChunkGenerator generator = chunkSource.getGenerator();
        RandomState randomState = chunkSource.randomState();
        long epochNow = resetEpoch.get();
        int maxBatchesInFlight = Math.max(2, Math.min(8, concurrency));
        int scans = 0;

        // Zero disk/lock I/O on client tick thread: cache presence checks run inside background turboPool
        while (!closed.get()
                && turboInFlight.get() < maxBatchesInFlight
                && tileSpiralCursor < tileSpiralOffsets.length
                && scans < MAX_TILE_SCANS_PER_TICK) {
            long off = tileSpiralOffsets[tileSpiralCursor++];
            int tx = anchorTileX + ChunkPos.getX(off);
            int tz = anchorTileZ + ChunkPos.getZ(off);
            long tileKey = ChunkPos.asLong(tx, tz);
            scans++;

            synchronized (this) {
                if (attemptedTiles.contains(tileKey)) {
                    continue;
                }
                attemptedTiles.add(tileKey);
            }

            int tileDistChunks = VoxelGreedyMesher.nearestChunkChebyshevDistance(camCx, camCz, tx, tz);
            int anchorStep;
            int fillStep;
            if (tileDistChunks <= NEAR_TURBO_ANCHOR8_RADIUS_CHUNKS) {
                anchorStep = 8;
                fillStep = 1;
            } else if (tileDistChunks <= MID_TURBO_ANCHOR8_FILL2_RADIUS_CHUNKS) {
                // High-fidelity 9x9 anchor grid with 2x2 fill preserves sharp mountain ridges & river valleys!
                anchorStep = 8;
                fillStep = 2;
            } else if (tileDistChunks <= MID_TURBO_FILL2_RADIUS_CHUNKS) {
                anchorStep = 16;
                fillStep = 2;
            } else if (tileDistChunks <= FAR_TURBO_ANCHOR16_RADIUS_CHUNKS) {
                anchorStep = 16;
                fillStep = 4;
            } else {
                // 3x3 = 9 anchors per 4x4 tile for 3x faster far-horizon synthesis across 128..512 chunks
                anchorStep = 32;
                fillStep = 8;
            }

            turboInFlight.incrementAndGet();
            turboPool.execute(() -> runFastTileBatch(
                    overworld, generator, randomState, tx, tz, anchorStep, fillStep, epochNow));
        }
    }

    private void runFastTileBatch(
            ServerLevel overworld,
            ChunkGenerator generator,
            RandomState randomState,
            int tx,
            int tz,
            int anchorStep,
            int fillStep,
            long jobEpoch) {
        try {
            if (closed.get() || jobEpoch != resetEpoch.get()) {
                return;
            }
            int side = VoxelGreedyMesher.TILE_CHUNK_SIDE;
            int baseCx = tx * side;
            int baseCz = tz * side;
            boolean[] missingMask = new boolean[side * side];
            int missingCount = 0;

            for (int dz = 0; dz < side; dz++) {
                int cz = baseCz + dz;
                for (int dx = 0; dx < side; dx++) {
                    if (closed.get() || jobEpoch != resetEpoch.get()) {
                        return;
                    }
                    int cx = baseCx + dx;
                    if (!regionStore.hasChunk(cx, cz)) {
                        missingMask[dz * side + dx] = true;
                        missingCount++;
                    }
                }
            }
            if (missingCount == 0) {
                return;
            }

            long startNs = System.nanoTime();
            VoxelChunkSnapshot[] snaps = NoiseColumnLodGenerator.generateTileFast(
                    generator, randomState, overworld, tx, tz, anchorStep, fillStep, missingMask);
            if (closed.get() || jobEpoch != resetEpoch.get()) {
                return;
            }

            int builtAny = 0;
            for (VoxelChunkSnapshot snap : snaps) {
                if (snap == null) {
                    continue;
                }
                regionStore.putDirtyChunk(snap);
                generatedCount.incrementAndGet();
                builtAny++;
            }

            if (builtAny > 0 && !closed.get() && jobEpoch == resetEpoch.get()) {
                onTileBatchReady.accept(tx, tz);
                long batchNum = completedTileBatches.incrementAndGet();
                if (batchNum == 1L || batchNum == 50L) {
                    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                    LOGGER.info(
                            "VovKLod Turbo: tile batch #{} ({},{}) built {} chunks in {} ms (anchorStep={}, fillStep={}, directDensity={}, totalChunks={})",
                            batchNum, tx, tz, builtAny, elapsedMs, anchorStep, fillStep,
                            NoiseColumnLodGenerator.supportsDirectDensity(generator, randomState),
                            generatedCount.get());
                }
            }
        } catch (Throwable t) {
            if (loggedTurboError.compareAndSet(false, true)) {
                LOGGER.warn("TurboLodPreloader noise tile ({},{}) failed: {}", tx, tz, t.toString(), t);
            }
        } finally {
            turboInFlight.decrementAndGet();
        }
    }

    private void tickServerFeaturesSpiral(
            IntegratedServer server,
            ServerLevel overworld,
            int camCx,
            int camCz,
            int vanillaRd,
            int maxR,
            int maxServerJobs,
            int maxMspt) {
        if (server.getCurrentSmoothedTickTime() > (float) maxMspt) {
            pausedByMspt = true;
            return;
        }
        pausedByMspt = false;

        int minR = Math.max(2, vanillaRd - 1);
        if (maxR < minR) {
            return;
        }

        boolean shifted = anchorCx == Integer.MIN_VALUE
                || Math.max(Math.abs(camCx - anchorCx), Math.abs(camCz - anchorCz)) >= RECENTER_THRESHOLD_CHUNKS;
        if (shifted || cachedMinR != minR || cachedMaxR != maxR) {
            anchorCx = camCx;
            anchorCz = camCz;
            cachedMinR = minR;
            cachedMaxR = maxR;
            spiralOffsets = buildSpiralOffsets(minR, maxR);
            spiralCursor = 0;
            synchronized (this) {
                if (attemptedChunks.size() > 32768) {
                    int keepR = maxR + 48;
                    attemptedChunks.removeIf(k -> Math.max(
                            Math.abs(ChunkPos.getX(k) - camCx), Math.abs(ChunkPos.getZ(k) - camCz)) > keepR);
                }
            }
        }

        int scans = 0;
        while (!closed.get()
                && serverInFlight.get() < maxServerJobs
                && spiralCursor < spiralOffsets.length
                && scans < MAX_CACHE_SCANS_PER_TICK) {
            long off = spiralOffsets[spiralCursor++];
            int cx = anchorCx + ChunkPos.getX(off);
            int cz = anchorCz + ChunkPos.getZ(off);
            long chunkKey = ChunkPos.asLong(cx, cz);
            scans++;

            synchronized (this) {
                if (attemptedChunks.contains(chunkKey)) {
                    continue;
                }
                attemptedChunks.add(chunkKey);
            }

            serverInFlight.incrementAndGet();
            dispatchServerChunkGen(server, overworld, cx, cz, ChunkStatus.FEATURES);
        }
    }

    private void dispatchServerChunkGen(
            IntegratedServer server, ServerLevel overworld, int cx, int cz, ChunkStatus targetStatus) {
        server.execute(() -> {
            if (closed.get() || !server.isRunning()) {
                serverInFlight.decrementAndGet();
                return;
            }
            CompletableFuture<ChunkResult<ChunkAccess>> future =
                    overworld.getChunkSource().getChunkFuture(cx, cz, targetStatus, true);
            future.whenComplete((result, err) -> {
                if (err != null || result == null || closed.get()) {
                    serverInFlight.decrementAndGet();
                    return;
                }
                ChunkAccess chunk = result.orElse(null);
                if (chunk == null) {
                    serverInFlight.decrementAndGet();
                    return;
                }
                server.execute(() -> {
                    try {
                        if (!closed.get() && server.isRunning()) {
                            extractor.extractFromServerChunkAsync(chunk, snap -> {
                                if (!closed.get()) {
                                    generatedCount.incrementAndGet();
                                    onChunkReady.accept(snap);
                                }
                            });
                        }
                    } finally {
                        serverInFlight.decrementAndGet();
                    }
                });
            });
        });
    }

    public synchronized void reset() {
        resetEpoch.incrementAndGet();
        completedTileBatches.set(0L);
        attemptedChunks.clear();
        attemptedTiles.clear();
        anchorCx = Integer.MIN_VALUE;
        anchorCz = Integer.MIN_VALUE;
        anchorTileX = Integer.MIN_VALUE;
        anchorTileZ = Integer.MIN_VALUE;
        cachedMinR = -1;
        cachedMaxR = -1;
        cachedMinTileR = -1;
        cachedMaxTileR = -1;
        spiralCursor = 0;
        tileSpiralCursor = 0;
    }

    public long generatedCount() {
        return generatedCount.get();
    }

    public int inFlightCount() {
        return Math.max(0, turboInFlight.get() + serverInFlight.get());
    }

    public boolean isPausedByMspt() {
        return pausedByMspt;
    }

    @Override
    public void close() {
        closed.set(true);
        resetEpoch.incrementAndGet();
        turboPool.shutdownNow();
        synchronized (this) {
            attemptedChunks.clear();
            attemptedTiles.clear();
        }
    }
}
