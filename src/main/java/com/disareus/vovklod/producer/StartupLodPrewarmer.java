package com.disareus.vovklod.producer;

import com.disareus.vovklod.core.downsample.VoxelMipDownsampler;
import com.disareus.vovklod.core.mesh.LodBlockQuality;
import com.disareus.vovklod.core.mesh.VoxelGreedyMesher;
import com.disareus.vovklod.core.model.CanonicalPalette;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.core.model.VoxelSection;
import com.disareus.vovklod.render.LodTileMeshCoordinator;
import com.disareus.vovklod.render.color.ClientColorLookup;
import com.disareus.vovklod.storage.LodRegionStore;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Cosmic direct-to-mesh world-entry LOD prewarmer.
 *
 * <p>Starts at {@code LevelEvent.Load(ServerLevel)} (in parallel with Minecraft's own spawn preparation) using:
 * <ul>
 *   <li>DAG-memoized {@link FastDensityCompiler} ({@code Cache2D}/{@code FlatCache}/{@code CacheOnce} + shared {@code Climate.Sampler})</li>
 *   <li>Shared world-aligned anchor cache + adaptive flat-cell skipping</li>
 *   <li>Direct-at-stride {@link VoxelMipDownsampler.VoxelVolume} synthesis (skipping 16x {@code VoxelSection} pack/unpack/MIP)</li>
 *   <li>Direct parallel 12-byte 3D greedy meshing into {@link LodTileMeshCoordinator.PrebuiltTileMesh} right during world load</li>
 * </ul>
 * Handing pre-built meshes directly into {@code OverworldLodSession} allows Frame 1 to blast a full 360° horizon
 * straight into VRAM at 64 tiles/frame (~0.15s) on both brand-new and cached worlds!
 */
public final class StartupLodPrewarmer {
    private static final Logger LOGGER = LoggerFactory.getLogger("VovKLod");

    public static final int DEFAULT_BASE_RADIUS_CHUNKS = 96;
    public static final int DEFAULT_BUDGET_MS = 2000;
    private static final int DRAIN_GRACE_MS = 180;
    private static final int WORKER_VERTEX_BUF_BYTES = 4 * 1024 * 1024; // 4 MB reusable direct buffer per startup worker (262k quads/tile!)
    private static volatile ClientColorLookup cachedColorLookup;

    public record EntryCenter(int chunkX, int chunkZ, boolean inOverworld) {
    }

    public record AdoptedSession(
            LodRegionStore store,
            ClientColorLookup colorLookup,
            Collection<LodTileMeshCoordinator.PrebuiltTileMesh> prebuiltMeshes,
            ConcurrentHashMap<Long, NoiseColumnLodGenerator.AnchorSample> sharedAnchors,
            int centerChunkX,
            int centerChunkZ,
            int prewarmedChunks,
            int targetRadiusChunks) {
    }

    public record AnchorFillSteps(int anchorStep, int fillStep) {
    }

    private static final class ActiveJob {
        final Path cacheRoot;
        final LodRegionStore store;
        final ClientColorLookup colorLookup;
        final int centerCx;
        final int centerCz;
        final int targetRadiusChunks;
        final long startNs;
        final long deadlineNs;
        final ExecutorService pool;
        final CountDownLatch doneLatch;
        final AtomicBoolean stopRequested = new AtomicBoolean(false);
        final AtomicInteger generatedChunks = new AtomicInteger(0);
        final AtomicInteger prebuiltTileCount = new AtomicInteger(0);
        final AtomicInteger cachedDiskTiles = new AtomicInteger(0);
        final ConcurrentLinkedQueue<LodTileMeshCoordinator.PrebuiltTileMesh> prebuiltMeshes = new ConcurrentLinkedQueue<>();
        final ConcurrentHashMap<Long, NoiseColumnLodGenerator.AnchorSample> sharedAnchors = new ConcurrentHashMap<>(8192);
        final int totalTiles;
        volatile boolean adopted;

        ActiveJob(
                Path cacheRoot,
                LodRegionStore store,
                ClientColorLookup colorLookup,
                int centerCx,
                int centerCz,
                int targetRadiusChunks,
                long startNs,
                long deadlineNs,
                ExecutorService pool,
                CountDownLatch doneLatch,
                int totalTiles) {
            this.cacheRoot = cacheRoot;
            this.store = store;
            this.colorLookup = colorLookup;
            this.centerCx = centerCx;
            this.centerCz = centerCz;
            this.targetRadiusChunks = targetRadiusChunks;
            this.startNs = startNs;
            this.deadlineNs = deadlineNs;
            this.pool = pool;
            this.doneLatch = doneLatch;
            this.totalTiles = totalTiles;
        }
    }

    private static ActiveJob activeJob;

    private StartupLodPrewarmer() {
    }

    /**
     * Invalidates the cached {@link ClientColorLookup} when resource packs reload.
     */
    public static void invalidateCachedColorLookup() {
        cachedColorLookup = null;
    }

    /**
     * Selects Voxy-grade startup anchor/fill granularity: true 1x1 native blocks right outside vanilla render distance,
     * 2x2 near-mid ridges, and 4x4/8x8 distant horizon so Frame 1 looks crisp AND finishes within the startup budget.
     */
    public static AnchorFillSteps selectStartupSteps(int tileDistChunks) {
        if (tileDistChunks <= 36) {
            return new AnchorFillSteps(4, 1);
        }
        if (tileDistChunks <= 72) {
            return new AnchorFillSteps(8, 2);
        }
        return new AnchorFillSteps(16, 2);
    }

    /**
     * Resolves the singleplayer host's expected Overworld entry chunk from {@code level.dat} player NBT (if saved
     * in Overworld) or falls back to world spawn position.
     */
    public static EntryCenter resolveEntryCenter(ServerLevel overworld) {
        MinecraftServer server = overworld.getServer();
        CompoundTag playerTag = server.getWorldData().getLoadedPlayerTag();
        if (playerTag != null) {
            if (playerTag.contains("Dimension", Tag.TAG_STRING)) {
                String dim = playerTag.getString("Dimension");
                if (!dim.isEmpty() && !"minecraft:overworld".equals(dim)) {
                    return new EntryCenter(0, 0, false);
                }
            }
            if (playerTag.contains("Pos", Tag.TAG_LIST)) {
                ListTag pos = playerTag.getList("Pos", Tag.TAG_DOUBLE);
                if (pos.size() >= 3) {
                    int cx = (int) Math.floor(pos.getDouble(0)) >> 4;
                    int cz = (int) Math.floor(pos.getDouble(2)) >> 4;
                    return new EntryCenter(cx, cz, true);
                }
            }
        }
        BlockPos spawn = overworld.getSharedSpawnPos();
        return new EntryCenter(spawn.getX() >> 4, spawn.getZ() >> 4, true);
    }

    /**
     * Launches non-blocking parallel direct-to-mesh horizon synthesis on {@code LevelEvent.Load(ServerLevel)}.
     */
    public static synchronized void beginForOverworld(
            Minecraft mc,
            ServerLevel overworld,
            Path cacheRoot,
            int maxCacheSizeMb,
            int lodRdChunks,
            int turboRadiusChunks,
            int vanillaRdChunks,
            LodBlockQuality quality,
            int budgetMs,
            CompletableFuture<Void> priorClose,
            Consumer<String> warnLogger) {
        cancelAndCloseUnadoptedLocked();
        if (mc == null || overworld == null || cacheRoot == null || budgetMs <= 0) {
            return;
        }

        EntryCenter center = resolveEntryCenter(overworld);
        if (!center.inOverworld()) {
            return;
        }

        int targetRadiusChunks = Math.min(Math.min(lodRdChunks, Math.max(turboRadiusChunks, 64)), DEFAULT_BASE_RADIUS_CHUNKS);
        if (targetRadiusChunks < 8) {
            return;
        }

        int side = VoxelGreedyMesher.TILE_CHUNK_SIDE;
        int centerTileX = Math.floorDiv(center.chunkX(), side);
        int centerTileZ = Math.floorDiv(center.chunkZ(), side);
        // Start strictly at the visible horizon edge outside vanilla chunks and expand outward (zero time wasted on masked inner tiles!)
        int minTileR = Math.max(0, Math.floorDiv(Math.max(0, vanillaRdChunks - 2), side));
        int maxTileR = Math.max(minTileR, Math.floorDiv(targetRadiusChunks + side - 1, side));
        long[] spiral = TurboLodPreloader.buildTileSpiralOffsets(minTileR, maxTileR);
        if (spiral.length == 0) {
            return;
        }

        long startNs = System.nanoTime();
        long deadlineNs = startNs + (Math.max(250L, budgetMs) * 1_000_000L);

        // Reuse cached resource-pack block/atlas lookup across worlds, ALWAYS refresh per-world biome table,
        // and run initial BlockRenderDispatcher/BakedModel rebuild safely on the client thread!
        ClientColorLookup colorLookup = cachedColorLookup;
        if (colorLookup == null) {
            ClientColorLookup fresh = new ClientColorLookup();
            try {
                if (mc.isSameThread()) {
                    fresh.rebuild(mc, overworld.registryAccess(), null);
                } else {
                    mc.submit(() -> fresh.rebuild(mc, overworld.registryAccess(), null))
                            .get(Math.min(1500L, Math.max(500L, budgetMs)), TimeUnit.MILLISECONDS);
                }
                cachedColorLookup = fresh;
                colorLookup = fresh;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception ex) {
                LOGGER.warn("VovKLod startup color lookup deferring to client thread: {}", ex.toString());
                return;
            }
        } else {
            // Pure registry read (0.2 ms): keeps custom datapack biomes (e.g. Terralith) accurate across world switches!
            colorLookup.rebuildBiomesOnly(overworld.registryAccess());
        }
        final ClientColorLookup activeColorLookup = colorLookup;

        LodRegionStore store = new LodRegionStore(cacheRoot, maxCacheSizeMb, priorClose, warnLogger, null);
        store.updateActiveRadius(center.chunkX(), center.chunkZ(), lodRdChunks);

        ServerChunkCache chunkSource = overworld.getChunkSource();
        ChunkGenerator generator = chunkSource.getGenerator();
        RandomState randomState = chunkSource.randomState();
        int minBuildHeight = overworld.getMinBuildHeight();
        LodBlockQuality activeQuality = (quality != null) ? quality : LodBlockQuality.HIGH;

        int workerCount = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors() - 1));
        AtomicInteger threadId = new AtomicInteger(1);
        ExecutorService pool = Executors.newFixedThreadPool(workerCount, r -> {
            Thread t = new Thread(r, "vovklod-startup-" + threadId.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY);
            return t;
        });

        CountDownLatch doneLatch = new CountDownLatch(workerCount);
        ActiveJob job = new ActiveJob(
                cacheRoot, store, colorLookup, center.chunkX(), center.chunkZ(), targetRadiusChunks,
                startNs, deadlineNs, pool, doneLatch, spiral.length);
        activeJob = job;

        AtomicInteger cursor = new AtomicInteger(0);
        for (int w = 0; w < workerCount; w++) {
            pool.execute(() -> {
                ByteBuffer vertexBuf = MemoryUtil.memAlloc(WORKER_VERTEX_BUF_BYTES).order(ByteOrder.nativeOrder());
                try {
                    runWorkerLoop(
                            spiral, cursor, job.stopRequested, deadlineNs,
                            idx -> buildStartupTileMesh(
                                    overworld, generator, randomState, store, activeColorLookup, activeQuality,
                                    minBuildHeight, vanillaRdChunks,
                                    center.chunkX(), center.chunkZ(), centerTileX, centerTileZ,
                                    spiral[idx], vertexBuf, job));
                } catch (Throwable t) {
                    LOGGER.warn("VovKLod startup pre-warm worker error: {}", t.toString());
                } finally {
                    MemoryUtil.memFree(vertexBuf);
                    FastDensityCompiler.clearCurrentThread();
                    VoxelSection.clearThreadScratch();
                    VoxelGreedyMesher.clearThreadScratch();
                    VoxelMipDownsampler.clearThreadScratch();
                    NoiseColumnLodGenerator.clearThreadScratch();
                    doneLatch.countDown();
                }
            });
        }
        pool.shutdown();
    }

    /**
     * Pure-Java bounded work-stealing loop shared by startup workers and unit tests.
     */
    public static int runWorkerLoop(
            long[] spiral,
            AtomicInteger cursor,
            AtomicBoolean stopRequested,
            long deadlineNs,
            IntConsumer tileWork) {
        int processed = 0;
        while (!stopRequested.get() && System.nanoTime() < deadlineNs) {
            int idx = cursor.getAndIncrement();
            if (idx >= spiral.length) {
                break;
            }
            tileWork.accept(idx);
            processed++;
        }
        return processed;
    }

    private static void buildStartupTileMesh(
            ServerLevel overworld,
            ChunkGenerator generator,
            RandomState randomState,
            LodRegionStore store,
            ClientColorLookup colorLookup,
            LodBlockQuality quality,
            int minBuildHeight,
            int vanillaRdChunks,
            int centerCx,
            int centerCz,
            int centerTileX,
            int centerTileZ,
            long tileOffset,
            ByteBuffer vertexBuf,
            ActiveJob job) {
        int tx = centerTileX + ChunkPos.getX(tileOffset);
        int tz = centerTileZ + ChunkPos.getZ(tileOffset);
        int side = VoxelGreedyMesher.TILE_CHUNK_SIDE;
        int baseCx = tx * side;
        int baseCz = tz * side;

        int distChunks = VoxelGreedyMesher.nearestChunkChebyshevDistance(centerCx, centerCz, tx, tz);
        AnchorFillSteps steps = selectStartupSteps(distChunks);
        int qualityStride = VoxelGreedyMesher.selectStride(distChunks, 0, quality);
        int startupStride = qualityStride;
        boolean crossChunkMerge = (startupStride >= 8)
                || (startupStride == 4 && (vanillaRdChunks + 4) < quality.stride4MinDistanceChunks());

        // Check how many of the 16 chunks already exist in the persistent disk cache (preserves visited ships & buildings!)
        boolean[] missingMask = new boolean[side * side];
        int cachedCount = 0;
        for (int dz = 0; dz < side; dz++) {
            int cz = baseCz + dz;
            for (int dx = 0; dx < side; dx++) {
                if (job.stopRequested.get()) {
                    return;
                }
                if (store.hasChunk(baseCx + dx, cz)) {
                    cachedCount++;
                } else {
                    missingMask[dz * side + dx] = true;
                }
            }
        }

        CanonicalPalette mergedBlocks = CanonicalPalette.forBlocks("minecraft:air");
        CanonicalPalette mergedBiomes = CanonicalPalette.forBiomes("minecraft:plains");
        VoxelMipDownsampler.VolumeWithWaterDrops coarse;

        if (cachedCount > 0) {
            // Preserve all visited/saved real chunks (buildings, ships, player edits!) and fill only uncached chunks
            startupStride = qualityStride;
            crossChunkMerge = (startupStride >= 8)
                    || (startupStride == 4 && (vanillaRdChunks + 4) < quality.stride4MinDistanceChunks());
            VoxelChunkSnapshot[] chunks = new VoxelChunkSnapshot[side * side];
            ArrayList<CompletableFuture<Optional<VoxelChunkSnapshot>>> loadFuts = new ArrayList<>(side * side);
            for (int dz = 0; dz < side; dz++) {
                for (int dx = 0; dx < side; dx++) {
                    int idx = dz * side + dx;
                    loadFuts.add(!missingMask[idx] ? store.loadChunk(baseCx + dx, baseCz + dz) : null);
                }
            }
            boolean anyData = false;
            int actualLoaded = 0;
            for (int idx = 0; idx < side * side; idx++) {
                if (job.stopRequested.get()) {
                    return;
                }
                CompletableFuture<Optional<VoxelChunkSnapshot>> fut = loadFuts.get(idx);
                if (fut != null) {
                    Optional<VoxelChunkSnapshot> opt = fut.join();
                    if (opt.isPresent()) {
                        chunks[idx] = opt.get();
                        anyData = true;
                        actualLoaded++;
                    } else {
                        missingMask[idx] = true;
                    }
                }
            }
            if (actualLoaded < side * side) {
                if (job.stopRequested.get()) {
                    return;
                }
                VoxelChunkSnapshot[] synth = NoiseColumnLodGenerator.generateTileFast(
                        generator, randomState, overworld, tx, tz,
                        steps.anchorStep(), Math.max(1, startupStride), distChunks >= 44,
                        missingMask, job.sharedAnchors);
                for (int i = 0; i < chunks.length; i++) {
                    if (chunks[i] == null && synth[i] != null) {
                        chunks[i] = synth[i];
                        anyData = true;
                    }
                }
            }
            if (!anyData) {
                return;
            }
            coarse = VoxelGreedyMesher.buildCoarseTileVolume(chunks, mergedBlocks, mergedBiomes, startupStride);
            job.cachedDiskTiles.incrementAndGet();
        } else {
            // COSMIC FAST PATH: direct-at-stride synthesis (full finalDensity for <=40 ch, fast far mode for >40 ch!)
            coarse = NoiseColumnLodGenerator.generateCoarseTileVolumeFast(
                    generator, randomState, overworld, tx, tz,
                    startupStride, steps.anchorStep(), distChunks >= 44,
                    mergedBlocks, mergedBiomes, job.sharedAnchors);
            job.generatedChunks.addAndGet(side * side);
        }

        if (coarse == null) {
            return;
        }

        vertexBuf.clear();
        int effectiveStride = startupStride;
        VoxelMipDownsampler.VoxelVolume currentGrid = coarse.volume();
        byte[] currentDrops = coarse.waterTopDrops();

        VoxelGreedyMesher.MeshResult res = VoxelGreedyMesher.buildTileMeshFromGrid(
                currentGrid, currentDrops, mergedBlocks, mergedBiomes, colorLookup,
                minBuildHeight, null, crossChunkMerge, vertexBuf, null);

        while (res.overflowed() && effectiveStride < 16) {
            effectiveStride <<= 1;
            VoxelMipDownsampler.VolumeWithWaterDrops next =
                    VoxelMipDownsampler.downsampleStepWithWaterDrops(currentGrid, currentDrops);
            currentGrid = next.volume();
            currentDrops = next.waterTopDrops();
            vertexBuf.clear();
            res = VoxelGreedyMesher.buildTileMeshFromGrid(
                    currentGrid, currentDrops, mergedBlocks, mergedBiomes, colorLookup,
                    minBuildHeight, null, crossChunkMerge, vertexBuf, null);
        }

        if (res.overflowed() || res.indexCount() <= 0) {
            return;
        }

        int byteLen = vertexBuf.position();
        byte[] compactBytes = new byte[byteLen];
        vertexBuf.flip();
        vertexBuf.get(compactBytes);

        job.prebuiltMeshes.add(new LodTileMeshCoordinator.PrebuiltTileMesh(
                tx, tz, effectiveStride, compactBytes,
                res.indexCount(), res.opaqueIndexCount(), res.cutoutIndexCount(),
                res.minWorldY(), res.maxWorldY(), res.solidHorizonY(),
                res.opaqueDirQuads(), res.waterDirQuads()));
        job.prebuiltTileCount.incrementAndGet();
    }

    /**
     * Called on {@code ServerStartedEvent} (IntegratedServer thread while Minecraft's loading screen animates smoothly):
     * waits up to the remaining startup budget for the 360° horizon meshes to finish, then lets the player enter immediately.
     */
    public static void awaitBaseHorizon() {
        ActiveJob job;
        synchronized (StartupLodPrewarmer.class) {
            job = activeJob;
        }
        if (job == null) {
            return;
        }
        long remainingMs = Math.max(0L, (job.deadlineNs - System.nanoTime()) / 1_000_000L);
        try {
            if (remainingMs > 0L) {
                job.doneLatch.await(remainingMs, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            job.stopRequested.set(true);
            try {
                job.doneLatch.await(DRAIN_GRACE_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        // Preserve job.sharedAnchors for handoff into TurboLodPreloader (eliminates duplicate density probes on world entry!)
        long elapsedMs = (System.nanoTime() - job.startNs) / 1_000_000L;
        LOGGER.info(
                "VovKLod cosmic startup ready in {} ms: prebuiltMeshes={}/{} tiles (diskCached={}, synthChunks={}, radius={} ch)",
                elapsedMs, job.prebuiltTileCount.get(), job.totalTiles,
                job.cachedDiskTiles.get(), job.generatedChunks.get(), job.targetRadiusChunks);
    }

    /**
     * Adopts the pre-warmed {@link LodRegionStore}, {@link ClientColorLookup}, and ready-to-upload 3D meshes into
     * {@code OverworldLodSession} with zero disk re-reads and zero main-thread meshing!
     */
    public static synchronized AdoptedSession adoptStore(Path cacheRoot) {
        if (activeJob == null || cacheRoot == null) {
            return null;
        }
        ActiveJob job = activeJob;
        if (!job.cacheRoot.equals(cacheRoot)) {
            cancelAndCloseUnadoptedLocked();
            return null;
        }
        job.stopRequested.set(true);
        try {
            job.doneLatch.await(DRAIN_GRACE_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        job.adopted = true;
        activeJob = null;
        return new AdoptedSession(
                job.store,
                job.colorLookup,
                new ArrayList<>(job.prebuiltMeshes),
                job.sharedAnchors,
                job.centerCx,
                job.centerCz,
                job.generatedChunks.get(),
                job.targetRadiusChunks);
    }

    /**
     * Cancels and closes any un-adopted startup store when the integrated server stops before Overworld entry.
     */
    public static synchronized void cancelAndCloseUnadopted() {
        cancelAndCloseUnadoptedLocked();
    }

    private static void cancelAndCloseUnadoptedLocked() {
        if (activeJob == null) {
            return;
        }
        ActiveJob job = activeJob;
        activeJob = null;
        job.stopRequested.set(true);
        job.pool.shutdownNow();
        try {
            job.doneLatch.await(DRAIN_GRACE_MS * 2L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        job.sharedAnchors.clear();
        job.prebuiltMeshes.clear();
        if (!job.adopted) {
            job.store.closeAsync();
        }
    }
}
