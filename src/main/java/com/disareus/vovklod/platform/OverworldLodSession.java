package com.disareus.vovklod.platform;

import com.disareus.vovklod.core.mesh.LodBlockQuality;
import com.disareus.vovklod.core.readiness.ChunkReadinessTracker;
import com.disareus.vovklod.platform.iris.IrisCompatBridge;
import com.disareus.vovklod.platform.sodium.ChunkRenderReadinessBridge;
import com.disareus.vovklod.producer.DirtyChunkDebouncer;
import com.disareus.vovklod.producer.LiveChunkSnapshotExtractor;
import com.disareus.vovklod.producer.StartupLodPrewarmer;
import com.disareus.vovklod.producer.TurboLodPreloader;
import com.disareus.vovklod.render.LodTileMeshCoordinator;
import com.disareus.vovklod.render.LodWorldRenderer;
import com.disareus.vovklod.render.color.ClientColorLookup;
import com.disareus.vovklod.render.memory.DirectStagingPool;
import com.disareus.vovklod.storage.LodRegionStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.ViewportEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Single {@link AutoCloseable} owner of all live singleplayer Overworld LOD subsystems.
 */
public final class OverworldLodSession implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("VovKLod");
    private static final ConcurrentHashMap<Path, CompletableFuture<Void>> PENDING_CLOSES = new ConcurrentHashMap<>();

    private static volatile OverworldLodSession activeSession;

    public record DebugStats(
            int residentTiles,
            int visibleTiles,
            double vramMb,
            double stagingMb,
            int drawCalls,
            int maskedWindowSide,
            long burstUnloadDrops,
            boolean irisSuspended,
            long turboGenerated,
            int turboInFlight) {
    }

    private final ResourceKey<Level> dimension;
    private final Path cacheRoot;
    private final boolean irisModLoaded;
    private final RuntimeSafetyGuards guards;
    private final ExecutorService workerPool;
    private final LodRegionStore regionStore;
    private final DirectStagingPool stagingPool;
    private final ClientColorLookup colorLookup;
    private final ChunkReadinessTracker readinessTracker;
    private final LodTileMeshCoordinator coordinator;
    private final LiveChunkSnapshotExtractor extractor;
    private final TurboLodPreloader turboPreloader;
    private final DirtyChunkDebouncer debouncer;
    private final LodWorldRenderer renderer;

    private volatile boolean cfgEnableRendering;
    private volatile boolean cfgEnableCapture;
    private volatile boolean cfgEnableMultiplayer;
    private volatile boolean cfgEnableIrisCompat;
    private volatile boolean cfgDisableVanillaChunkFog;
    private volatile int cfgLodRenderDistanceChunks;
    private volatile float cfgLodTextureDetail;
    private volatile float cfgLodFogIntensity;
    private volatile float cfgIrisShaderBrightness;
    private volatile LodBlockQuality cfgLodBlockQuality;
    private volatile int cfgMaxCacheSizeMb;
    private volatile TurboPreloadMode cfgTurboPreloadMode;
    private volatile int cfgTurboPreloadRadiusChunks;
    private volatile int cfgTurboPreloadConcurrency;
    private volatile int cfgTurboPreloadMaxServerMspt;

    private volatile LodBlockQuality lastAppliedQuality;
    private volatile TurboPreloadMode lastAppliedTurboMode;
    private volatile TurboPreloadMode runtimeTurboModeOverride;
    private boolean lastStride4CrossChunkAllowed;
    private final int startupCenterCx;
    private final int startupCenterCz;
    private final int startupRadiusChunks;
    private final boolean colorLookupPrebuilt;
    private final AtomicBoolean purging = new AtomicBoolean(false);
    private volatile boolean closed;

    private OverworldLodSession(Minecraft mc, ClientLevel level, Path cacheRoot) {
        this.dimension = level.dimension();
        this.cacheRoot = cacheRoot;
        this.irisModLoaded = ModList.get().isLoaded("iris");
        this.guards = new RuntimeSafetyGuards(
                () -> mc.isLocalServer() || this.cfgEnableMultiplayer,
                () -> this.irisModLoaded,
                RuntimeSafetyGuards::queryIrisShaderActive,
                key -> notifyOnce(mc, key));
        refreshConfigCache();

        // Reserve >= 4 hardware threads for Minecraft Server, Client Render, and Sodium so TPS stays locked at 20!
        int spareCores = Math.max(2, Runtime.getRuntime().availableProcessors() - 4);
        int workerCount = Math.max(2, Math.min(4, (spareCores + 1) / 2));
        AtomicInteger workerIdx = new AtomicInteger(1);
        ExecutorService createdWorkerPool = null;
        LodRegionStore createdRegionStore = null;
        DirectStagingPool createdStagingPool = null;
        TurboLodPreloader createdTurbo = null;
        try {
            createdWorkerPool = Executors.newFixedThreadPool(workerCount, r -> {
                Thread t = new Thread(r, "vovklod-worker-" + workerIdx.getAndIncrement());
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            });

            StartupLodPrewarmer.AdoptedSession adopted = (mc.isLocalServer() && this.dimension == Level.OVERWORLD)
                    ? StartupLodPrewarmer.adoptStore(cacheRoot)
                    : null;
            if (adopted != null) {
                createdRegionStore = adopted.store();
                createdRegionStore.setSoftCapNoticeCallback(
                        softCapMsg -> notifyRaw(mc, "vovklod.notice.quota_softcap",
                                String.valueOf(this.cfgMaxCacheSizeMb)));
                createdRegionStore.setMaxCacheSizeMb(this.cfgMaxCacheSizeMb);
                this.colorLookup = adopted.colorLookup();
                this.colorLookupPrebuilt = true;
                this.startupCenterCx = adopted.centerChunkX();
                this.startupCenterCz = adopted.centerChunkZ();
                this.startupRadiusChunks = adopted.targetRadiusChunks();
            } else {
                CompletableFuture<Void> priorClose = PENDING_CLOSES.get(cacheRoot);
                createdRegionStore = new LodRegionStore(
                        cacheRoot,
                        this.cfgMaxCacheSizeMb,
                        priorClose,
                        LOGGER::warn,
                        softCapMsg -> notifyRaw(mc, "vovklod.notice.quota_softcap",
                                String.valueOf(this.cfgMaxCacheSizeMb)));
                this.colorLookup = new ClientColorLookup();
                this.colorLookupPrebuilt = false;
                this.startupCenterCx = 0;
                this.startupCenterCz = 0;
                this.startupRadiusChunks = Math.min(this.cfgLodRenderDistanceChunks, StartupLodPrewarmer.DEFAULT_BASE_RADIUS_CHUNKS);
            }

            // 16-byte quads + zero per-tile IBO: 8x4 MB slots (~32 MB off-heap = 262k quads/tile, zero stride-1 forest overflows!)
            createdStagingPool = new DirectStagingPool(8, 4 * 1024 * 1024, 4 * 1024);
            this.workerPool = createdWorkerPool;
            this.regionStore = createdRegionStore;
            this.stagingPool = createdStagingPool;

            this.readinessTracker = new ChunkReadinessTracker(
                    level.getMinSection(),
                    level.getSectionsCount(),
                    mc.options.getEffectiveRenderDistance(),
                    LOGGER::warn);
            this.lastAppliedQuality = this.cfgLodBlockQuality;
            this.lastAppliedTurboMode = this.cfgTurboPreloadMode;
            this.lastStride4CrossChunkAllowed =
                    (readinessTracker.maskedRdChunks() + 4) < lastAppliedQuality.stride4MinDistanceChunks();
            this.coordinator = new LodTileMeshCoordinator(
                    regionStore::loadChunk,
                    stagingPool,
                    colorLookup,
                    workerPool,
                    () -> this.cfgLodBlockQuality,
                    readinessTracker::maskedRdChunks);
            if (adopted != null && !adopted.prebuiltMeshes().isEmpty()) {
                this.coordinator.ingestPrebuiltMeshes(adopted.prebuiltMeshes());
            }
            this.extractor = new LiveChunkSnapshotExtractor(workerPool, snapshot -> {
                regionStore.putDirtyChunk(snapshot);
                coordinator.markChunkDirty(snapshot.chunkX(), snapshot.chunkZ());
            });
            createdTurbo = new TurboLodPreloader(
                    regionStore,
                    extractor,
                    snapshot -> {
                        regionStore.putDirtyChunk(snapshot);
                        coordinator.markChunkDirty(snapshot.chunkX(), snapshot.chunkZ());
                    },
                    coordinator::markTileBatchDirty);
            if (adopted != null && adopted.sharedAnchors() != null && !adopted.sharedAnchors().isEmpty()) {
                createdTurbo.seedSharedAnchors(adopted.sharedAnchors());
                adopted.sharedAnchors().clear();
            }
            this.turboPreloader = createdTurbo;
            this.debouncer = new DirtyChunkDebouncer();
            this.renderer = new LodWorldRenderer();
        } catch (Throwable t) {
            if (createdTurbo != null) {
                createdTurbo.close();
            }
            if (createdRegionStore != null) {
                createdRegionStore.closeAsync();
            }
            if (createdWorkerPool != null) {
                createdWorkerPool.shutdownNow();
            }
            if (createdStagingPool != null) {
                createdStagingPool.close();
            }
            throw t;
        }
    }

    private void initializeAfterConstruction(Minecraft mc, ClientLevel overworldLevel) {
        LocalPlayer player = mc.player;
        int initCx = player != null ? player.chunkPosition().x : startupCenterCx;
        int initCz = player != null ? player.chunkPosition().z : startupCenterCz;
        readinessTracker.recenter(initCx, initCz);
        ChunkRenderReadinessBridge.attach(readinessTracker);
        if (!colorLookupPrebuilt) {
            colorLookup.rebuild(mc, overworldLevel, this::onColorsRebuilt);
        }
        seedLoadedChunks(mc, overworldLevel);
        // Kick off immediate startup mesh building for any remaining tiles while pre-built meshes blast into VRAM on Frame 1!
        coordinator.beginStartupBurst();
        coordinator.scheduleStartupRing(initCx, initCz, startupRadiusChunks, overworldLevel.getMinBuildHeight());
    }

    /**
     * Begins asynchronous direct-to-mesh horizon synthesis on {@code LevelEvent.Load(ServerLevel)} so a full 360°
     * landscape is already meshed and ready for Frame-1 GPU blast the moment the player enters the world.
     */
    public static void beginStartupPrewarm(Minecraft mc, ServerLevel overworld) {
        if (mc == null || overworld == null || overworld.dimension() != Level.OVERWORLD) {
            return;
        }
        if (!VovklodConfig.CLIENT.enableRendering.get()
                || !VovklodConfig.CLIENT.enableCapture.get()
                || VovklodConfig.CLIENT.turboPreloadMode.get() == TurboPreloadMode.OFF) {
            return;
        }
        int budgetMs = VovklodConfig.CLIENT.startupPreloadBudgetMs.get();
        if (budgetMs <= 0) {
            return;
        }
        Path root = overworld.getServer()
                .getWorldPath(LevelResource.ROOT)
                .normalize()
                .resolve("vovklod_cache/overworld");
        StartupLodPrewarmer.beginForOverworld(
                mc,
                overworld,
                root,
                VovklodConfig.CLIENT.maxCacheSizeMb.get(),
                VovklodConfig.CLIENT.lodRenderDistanceChunks.get(),
                VovklodConfig.CLIENT.turboPreloadRadiusChunks.get(),
                mc.options.getEffectiveRenderDistance(),
                VovklodConfig.CLIENT.lodBlockQuality.get(),
                budgetMs,
                PENDING_CLOSES.get(root),
                LOGGER::warn);
    }

    public static OverworldLodSession active() {
        return activeSession;
    }

    public ResourceKey<Level> dimension() {
        return dimension;
    }

    /**
     * Resolves an isolated per-dimension cache directory under {@code <world>/vovklod_cache/}.
     * Keeps {@code overworld} unchanged for full backward compatibility with existing caches.
     */
    public static Path resolveCacheRoot(Path worldRoot, ResourceKey<Level> dim) {
        return worldRoot.normalize().resolve("vovklod_cache").resolve(dimensionFolderName(dim));
    }

    /**
     * Resolves an isolated per-server, per-dimension client cache directory for remote multiplayer servers under
     * {@code <gameDir>/vovklod_cache/multiplayer/<sanitizedServer>/<dim>/}.
     */
    public static Path resolveMultiplayerCacheRoot(Path gameDir, String serverAddress, ResourceKey<Level> dim) {
        String raw = (serverAddress != null) ? serverAddress.trim().toLowerCase(java.util.Locale.ROOT) : "";
        String safeServer = raw.replaceAll("[^a-z0-9._-]", "_");
        while (safeServer.contains("..")) {
            safeServer = safeServer.replace("..", "_");
        }
        if (safeServer.isEmpty() || safeServer.equals(".") || safeServer.equals("_")) {
            safeServer = "remote_server";
        }
        if (safeServer.length() > 64) {
            safeServer = safeServer.substring(0, 64);
        }
        return gameDir.normalize()
                .resolve("vovklod_cache")
                .resolve("multiplayer")
                .resolve(safeServer)
                .resolve(dimensionFolderName(dim));
    }

    private static String dimensionFolderName(ResourceKey<Level> dim) {
        if (dim == null || dim.equals(Level.OVERWORLD)) {
            return "overworld";
        }
        if (dim.equals(Level.NETHER)) {
            return "the_nether";
        }
        if (dim.equals(Level.END)) {
            return "the_end";
        }
        ResourceLocation loc = dim.location();
        String safeNs = loc.getNamespace().replaceAll("[^a-zA-Z0-9._-]", "_");
        String safePath = loc.getPath().replaceAll("[^a-zA-Z0-9._-]", "_");
        return "dim_" + safeNs + "_" + safePath;
    }

    /**
     * Returns the extended {@code far} distance in blocks to report to Iris shaderpacks so their chunk-border fog
     * ({@code borderFog} / {@code FAR_FADE} / {@code EDGE_MIST}) moves out to the LOD horizon instead of obscuring
     * the boundary between loaded real chunks and VovKLod terrain.
     */
    public static int effectiveIrisShaderFarBlocks(int vanillaFarBlocks) {
        OverworldLodSession session = activeSession;
        if (session == null || session.closed) {
            return vanillaFarBlocks;
        }
        if (!session.cfgEnableRendering
                || !session.cfgEnableIrisCompat
                || !session.cfgDisableVanillaChunkFog
                || session.guards.isIrisSuspended()) {
            return vanillaFarBlocks;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || !mc.level.dimension().equals(session.dimension)) {
            return vanillaFarBlocks;
        }
        int lodFarBlocks = session.cfgLodRenderDistanceChunks * 16;
        return Math.max(vanillaFarBlocks, lodFarBlocks);
    }

    private void refreshConfigCache() {
        this.cfgEnableRendering = VovklodConfig.CLIENT.enableRendering.get();
        this.cfgEnableCapture = VovklodConfig.CLIENT.enableCapture.get();
        this.cfgEnableMultiplayer = VovklodConfig.CLIENT.enableMultiplayer.get();
        this.cfgEnableIrisCompat = VovklodConfig.CLIENT.enableIrisCompat.get();
        this.cfgDisableVanillaChunkFog = VovklodConfig.CLIENT.disableVanillaChunkFog.get();
        this.cfgLodRenderDistanceChunks = VovklodConfig.CLIENT.lodRenderDistanceChunks.get();
        this.cfgLodTextureDetail = VovklodConfig.CLIENT.lodTextureDetail.get().floatValue();
        this.cfgLodFogIntensity = VovklodConfig.CLIENT.lodFogIntensity.get().floatValue();
        this.cfgIrisShaderBrightness = VovklodConfig.CLIENT.irisShaderBrightness.get().floatValue();
        this.cfgLodBlockQuality = VovklodConfig.CLIENT.lodBlockQuality.get();
        this.cfgMaxCacheSizeMb = VovklodConfig.CLIENT.maxCacheSizeMb.get();
        this.cfgTurboPreloadMode = VovklodConfig.CLIENT.turboPreloadMode.get();
        this.cfgTurboPreloadRadiusChunks = VovklodConfig.CLIENT.turboPreloadRadiusChunks.get();
        this.cfgTurboPreloadConcurrency = VovklodConfig.CLIENT.turboPreloadConcurrency.get();
        this.cfgTurboPreloadMaxServerMspt = VovklodConfig.CLIENT.turboPreloadMaxServerMspt.get();
    }

    public static synchronized void openForOverworld(Minecraft mc, ClientLevel level) {
        openForLevel(mc, level);
    }

    public static synchronized void openForLevel(Minecraft mc, ClientLevel level) {
        if (mc == null || level == null) {
            return;
        }
        Path root;
        if (mc.isLocalServer()) {
            IntegratedServer server = mc.getSingleplayerServer();
            if (server == null) {
                return;
            }
            root = resolveCacheRoot(server.getWorldPath(LevelResource.ROOT), level.dimension());
        } else {
            if (!VovklodConfig.CLIENT.enableMultiplayer.get()) {
                IntegratedServerCheckNotice.warnRemoteOnce(mc);
                return;
            }
            ServerData serverData = mc.getCurrentServer();
            String serverId = (serverData != null && serverData.ip != null && !serverData.ip.isBlank())
                    ? serverData.ip
                    : "remote_server";
            root = resolveMultiplayerCacheRoot(mc.gameDirectory.toPath(), serverId, level.dimension());
        }
        if (activeSession != null) {
            closeActive(false);
        }
        OverworldLodSession session = new OverworldLodSession(mc, level, root);
        try {
            session.initializeAfterConstruction(mc, level);
        } catch (Throwable t) {
            session.shutdown(false);
            throw t;
        }
        activeSession = session;
    }

    public static synchronized void closeActive(boolean waitForFlush) {
        OverworldLodSession existing = activeSession;
        if (existing != null) {
            activeSession = null;
            existing.shutdown(waitForFlush);
        }
        if (waitForFlush) {
            awaitPendingCloses();
        }
    }

    /**
     * Waits (with a bounded timeout) for any in-flight async region flushes started by earlier {@code closeActive(false)}
     * calls so daemon write threads finish cleanly before process exit or server shutdown.
     */
    public static void awaitPendingCloses() {
        for (CompletableFuture<Void> fut : PENDING_CLOSES.values()) {
            if (fut != null && !fut.isDone()) {
                try {
                    fut.get(10L, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception ex) {
                    LOGGER.warn("Error awaiting pending VovKLod cache close: {}", ex.toString());
                }
            }
        }
    }

    public static void onClientBlockUpdated(int chunkX, int chunkZ) {
        OverworldLodSession session = activeSession;
        if (session != null && !session.closed && session.cfgEnableCapture && !session.purging.get()) {
            session.debouncer.markDirty(chunkX, chunkZ);
        }
    }

    public void onChunkLoaded(int cx, int cz) {
        if (!closed && isCaptureActive()) {
            extractor.onChunkLoaded(cx, cz);
        }
    }

    public void onChunkUnloaded(int cx, int cz) {
        onChunkUnloaded(null, null, cx, cz);
    }

    public void onChunkUnloaded(ClientLevel level, LevelChunk unloadingChunk, int cx, int cz) {
        if (!closed) {
            boolean wasDirty = debouncer.onChunkUnloaded(cx, cz, null);
            if (level != null && unloadingChunk != null && isCaptureActive() && !purging.get()) {
                if (wasDirty) {
                    // Capture dirty edits synchronously right before the chunk leaves ClientLevel
                    extractor.captureChunkNowSync(level, unloadingChunk);
                } else {
                    // Async-copy any uncaptured visited chunk before unload so fast flight never drops structures or terrain!
                    extractor.captureIfPendingBeforeUnloadAsync(level, unloadingChunk);
                }
            }
            extractor.onChunkUnloaded(cx, cz);
        }
    }

    public void onClientTick(Minecraft mc) {
        ClientLevel level = mc.level;
        if (closed || level == null) {
            return;
        }
        boolean isSessionDim = level.dimension().equals(this.dimension);
        LocalPlayer player = mc.player;
        int camCx = player != null ? player.chunkPosition().x : 0;
        int camCz = player != null ? player.chunkPosition().z : 0;
        int lodRd = this.cfgLodRenderDistanceChunks;

        if (isSessionDim) {
            int vanillaRd = mc.options.getEffectiveRenderDistance();
            readinessTracker.setMaskedRenderDistance(vanillaRd);
            if (readinessTracker.recenter(camCx, camCz)) {
                ChunkRenderReadinessBridge.replayInto(readinessTracker);
            }
            // Seal the immediate 5x5 chunks around the player ONLY if Sodium has actually committed sections for them
            // and the chunk isn't already fully sealed (fullSectionMask, e.g. 0x00FFFFFF for 24-section Overworld)
            if (player == null || player.getY() <= level.getMaxBuildHeight() + 16.0) {
                int nearRadius = Math.min(2, Math.max(0, vanillaRd - 1));
                int fullMask = readinessTracker.fullSectionMask();
                for (int dz = -nearRadius; dz <= nearRadius; dz++) {
                    for (int dx = -nearRadius; dx <= nearRadius; dx++) {
                        int cx = camCx + dx;
                        int cz = camCz + dz;
                        int mask = readinessTracker.getChunkMask(cx, cz);
                        if (mask != 0 && mask != fullMask
                                && level.getChunkSource().getChunkNow(cx, cz) != null) {
                            readinessTracker.onChunkCommitted(cx, cz);
                        }
                    }
                }
            }
            regionStore.updateActiveRadius(camCx, camCz, lodRd);
            if (coordinator.isStartupBurstActive()) {
                int burstCx = player != null ? camCx : startupCenterCx;
                int burstCz = player != null ? camCz : startupCenterCz;
                coordinator.scheduleStartupRing(burstCx, burstCz, startupRadiusChunks, level.getMinBuildHeight());
            }
        }

        if (!purging.get() && guards.isCaptureAllowed(isSessionDim, this.cfgEnableCapture)) {
            // Do not pass coordinator::markChunkDirty here: extractor's onSnapshotReady marks the tile dirty AFTER recapture!
            debouncer.tickFlush(extractor::markNeedsRecapture, null);
            extractor.drainOnClientTick(level, camCx, camCz, LiveChunkSnapshotExtractor.DEFAULT_TICK_BUDGET_NANOS);
            turboPreloader.tick(
                    mc.getSingleplayerServer(),
                    this.dimension,
                    camCx,
                    camCz,
                    mc.options.getEffectiveRenderDistance(),
                    lodRd,
                    effectiveTurboMode(),
                    this.cfgTurboPreloadRadiusChunks,
                    this.cfgTurboPreloadConcurrency,
                    this.cfgTurboPreloadMaxServerMspt);
        }

        LodBlockQuality currentQuality = this.cfgLodBlockQuality;
        boolean stride4CrossChunkAllowed =
                (readinessTracker.maskedRdChunks() + 4) < currentQuality.stride4MinDistanceChunks();
        if (currentQuality != lastAppliedQuality) {
            lastAppliedQuality = currentQuality;
            lastStride4CrossChunkAllowed = stride4CrossChunkAllowed;
            coordinator.invalidateAllGpuTiles();
        } else if (lastStride4CrossChunkAllowed && !stride4CrossChunkAllowed) {
            // Vanilla render distance increased into stride=4 territory: rebuild stride=4 tiles with per-chunk masking
            lastStride4CrossChunkAllowed = false;
            coordinator.invalidateAllGpuTiles();
        } else {
            lastStride4CrossChunkAllowed = stride4CrossChunkAllowed;
        }

        guards.evaluateRenderingAllowed(
                isSessionDim,
                this.cfgEnableRendering,
                this.cfgEnableIrisCompat,
                this::suspendRenderingOnClientThread);
    }

    public void onRenderLevelStage(RenderLevelStageEvent event) {
        if (closed) {
            return;
        }
        // Early-exit BEFORE guards/config/Iris checks: NeoForge fires ~11 stages per frame and we only ever use 2!
        RenderLevelStageEvent.Stage stage = event.getStage();
        if (stage != RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS
                && stage != RenderLevelStageEvent.Stage.AFTER_LEVEL) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) {
            return;
        }
        boolean allowIrisCompat = this.cfgEnableIrisCompat;
        boolean irisActive = allowIrisCompat && guards.isIrisShaderActive();
        if (!irisActive && stage != RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) {
            return;
        }
        if (irisActive && IrisCompatBridge.isRenderingShadowPass()) {
            return;
        }
        boolean isSessionDim = level.dimension().equals(this.dimension);
        if (!guards.evaluateRenderingAllowed(
                isSessionDim,
                this.cfgEnableRendering,
                allowIrisCompat,
                this::suspendRenderingOnClientThread)) {
            return;
        }
        float detailStrength = this.cfgLodTextureDetail * this.cfgLodBlockQuality.textureDetailScale();
        float fogIntensity = this.cfgLodFogIntensity;
        float irisBrightness = this.cfgIrisShaderBrightness;
        float sunPathRotationDeg = (irisActive && stage == RenderLevelStageEvent.Stage.AFTER_LEVEL)
                ? IrisCompatBridge.getSunPathRotation()
                : 0.0f;
        renderer.renderLevel(
                event,
                level,
                this.cfgLodRenderDistanceChunks,
                detailStrength,
                fogIntensity,
                irisActive,
                irisBrightness,
                sunPathRotationDeg,
                colorLookup,
                readinessTracker,
                coordinator);
    }

    public void onRenderFog(ViewportEvent.RenderFog event) {
        if (closed || !this.cfgDisableVanillaChunkFog
                || !this.cfgEnableRendering
                || guards.isIrisSuspended()) {
            return;
        }
        if (event.getMode() != FogRenderer.FogMode.FOG_TERRAIN || event.getType() != FogType.NONE) {
            return;
        }
        // Preserve Blindness / Darkness / extreme close fog effects (< 48 blocks)
        if (event.getFarPlaneDistance() < 48.0f) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || !mc.level.dimension().equals(this.dimension)) {
            return;
        }
        float pushedFar = Math.max(
                event.getFarPlaneDistance(),
                this.cfgLodRenderDistanceChunks * 16.0f * 1.25f);
        event.setNearPlaneDistance(pushedFar * 0.90f);
        event.setFarPlaneDistance(pushedFar);
        event.setCanceled(true);
    }

    public void onResourcePackReload(Minecraft mc) {
        ClientLevel level = mc.level;
        if (!closed && level != null) {
            colorLookup.rebuild(mc, level, this::onColorsRebuilt);
        }
    }

    public void onConfigChanged(Minecraft mc) {
        if (closed) {
            return;
        }
        refreshConfigCache();
        regionStore.setMaxCacheSizeMb(this.cfgMaxCacheSizeMb);
        LodBlockQuality currentQuality = this.cfgLodBlockQuality;
        boolean stride4CrossChunkAllowed =
                (readinessTracker.maskedRdChunks() + 4) < currentQuality.stride4MinDistanceChunks();
        if (currentQuality != lastAppliedQuality) {
            lastAppliedQuality = currentQuality;
            lastStride4CrossChunkAllowed = stride4CrossChunkAllowed;
            coordinator.invalidateAllGpuTiles();
        } else if (lastStride4CrossChunkAllowed && !stride4CrossChunkAllowed) {
            // Vanilla render distance increased into stride=4 territory: rebuild stride=4 tiles with per-chunk masking
            lastStride4CrossChunkAllowed = false;
            coordinator.invalidateAllGpuTiles();
        } else {
            lastStride4CrossChunkAllowed = stride4CrossChunkAllowed;
        }
        TurboPreloadMode cfgMode = this.cfgTurboPreloadMode;
        // Preserve /lod turbo runtime override unless the user explicitly changed turboPreloadMode in config
        if (cfgMode != lastAppliedTurboMode) {
            lastAppliedTurboMode = cfgMode;
            this.runtimeTurboModeOverride = null;
            turboPreloader.reset();
        }
        if (!this.cfgEnableCapture) {
            debouncer.clear();
        }
        boolean isSessionDim = mc.level != null && mc.level.dimension().equals(this.dimension);
        guards.evaluateRenderingAllowed(
                isSessionDim,
                this.cfgEnableRendering,
                this.cfgEnableIrisCompat,
                this::suspendRenderingOnClientThread);
    }

    public boolean toggleDebugOverlay() {
        return renderer.toggleDebugOverlay();
    }

    public void setTurboModeOverride(TurboPreloadMode mode) {
        this.runtimeTurboModeOverride = mode;
        if (mode != null && mode != TurboPreloadMode.OFF) {
            turboPreloader.reset();
        }
    }

    public TurboPreloadMode effectiveTurboMode() {
        TurboPreloadMode override = this.runtimeTurboModeOverride;
        return override != null ? override : this.cfgTurboPreloadMode;
    }

    public CompletableFuture<Void> purgeCacheAndReseed(Minecraft mc) {
        if (closed || !purging.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(null);
        }
        debouncer.clear();
        turboPreloader.reset();
        coordinator.invalidateAllGpuTiles();
        extractor.resetTracking();
        mc.execute(() -> {
            if (!closed) {
                renderer.clearGpuResources();
            }
        });
        return regionStore.purgeAll().whenComplete((ignored, err) -> mc.execute(() -> {
            purging.set(false);
            if (!closed && mc.level != null && mc.level.dimension().equals(this.dimension)) {
                coordinator.invalidateAllGpuTiles();
                turboPreloader.reset();
                seedLoadedChunks(mc, mc.level);
            }
        }));
    }

    public DebugStats snapshotStats() {
        return new DebugStats(
                renderer.residentTileCount(),
                renderer.lastVisibleTiles(),
                renderer.vramAllocatedBytes() / (1024.0 * 1024.0),
                stagingPool.stagingOffheapBytes() / (1024.0 * 1024.0),
                renderer.lastDrawCalls(),
                ChunkReadinessTracker.WINDOW_SIDE,
                extractor.burstUnloadDrops(),
                guards.isIrisSuspended(),
                turboPreloader.generatedCount(),
                turboPreloader.inFlightCount());
    }

    public String crashSummary() {
        DebugStats s = snapshotStats();
        return "tiles=" + s.residentTiles()
                + ", visible=" + s.visibleTiles()
                + ", vramMb=" + String.format("%.2f", s.vramMb())
                + ", stagingMb=" + String.format("%.2f", s.stagingMb())
                + ", drawCalls=" + s.drawCalls()
                + ", maskedWindow=" + s.maskedWindowSide() + "x" + s.maskedWindowSide()
                + ", burstDrops=" + s.burstUnloadDrops()
                + ", turboGen=" + s.turboGenerated()
                + ", irisSuspended=" + s.irisSuspended();
    }

    private boolean isCaptureActive() {
        Minecraft mc = Minecraft.getInstance();
        boolean isSessionDim = mc.level != null && mc.level.dimension().equals(this.dimension);
        return guards.isCaptureAllowed(isSessionDim, this.cfgEnableCapture);
    }

    private void onColorsRebuilt() {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (!closed) {
                renderer.clearGpuResources();
                coordinator.invalidateAllGpuTiles();
            }
        });
    }

    private void suspendRenderingOnClientThread() {
        renderer.clearGpuResources();
        coordinator.invalidateAllGpuTiles();
    }

    private void seedLoadedChunks(Minecraft mc, ClientLevel level) {
        if (!isCaptureActive()) {
            return;
        }
        LocalPlayer player = mc.player;
        int camCx = player != null ? player.chunkPosition().x : 0;
        int camCz = player != null ? player.chunkPosition().z : 0;
        int rd = mc.options.getEffectiveRenderDistance();

        for (int cz = camCz - rd; cz <= camCz + rd; cz++) {
            for (int cx = camCx - rd; cx <= camCx + rd; cx++) {
                LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk != null) {
                    extractor.onChunkLoaded(cx, cz);
                }
            }
        }
    }

    private void shutdown(boolean waitForFlush) {
        if (closed) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level != null && level.dimension().equals(this.dimension) && this.cfgEnableCapture && !purging.get()) {
            // Synchronously snapshot pending debounced player edits BEFORE marking extractor/store closed!
            debouncer.flushAllSync(extractor::markNeedsRecapture);
            extractor.drainPendingSync(level);
        } else {
            debouncer.clear();
        }

        closed = true;
        turboPreloader.close();
        ChunkRenderReadinessBridge.detach(readinessTracker);
        extractor.close();
        coordinator.close();
        renderer.close();

        CompletableFuture<Void> storeCloseFut = regionStore.closeAsync();
        CompletableFuture<Void> fullCloseFut = storeCloseFut.handle((ignored, err) -> {
            workerPool.shutdown();
            try {
                if (!workerPool.awaitTermination(3L, TimeUnit.SECONDS)) {
                    workerPool.shutdownNow();
                    workerPool.awaitTermination(1L, TimeUnit.SECONDS);
                }
            } catch (InterruptedException ie) {
                workerPool.shutdownNow();
                Thread.currentThread().interrupt();
            }
            // Final drain AFTER all workers have exited so zero off-heap DirectStagingPool slots can leak!
            coordinator.drainPendingUploadsOnShutdown();
            stagingPool.close();
            return null;
        });
        PENDING_CLOSES.put(cacheRoot, fullCloseFut);
        fullCloseFut.whenComplete((ignored, err) -> PENDING_CLOSES.remove(cacheRoot, fullCloseFut));
        if (waitForFlush) {
            try {
                fullCloseFut.get(10L, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception ex) {
                LOGGER.warn("Error awaiting VovKLod cache flush on shutdown: {}", ex.toString());
            }
        }
    }

    @Override
    public void close() {
        shutdown(true);
    }

    private static void notifyOnce(Minecraft mc, String key) {
        LOGGER.warn(Component.translatable(key).getString());
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.displayClientMessage(Component.translatable(key), false);
            }
        });
    }

    private static void notifyRaw(Minecraft mc, String key, String arg) {
        LOGGER.warn(Component.translatable(key, arg).getString());
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.displayClientMessage(Component.translatable(key, arg), false);
            }
        });
    }

    private static final class IntegratedServerCheckNotice {
        private static boolean warnedRemote;

        private static void warnRemoteOnce(Minecraft mc) {
            if (!warnedRemote) {
                warnedRemote = true;
                notifyOnce(mc, "vovklod.notice.multiplayer_disabled");
            }
        }
    }
}
