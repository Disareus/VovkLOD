package com.disareus.vovklod.producer;

import com.disareus.vovklod.core.mesh.VoxelGreedyMesher;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.platform.TurboPreloadMode;
import com.disareus.vovklod.storage.LodRegionStore;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Multi-tier background LOD pregenerator ({@code OFF / LOW / MEDIUM / HIGH / EXTREME}).
 *
 * <p>All active presets run the off-server {@link NoiseColumnLodGenerator} + {@link RealSurfaceRuleEvaluator} pass
 * for fast authentic-block horizons. {@code MEDIUM}, {@code HIGH}, and {@code EXTREME} additionally upgrade nearby
 * to full-radius chunks with MSPT-guarded {@code ChunkStatus.FEATURES} generation (real trees, villages, structures).
 */
public final class TurboLodPreloader implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("VovKLod");
    private static final int MAX_CACHE_SCANS_PER_TICK = 128;
    private static final int MAX_TILE_SCANS_PER_TICK = 128;
    private static final int RECENTER_THRESHOLD_CHUNKS = 4;
    private static final int STRUCTURE_HUNT_RECENTER_CHUNKS = 16;
    private static final int RECENTER_THRESHOLD_TILES = 2;
    private static final int STRUCTURE_HUNTER_MAX_RADIUS_CHUNKS = 192;
    private static final int MAX_PRIORITY_STRUCTURE_QUEUE = 8192;
    private static final int SERVER_SPIKE_COOLDOWN_TICKS = 20;
    private static final int TURBO_SPIKE_COOLDOWN_TICKS = 6;
    private static final int SERVER_PENDING_TASK_SOFT_LIMIT = 6;
    private static final int SERVER_PENDING_TASK_HARD_LIMIT = 12;

    /**
     * Real-time integrated-server health snapshot combining smoothed MSPT, recent tick-window mean/peak,
     * and queued {@code server.execute(...)} scheduled tasks so TPS spikes throttle within 1 tick.
     */
    public record ServerHealth(
            float smoothedMspt,
            float recentMeanMs,
            float recentPeakMs,
            int pendingTasks,
            boolean overloaded,
            boolean moderateLoad) {
        public float effectiveMspt() {
            return Math.max(smoothedMspt, recentMeanMs);
        }
    }

    private final LodRegionStore regionStore;
    private final LiveChunkSnapshotExtractor extractor;
    private final Consumer<VoxelChunkSnapshot> onChunkReady;
    private final BiConsumer<Integer, Integer> onTileBatchReady;
    private final ExecutorService turboPool;

    private static final int MAX_ATTEMPTED_TILES = 16384;
    private static final int MAX_ATTEMPTED_CHUNKS = 32768;

    private final LongLinkedOpenHashSet attemptedChunks = new LongLinkedOpenHashSet(4096);
    private final LongLinkedOpenHashSet attemptedTiles = new LongLinkedOpenHashSet(2048);
    private final ConcurrentLinkedQueue<Long> priorityStructureChunks = new ConcurrentLinkedQueue<>();
    private final ConcurrentHashMap<Long, NoiseColumnLodGenerator.AnchorSample> sharedAnchors = new ConcurrentHashMap<>(4096);

    private final AtomicInteger serverInFlight = new AtomicInteger();
    private final AtomicInteger turboInFlight = new AtomicInteger();
    private final AtomicLong generatedCount = new AtomicLong();
    private final AtomicLong completedTileBatches = new AtomicLong();
    private final AtomicLong resetEpoch = new AtomicLong(1L);
    private final AtomicLong structureHuntEpoch = new AtomicLong(1L);
    private final AtomicBoolean huntInFlight = new AtomicBoolean(false);
    private final AtomicBoolean loggedTurboError = new AtomicBoolean(false);
    private final AtomicBoolean loggedHuntError = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    // Server FEATURES spiral state
    private int anchorCx = Integer.MIN_VALUE;
    private int anchorCz = Integer.MIN_VALUE;
    private int cachedMinR = -1;
    private int cachedMaxR = -1;
    private long[] spiralOffsets = new long[0];
    private int spiralCursor;
    private int cachedHuntMinR = -1;
    private int cachedHuntMaxR = -1;
    private long[] cachedHuntSpiral = new long[0];
    private int huntAnchorCx = Integer.MIN_VALUE;
    private int huntAnchorCz = Integer.MIN_VALUE;
    private volatile boolean huntDispatchedForAnchor;

    // Fast tile-batch spiral state
    private int anchorTileX = Integer.MIN_VALUE;
    private int anchorTileZ = Integer.MIN_VALUE;
    private int cachedMinTileR = -1;
    private int cachedMaxTileR = -1;
    private long[] tileSpiralOffsets = new long[0];
    private int tileSpiralCursor;
    private int serverSpikeCooldownTicks;
    private int turboCooldownTicks;
    private int ticksSinceServerDispatch;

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

        // Leave >= 4 hardware threads dedicated to Minecraft Server, Client Render, and Sodium to guarantee 20 TPS!
        int spareCores = Math.max(2, Runtime.getRuntime().availableProcessors() - 4);
        int turboThreads = Math.max(2, Math.min(6, (spareCores + 1) / 2));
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

    /**
     * Evaluates instantaneous and recent-window integrated-server health from raw tick timings and pending tasks.
     */
    public static ServerHealth evaluateServerHealth(
            float smoothedMspt, long[] tickTimesNanos, int tickCount, int pendingTasks, int maxMspt) {
        float hardLimit = Math.max(15.0f, (float) maxMspt);
        float recentPeakMs = smoothedMspt;
        float recentMeanMs = smoothedMspt;

        if (tickTimesNanos != null && tickTimesNanos.length > 0 && tickCount > 0) {
            int len = tickTimesNanos.length;
            int window = Math.min(10, Math.min(len, tickCount));
            float sum5 = 0.0f;
            int count5 = 0;
            float maxMs = 0.0f;
            for (int i = 0; i < window; i++) {
                int idx = Math.floorMod(tickCount - 1 - i, len);
                long ns = tickTimesNanos[idx];
                if (ns > 0L) {
                    float ms = ns / 1_000_000.0f;
                    if (ms > maxMs) {
                        maxMs = ms;
                    }
                    if (i < 5) {
                        sum5 += ms;
                        count5++;
                    }
                }
            }
            if (maxMs > 0.0f) {
                recentPeakMs = maxMs;
            }
            if (count5 > 0) {
                recentMeanMs = sum5 / count5;
            }
        }

        float effectiveMspt = Math.max(smoothedMspt, recentMeanMs);
        float spikePeakLimit = Math.max(42.0f, hardLimit * 1.15f);
        boolean overloaded = effectiveMspt >= hardLimit
                || recentPeakMs >= spikePeakLimit
                || pendingTasks > SERVER_PENDING_TASK_HARD_LIMIT;
        boolean moderateLoad = !overloaded
                && (effectiveMspt >= hardLimit * 0.60f
                        || recentPeakMs >= Math.max(30.0f, hardLimit * 0.85f)
                        || pendingTasks > 0);
        return new ServerHealth(smoothedMspt, recentMeanMs, recentPeakMs, pendingTasks, overloaded, moderateLoad);
    }

    private static ServerHealth measureServerHealth(IntegratedServer server, int maxMspt) {
        return evaluateServerHealth(
                server.getCurrentSmoothedTickTime(),
                server.getTickTimesNanos(),
                server.getTickCount(),
                server.getPendingTasksCount(),
                maxMspt);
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
        tick(server, Level.OVERWORLD, camCx, camCz, vanillaRd, lodRd, mode, maxRadiusCfg, concurrency, maxMspt);
    }

    public void tick(
            IntegratedServer server,
            ResourceKey<Level> dimension,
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
        ResourceKey<Level> targetDim = (dimension != null) ? dimension : Level.OVERWORLD;
        ServerLevel targetLevel = server.getLevel(targetDim);
        if (targetLevel == null) {
            return;
        }

        ServerHealth health = measureServerHealth(server, maxMspt);
        if (health.overloaded()) {
            serverSpikeCooldownTicks = Math.max(serverSpikeCooldownTicks, SERVER_SPIKE_COOLDOWN_TICKS);
            turboCooldownTicks = Math.max(turboCooldownTicks, TURBO_SPIKE_COOLDOWN_TICKS);
        } else {
            if (serverSpikeCooldownTicks > 0) {
                serverSpikeCooldownTicks--;
            }
            if (turboCooldownTicks > 0) {
                turboCooldownTicks--;
            }
        }
        ticksSinceServerDispatch++;

        // Overworld-tuned fast heightmap/SurfaceRules synthesis runs only in Overworld; Nether/End use real ChunkStatus.FEATURES
        boolean isOverworld = Level.OVERWORLD.equals(targetDim);
        if (isOverworld) {
            tickFastNoiseTiles(targetLevel, camCx, camCz, vanillaRd, lodRd, mode, maxRadiusCfg, concurrency, health, maxMspt);
        }

        if (mode.usesServerFeatures() || (isOverworld && mode.usesStructureHunt())) {
            int cappedMaxR = Math.min(lodRd, maxRadiusCfg);
            int featureMaxR = mode.usesServerFeatures() ? Math.min(cappedMaxR, mode.featuresMaxRadiusChunks()) : 0;
            int huntMaxR = (isOverworld && mode.usesStructureHunt())
                    ? Math.min(cappedMaxR, Math.min(mode.structureHuntMaxRadiusChunks(), STRUCTURE_HUNTER_MAX_RADIUS_CHUNKS))
                    : 0;
            int maxJobs = Math.max(1, Math.min(mode.maxServerFeatureJobs(), concurrency));
            tickServerFeaturesSpiral(
                    server, targetLevel, camCx, camCz, vanillaRd, featureMaxR, huntMaxR,
                    maxJobs, mode.featureDispatchIntervalTicks(), health, maxMspt);
        }
    }

    private void tickFastNoiseTiles(
            ServerLevel overworld,
            int camCx,
            int camCz,
            int vanillaRd,
            int lodRd,
            TurboPreloadMode mode,
            int maxRadiusCfg,
            int concurrency,
            ServerHealth health,
            int maxMspt) {
        // Off-server MIN_PRIORITY noise synthesis only pauses on true CPU MSPT overload (never on server.execute pendingTasks!)
        float hardLimit = Math.max(15.0f, (float) maxMspt);
        boolean cpuOverloaded = health.effectiveMspt() >= hardLimit
                || health.recentPeakMs() >= Math.max(46.0f, hardLimit * 1.25f);
        if (cpuOverloaded) {
            pausedByMspt = true;
            return;
        }
        pausedByMspt = false;
        boolean moderateServerLoad = health.moderateLoad() || turboCooldownTicks > 0;

        int side = VoxelGreedyMesher.TILE_CHUNK_SIDE;
        int camTileX = Math.floorDiv(camCx, side);
        int camTileZ = Math.floorDiv(camCz, side);
        int effectiveChunkRadius = Math.min(lodRd, maxRadiusCfg);
        // Start right at the visible edge outside vanilla Sodium render distance (inner chunks are captured live)
        int minTileR = Math.max(0, Math.floorDiv(Math.max(0, vanillaRd - 2), side));
        int maxTileR = Math.max(minTileR, Math.floorDiv(effectiveChunkRadius + side - 1, side));

        boolean shifted = anchorTileX == Integer.MIN_VALUE
                || Math.max(Math.abs(camTileX - anchorTileX), Math.abs(camTileZ - anchorTileZ)) >= RECENTER_THRESHOLD_TILES;
        boolean radiiChanged = cachedMinTileR != minTileR || cachedMaxTileR != maxTileR || tileSpiralOffsets.length == 0;
        if (shifted || radiiChanged) {
            anchorTileX = camTileX;
            anchorTileZ = camTileZ;
            if (radiiChanged) {
                cachedMinTileR = minTileR;
                cachedMaxTileR = maxTileR;
                // Relative offsets depend ONLY on (minTileR, maxTileR) — never rebuild on simple player movement!
                tileSpiralOffsets = buildFlightSafeTileSpiral(minTileR, maxTileR);
            }
            tileSpiralCursor = 0;
        }

        ServerChunkCache chunkSource = overworld.getChunkSource();
        ChunkGenerator generator = chunkSource.getGenerator();
        RandomState randomState = chunkSource.randomState();
        long epochNow = resetEpoch.get();
        int fullBatches = Math.max(1, Math.min(mode.maxNoiseBatches(), Math.max(1, concurrency)));
        int maxBatchesInFlight = moderateServerLoad ? Math.max(1, Math.min(2, fullBatches / 2)) : fullBatches;
        int maxScans = moderateServerLoad ? 32 : MAX_TILE_SCANS_PER_TICK;
        int scans = 0;

        if (sharedAnchors.size() > 32768) {
            sharedAnchors.clear();
        }

        // Zero disk/lock I/O on client tick thread: cache presence checks run inside background turboPool
        while (!closed.get()
                && turboInFlight.get() < maxBatchesInFlight
                && tileSpiralCursor < tileSpiralOffsets.length
                && scans < maxScans) {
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
                if (attemptedTiles.size() > MAX_ATTEMPTED_TILES) {
                    attemptedTiles.removeFirstLong();
                }
            }

            int tileDistChunks = VoxelGreedyMesher.nearestChunkChebyshevDistance(camCx, camCz, tx, tz);
            int anchorStep = mode.selectAnchorStep(tileDistChunks);
            int fillStep = mode.selectFillStep(tileDistChunks);
            boolean fastFarMode = mode.useFastFarMode(tileDistChunks);
            turboInFlight.incrementAndGet();
            try {
                turboPool.execute(() -> runFastTileBatch(
                        overworld, generator, randomState, tx, tz, anchorStep, fillStep, fastFarMode, epochNow));
            } catch (RejectedExecutionException ignored) {
                turboInFlight.decrementAndGet();
                break;
            }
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
            boolean fastFarMode,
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
                    generator, randomState, overworld, tx, tz, anchorStep, fillStep, fastFarMode, missingMask, sharedAnchors);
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
            if (closed.get()) {
                FastDensityCompiler.clearCurrentThread();
            }
            turboInFlight.decrementAndGet();
        }
    }

    /**
     * Imports pre-computed world-entry density anchors from {@link StartupLodPrewarmer} so Turbo skips redundant probes.
     */
    public void seedSharedAnchors(Map<Long, NoiseColumnLodGenerator.AnchorSample> startupAnchors) {
        if (startupAnchors == null || startupAnchors.isEmpty() || closed.get()) {
            return;
        }
        int added = 0;
        for (Map.Entry<Long, NoiseColumnLodGenerator.AnchorSample> e : startupAnchors.entrySet()) {
            if (sharedAnchors.size() >= 32768 || added >= 16384) {
                break;
            }
            sharedAnchors.putIfAbsent(e.getKey(), e.getValue());
            added++;
        }
    }

    private void tickServerFeaturesSpiral(
            IntegratedServer server,
            ServerLevel overworld,
            int camCx,
            int camCz,
            int vanillaRd,
            int maxR,
            int huntMaxR,
            int maxServerJobs,
            int baseIntervalTicks,
            ServerHealth health,
            int maxMspt) {
        float hardLimit = Math.max(15.0f, (float) maxMspt);
        float featureMsptCutoff = Math.min(hardLimit * 0.90f, Math.max(36.0f, hardLimit - 4.0f));
        if (health.overloaded()
                || serverSpikeCooldownTicks > 0
                || health.pendingTasks() > SERVER_PENDING_TASK_SOFT_LIMIT
                || health.effectiveMspt() >= featureMsptCutoff) {
            pausedByMspt = true;
            return;
        }

        int effectiveMaxJobs = health.moderateLoad() ? Math.max(1, maxServerJobs / 2) : Math.max(1, maxServerJobs);
        int minIntervalTicks = health.moderateLoad() ? Math.max(3, baseIntervalTicks * 2) : Math.max(1, baseIntervalTicks);
        if (ticksSinceServerDispatch < minIntervalTicks || serverInFlight.get() >= effectiveMaxJobs) {
            return;
        }

        int minR = Math.max(2, vanillaRd - 1);
        boolean runFullSpiral = maxR >= minR;
        boolean runHunt = huntMaxR >= minR;
        if (!runFullSpiral && !runHunt) {
            return;
        }

        // Trigger Surface-Structure Hunter ONCE per anchor/radius (never spin-loop when queue drains!)
        // If an earlier hunt is still finishing cancellation, retry cleanly on the next tick until dispatched.
        boolean huntMoved = huntAnchorCx == Integer.MIN_VALUE
                || Math.max(Math.abs(camCx - huntAnchorCx), Math.abs(camCz - huntAnchorCz)) >= STRUCTURE_HUNT_RECENTER_CHUNKS
                || cachedHuntMinR != minR
                || cachedHuntMaxR != huntMaxR;
        if (runHunt && huntMoved) {
            huntAnchorCx = camCx;
            huntAnchorCz = camCz;
            huntDispatchedForAnchor = false;
            structureHuntEpoch.incrementAndGet();
            priorityStructureChunks.clear();
        }
        if (runHunt && !huntDispatchedForAnchor && !huntInFlight.get()) {
            long huntEpoch = structureHuntEpoch.get();
            if (scheduleStructureHunt(overworld, camCx, camCz, minR, huntMaxR, resetEpoch.get(), huntEpoch)) {
                huntDispatchedForAnchor = true;
            }
        }

        if (runFullSpiral) {
            boolean shifted = anchorCx == Integer.MIN_VALUE
                    || Math.max(Math.abs(camCx - anchorCx), Math.abs(camCz - anchorCz)) >= RECENTER_THRESHOLD_CHUNKS;
            boolean radiiChanged = cachedMinR != minR || cachedMaxR != maxR || spiralOffsets.length == 0;
            if (shifted || radiiChanged) {
                anchorCx = camCx;
                anchorCz = camCz;
                if (radiiChanged) {
                    cachedMinR = minR;
                    cachedMaxR = maxR;
                    spiralOffsets = buildSpiralOffsets(minR, maxR);
                }
                spiralCursor = 0;
            }
        }

        long jobEpoch = resetEpoch.get();
        // Priority 1: Generate chunks containing visible SURFACE structures (villages, mansions, castles, towers, ships) FIRST!
        while (!closed.get() && serverInFlight.get() < effectiveMaxJobs) {
            Long prioKeyObj = priorityStructureChunks.poll();
            if (prioKeyObj == null) {
                break;
            }
            long chunkKey = prioKeyObj;
            synchronized (this) {
                if (attemptedChunks.contains(chunkKey)) {
                    continue;
                }
                attemptedChunks.add(chunkKey);
                if (attemptedChunks.size() > MAX_ATTEMPTED_CHUNKS) {
                    attemptedChunks.removeFirstLong();
                }
            }
            ticksSinceServerDispatch = 0;
            serverInFlight.incrementAndGet();
            dispatchServerChunkGen(
                    server, overworld, ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey), chunkKey,
                    ChunkStatus.FEATURES, hardLimit, jobEpoch);
            return;
        }

        if (!runFullSpiral) {
            return;
        }

        int scans = 0;
        // Strictly dispatch at most 1 server FEATURES chunk per tick so ChunkMap & C2ME never accumulate SCHEDULED_TASKS bursts!
        while (!closed.get()
                && serverInFlight.get() < effectiveMaxJobs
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
                if (attemptedChunks.size() > MAX_ATTEMPTED_CHUNKS) {
                    attemptedChunks.removeFirstLong();
                }
            }

            ticksSinceServerDispatch = 0;
            serverInFlight.incrementAndGet();
            dispatchServerChunkGen(server, overworld, cx, cz, chunkKey, ChunkStatus.FEATURES, hardLimit, jobEpoch);
            break;
        }
    }

    /**
     * Returns {@code true} when a {@link StructureSet} contains at least one visible surface/overworld structure
     * (filtering out underground mineshafts, trial chambers, ancient cities, buried treasures, strongholds, and trail ruins
     * so the structure hunter never wastes server FEATURES budget on invisible underground structures).
     */
    static boolean isVisibleSurfaceStructureKey(String id) {
        if (id == null || id.isEmpty()) {
            return true;
        }
        String k = id.toLowerCase(Locale.ROOT);
        return !(k.contains("mineshaft")
                || k.contains("buried_treasure")
                || k.contains("trial_chamber")
                || k.contains("ancient_cit")
                || k.contains("trail_ruin")
                || k.contains("stronghold")
                || k.contains("fossil")
                || k.contains("amethyst")
                || k.contains("underground")
                || k.contains("subterranean")
                || k.contains("cavern"));
    }

    private static boolean hasVisibleSurfaceStructure(Holder<StructureSet> holder) {
        if (holder == null || !holder.isBound()) {
            return false;
        }
        String setKey = holder.unwrapKey().map(k -> k.location().toString()).orElse("");
        if (!isVisibleSurfaceStructureKey(setKey)) {
            return false;
        }
        List<StructureSet.StructureSelectionEntry> entries = holder.value().structures();
        if (entries == null || entries.isEmpty()) {
            return true;
        }
        for (StructureSet.StructureSelectionEntry entry : entries) {
            Holder<Structure> stHolder = entry.structure();
            if (stHolder == null || !stHolder.isBound()) {
                continue;
            }
            String stKey = stHolder.unwrapKey().map(k -> k.location().toString()).orElse("");
            if (!isVisibleSurfaceStructureKey(stKey)) {
                continue;
            }
            GenerationStep.Decoration step = stHolder.value().step();
            if (step != GenerationStep.Decoration.UNDERGROUND_STRUCTURES
                    && step != GenerationStep.Decoration.UNDERGROUND_DECORATION
                    && step != GenerationStep.Decoration.STRONGHOLDS) {
                return true;
            }
        }
        return false;
    }

    // Inner-first 5x5 chunk footprint offsets (center -> 3x3 ring -> 5x5 ring) so full villages, castles & mansions build intact!
    private static final int[] STRUCT_FOOTPRINT_DX = {
            0, -1, 0, 1, -1, 1, -1, 0, 1,
            -2, -1, 0, 1, 2, -2, 2, -2, 2, -2, 2, -2, -1, 0, 1, 2
    };
    private static final int[] STRUCT_FOOTPRINT_DZ = {
            0, -1, -1, -1, 0, 0, 1, 1, 1,
            -2, -2, -2, -2, -2, -1, -1, 0, 0, 1, 1, 2, 2, 2, 2, 2
    };

    /**
     * Off-server pure-hash scan of {@link ChunkGeneratorStructureState} locating every visible vanilla &amp; modded
     * surface structure (villages, mansions, outposts, pyramids, castles, ships, towers) and queuing their 5x5 chunk footprints!
     */
    private boolean scheduleStructureHunt(
            ServerLevel overworld, int centerCx, int centerCz, int minR, int huntMaxR, long jobEpoch, long huntEpoch) {
        if (huntMaxR < minR || closed.get()) {
            return false;
        }
        ChunkGeneratorStructureState structureState = overworld.getChunkSource().getGeneratorState();
        if (structureState == null) {
            return false;
        }
        if (!huntInFlight.compareAndSet(false, true)) {
            return false;
        }
        if (cachedHuntMinR != minR || cachedHuntMaxR != huntMaxR || cachedHuntSpiral.length == 0) {
            cachedHuntMinR = minR;
            cachedHuntMaxR = huntMaxR;
            cachedHuntSpiral = buildSpiralOffsets(minR, huntMaxR);
        }
        final long[] huntSpiral = cachedHuntSpiral;
        try {
            turboPool.execute(() -> {
                try {
                    if (closed.get() || jobEpoch != resetEpoch.get() || huntEpoch != structureHuntEpoch.get()) {
                        return;
                    }
                    List<Holder<StructureSet>> sets = structureState.possibleStructureSets();
                    if (sets == null || sets.isEmpty()) {
                        return;
                    }
                    List<StructurePlacement> placements = new ArrayList<>(sets.size());
                    for (Holder<StructureSet> holder : sets) {
                        if (!hasVisibleSurfaceStructure(holder)) {
                            continue;
                        }
                        StructurePlacement placement = holder.value().placement();
                        if (placement != null && !(placement instanceof ConcentricRingsStructurePlacement)) {
                            placements.add(placement);
                        }
                    }
                    if (placements.isEmpty()) {
                        return;
                    }
                    LongOpenHashSet queued = new LongOpenHashSet(512);
                    int added = 0;
                    for (int i = 0; i < huntSpiral.length && added < MAX_PRIORITY_STRUCTURE_QUEUE; i++) {
                        if (closed.get() || jobEpoch != resetEpoch.get() || huntEpoch != structureHuntEpoch.get()) {
                            return;
                        }
                        long off = huntSpiral[i];
                        int cx = centerCx + ChunkPos.getX(off);
                        int cz = centerCz + ChunkPos.getZ(off);
                        boolean isStruct = false;
                        for (int p = 0, pn = placements.size(); p < pn; p++) {
                            if (placements.get(p).isStructureChunk(structureState, cx, cz)) {
                                isStruct = true;
                                break;
                            }
                        }
                        if (!isStruct) {
                            continue;
                        }
                        // Queue full 5x5 footprint inner-first so multi-chunk villages, castles, mansions & ships render intact!
                        for (int fi = 0; fi < STRUCT_FOOTPRINT_DX.length && added < MAX_PRIORITY_STRUCTURE_QUEUE; fi++) {
                            long k = ChunkPos.asLong(cx + STRUCT_FOOTPRINT_DX[fi], cz + STRUCT_FOOTPRINT_DZ[fi]);
                            synchronized (TurboLodPreloader.this) {
                                if (attemptedChunks.contains(k)) {
                                    continue;
                                }
                            }
                            if (queued.add(k)) {
                                if (huntEpoch != structureHuntEpoch.get() || jobEpoch != resetEpoch.get()) {
                                    return;
                                }
                                priorityStructureChunks.add(k);
                                added++;
                            }
                        }
                    }
                } catch (Exception ex) {
                    if (loggedHuntError.compareAndSet(false, true)) {
                        LOGGER.debug("TurboLodPreloader structure hunt fallback: {}", ex.toString());
                    }
                } finally {
                    huntInFlight.set(false);
                }
            });
            return true;
        } catch (RejectedExecutionException ignored) {
            huntInFlight.set(false);
            return false;
        }
    }

    private void dispatchServerChunkGen(
            IntegratedServer server,
            ServerLevel overworld,
            int cx,
            int cz,
            long chunkKey,
            ChunkStatus targetStatus,
            float hardLimit,
            long jobEpoch) {
        AtomicBoolean decremented = new AtomicBoolean(false);
        Runnable releaseSlot = () -> {
            if (decremented.compareAndSet(false, true)) {
                serverInFlight.decrementAndGet();
            }
        };
        try {
            server.execute(() -> {
                boolean handedOff = false;
                try {
                    if (closed.get() || !server.isRunning() || jobEpoch != resetEpoch.get()) {
                        return;
                    }
                    // Re-verify server headroom right before starting a heavy FEATURES neighborhood load
                    if (server.getPendingTasksCount() > SERVER_PENDING_TASK_HARD_LIMIT
                            || server.getCurrentSmoothedTickTime() >= hardLimit) {
                        synchronized (TurboLodPreloader.this) {
                            attemptedChunks.remove(chunkKey);
                        }
                        return;
                    }
                    CompletableFuture<ChunkResult<ChunkAccess>> future =
                            overworld.getChunkSource().getChunkFuture(cx, cz, targetStatus, true);
                    handedOff = true;
                    future.whenComplete((result, err) -> {
                        if (err != null || result == null || closed.get() || jobEpoch != resetEpoch.get()) {
                            releaseSlot.run();
                            return;
                        }
                        ChunkAccess chunk = result.orElse(null);
                        if (chunk == null) {
                            releaseSlot.run();
                            return;
                        }
                        try {
                            server.execute(() -> {
                                try {
                                    if (!closed.get() && server.isRunning() && jobEpoch == resetEpoch.get()) {
                                        boolean hasSkyLight = overworld.dimensionType().hasSkyLight();
                                        boolean sealCaves = hasSkyLight && !overworld.dimensionType().hasCeiling();
                                        extractor.extractFromServerChunkAsync(chunk, sealCaves, hasSkyLight, snap -> {
                                            if (!closed.get() && jobEpoch == resetEpoch.get()) {
                                                generatedCount.incrementAndGet();
                                                onChunkReady.accept(snap);
                                            }
                                        });
                                    }
                                } finally {
                                    releaseSlot.run();
                                }
                            });
                        } catch (Throwable t) {
                            releaseSlot.run();
                        }
                    });
                } finally {
                    if (!handedOff) {
                        releaseSlot.run();
                    }
                }
            });
        } catch (Throwable t) {
            releaseSlot.run();
        }
    }

    public synchronized void reset() {
        resetEpoch.incrementAndGet();
        completedTileBatches.set(0L);
        attemptedChunks.clear();
        attemptedTiles.clear();
        priorityStructureChunks.clear();
        sharedAnchors.clear();
        anchorCx = Integer.MIN_VALUE;
        anchorCz = Integer.MIN_VALUE;
        huntAnchorCx = Integer.MIN_VALUE;
        huntAnchorCz = Integer.MIN_VALUE;
        huntDispatchedForAnchor = false;
        structureHuntEpoch.incrementAndGet();
        anchorTileX = Integer.MIN_VALUE;
        anchorTileZ = Integer.MIN_VALUE;
        cachedMinR = -1;
        cachedMaxR = -1;
        cachedMinTileR = -1;
        cachedMaxTileR = -1;
        spiralCursor = 0;
        tileSpiralCursor = 0;
        serverSpikeCooldownTicks = 0;
        turboCooldownTicks = 0;
        ticksSinceServerDispatch = 0;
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
        structureHuntEpoch.incrementAndGet();
        turboPool.shutdownNow();
        priorityStructureChunks.clear();
        synchronized (this) {
            attemptedChunks.clear();
            attemptedTiles.clear();
            sharedAnchors.clear();
        }
    }
}
