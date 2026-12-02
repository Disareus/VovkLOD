package com.disareus.vovklod.platform;

import com.disareus.vovklod.core.mesh.LodBlockQuality;
import com.disareus.vovklod.core.readiness.ChunkReadinessTracker;
import com.disareus.vovklod.platform.iris.IrisCompatBridge;
import com.disareus.vovklod.platform.sodium.ChunkRenderReadinessBridge;
import com.disareus.vovklod.producer.DirtyChunkDebouncer;
import com.disareus.vovklod.producer.LiveChunkSnapshotExtractor;
import com.disareus.vovklod.producer.TurboLodPreloader;
import com.disareus.vovklod.render.LodTileMeshCoordinator;
import com.disareus.vovklod.render.LodWorldRenderer;
import com.disareus.vovklod.render.color.ClientColorLookup;
import com.disareus.vovklod.render.memory.DirectStagingPool;
import com.disareus.vovklod.storage.LodRegionStore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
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
    private volatile boolean cfgEnableIrisCompat;
    private volatile boolean cfgDisableVanillaChunkFog;
    private volatile int cfgLodRenderDistanceChunks;
    private volatile float cfgLodTextureDetail;
    private volatile float cfgLodFogIntensity;
    private volatile float cfgIrisShaderBrightness;
    private volatile LodBlockQuality cfgLodBlockQuality;

    private volatile LodBlockQuality lastAppliedQuality;
    private volatile TurboPreloadMode lastAppliedTurboMode;
    private volatile TurboPreloadMode runtimeTurboModeOverride;
    private boolean lastStride4CrossChunkAllowed;
    private volatile boolean purging;
    private volatile boolean closed;

    private OverworldLodSession(Minecraft mc, ClientLevel overworldLevel, Path cacheRoot) {
        this.cacheRoot = cacheRoot;
        this.irisModLoaded = ModList.get().isLoaded("iris");
        this.guards = new RuntimeSafetyGuards(
                mc::isLocalServer,
                () -> this.irisModLoaded,
                RuntimeSafetyGuards::queryIrisShaderActive,
                key -> notifyOnce(mc, key));
        refreshConfigCache();

        int workerCount = Math.max(2, Math.min(3, Runtime.getRuntime().availableProcessors() / 3));
        AtomicInteger workerIdx = new AtomicInteger(1);
        this.workerPool = Executors.newFixedThreadPool(workerCount, r -> {
            Thread t = new Thread(r, "vovklod-worker-" + workerIdx.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });

        CompletableFuture<Void> priorClose = PENDING_CLOSES.get(cacheRoot);
        this.regionStore = new LodRegionStore(
                cacheRoot,
                VovklodConfig.CLIENT.maxCacheSizeMb.get(),
                priorClose,
                LOGGER::warn,
                softCapMsg -> notifyRaw(mc, "vovklod.notice.quota_softcap",
                        String.valueOf(VovklodConfig.CLIENT.maxCacheSizeMb.get())));

        // 12-byte vertices + shared static Quad IBO: 2 MB/slot holds 43,690 quads/tile at only ~8 MB total off-heap!
        this.stagingPool = new DirectStagingPool(4, 2 * 1024 * 1024, 4 * 1024);
        this.colorLookup = new ClientColorLookup();
        this.readinessTracker = new ChunkReadinessTracker(
                overworldLevel.getMinSection(),
                overworldLevel.getSectionsCount(),
                mc.options.getEffectiveRenderDistance(),
                LOGGER::warn);
        this.lastAppliedQuality = VovklodConfig.CLIENT.lodBlockQuality.get();
        this.lastAppliedTurboMode = VovklodConfig.CLIENT.turboPreloadMode.get();
        this.lastStride4CrossChunkAllowed =
                (readinessTracker.maskedRdChunks() + 4) < lastAppliedQuality.stride4MinDistanceChunks();
        this.coordinator = new LodTileMeshCoordinator(
                regionStore::loadChunk,
                stagingPool,
                colorLookup,
                workerPool,
                VovklodConfig.CLIENT.lodBlockQuality::get,
                readinessTracker::maskedRdChunks);
        this.extractor = new LiveChunkSnapshotExtractor(workerPool, snapshot -> {
            regionStore.putDirtyChunk(snapshot);
            coordinator.markChunkDirty(snapshot.chunkX(), snapshot.chunkZ());
        });
        this.turboPreloader = new TurboLodPreloader(
                regionStore,
                extractor,
                snapshot -> {
                    regionStore.putDirtyChunk(snapshot);
                    coordinator.markChunkDirty(snapshot.chunkX(), snapshot.chunkZ());
                },
                coordinator::markTileBatchDirty);
        this.debouncer = new DirtyChunkDebouncer();
        this.renderer = new LodWorldRenderer();
    }

    private void initializeAfterConstruction(Minecraft mc, ClientLevel overworldLevel) {
        LocalPlayer player = mc.player;
        int initCx = player != null ? player.chunkPosition().x : 0;
        int initCz = player != null ? player.chunkPosition().z : 0;
        readinessTracker.recenter(initCx, initCz);
        ChunkRenderReadinessBridge.attach(readinessTracker);
        colorLookup.rebuild(mc, overworldLevel, this::onColorsRebuilt);
        seedLoadedChunks(mc, overworldLevel);
    }

    public static OverworldLodSession active() {
        return activeSession;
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
        if (mc.level == null || mc.level.dimension() != Level.OVERWORLD) {
            return vanillaFarBlocks;
        }
        int lodFarBlocks = session.cfgLodRenderDistanceChunks * 16;
        return Math.max(vanillaFarBlocks, lodFarBlocks);
    }

    private void refreshConfigCache() {
        this.cfgEnableRendering = VovklodConfig.CLIENT.enableRendering.get();
        this.cfgEnableCapture = VovklodConfig.CLIENT.enableCapture.get();
        this.cfgEnableIrisCompat = VovklodConfig.CLIENT.enableIrisCompat.get();
        this.cfgDisableVanillaChunkFog = VovklodConfig.CLIENT.disableVanillaChunkFog.get();
        this.cfgLodRenderDistanceChunks = VovklodConfig.CLIENT.lodRenderDistanceChunks.get();
        this.cfgLodTextureDetail = VovklodConfig.CLIENT.lodTextureDetail.get().floatValue();
        this.cfgLodFogIntensity = VovklodConfig.CLIENT.lodFogIntensity.get().floatValue();
        this.cfgIrisShaderBrightness = VovklodConfig.CLIENT.irisShaderBrightness.get().floatValue();
        this.cfgLodBlockQuality = VovklodConfig.CLIENT.lodBlockQuality.get();
    }

    public static synchronized void openForOverworld(Minecraft mc, ClientLevel level) {
        if (mc == null || level == null || level.dimension() != Level.OVERWORLD) {
            return;
        }
        if (!mc.isLocalServer()) {
            IntegratedServerCheckNotice.warnRemoteOnce(mc);
            return;
        }
        IntegratedServer server = mc.getSingleplayerServer();
        if (server == null) {
            return;
        }
        if (activeSession != null) {
            closeActive(false);
        }
        Path root = server.getWorldPath(LevelResource.ROOT).normalize().resolve("vovklod_cache/overworld");
        OverworldLodSession session = new OverworldLodSession(mc, level, root);
        session.initializeAfterConstruction(mc, level);
        activeSession = session;
    }

    public static synchronized void closeActive(boolean waitForFlush) {
        OverworldLodSession existing = activeSession;
        if (existing != null) {
            activeSession = null;
            existing.shutdown(waitForFlush);
        }
    }

    public static void onClientBlockUpdated(int chunkX, int chunkZ) {
        OverworldLodSession session = activeSession;
        if (session != null && !session.closed) {
            session.debouncer.markDirty(chunkX, chunkZ);
        }
    }

    public void onChunkLoaded(int cx, int cz) {
        if (!closed && isCaptureActive()) {
            extractor.onChunkLoaded(cx, cz);
        }
    }

    public void onChunkUnloaded(int cx, int cz) {
        if (!closed) {
            debouncer.onChunkUnloaded(cx, cz, extractor::markNeedsRecapture);
            extractor.onChunkUnloaded(cx, cz);
        }
    }

    public void onClientTick(Minecraft mc) {
        ClientLevel level = mc.level;
        if (closed || level == null) {
            return;
        }
        refreshConfigCache();
        boolean isOverworld = level.dimension() == Level.OVERWORLD;
        LocalPlayer player = mc.player;
        int camCx = player != null ? player.chunkPosition().x : 0;
        int camCz = player != null ? player.chunkPosition().z : 0;
        int lodRd = this.cfgLodRenderDistanceChunks;

        if (isOverworld) {
            int vanillaRd = mc.options.getEffectiveRenderDistance();
            readinessTracker.setMaskedRenderDistance(vanillaRd);
            if (readinessTracker.recenter(camCx, camCz)) {
                ChunkRenderReadinessBridge.replayInto(readinessTracker);
            }
            // Seal the immediate 5x5 chunks around the player ONLY if Sodium has actually committed sections for them
            // and the player is within build-height range (prevents punching holes when flying high or loading chunks)
            if (player == null || player.getY() <= level.getMaxBuildHeight() + 16.0) {
                int nearRadius = Math.min(2, Math.max(0, vanillaRd - 1));
                for (int dz = -nearRadius; dz <= nearRadius; dz++) {
                    for (int dx = -nearRadius; dx <= nearRadius; dx++) {
                        int cx = camCx + dx;
                        int cz = camCz + dz;
                        if (readinessTracker.getChunkMask(cx, cz) != 0
                                && level.getChunkSource().getChunkNow(cx, cz) != null) {
                            readinessTracker.onChunkCommitted(cx, cz);
                        }
                    }
                }
            }
            regionStore.updateActiveRadius(camCx, camCz, lodRd);
        }

        if (!purging && guards.isCaptureAllowed(isOverworld, this.cfgEnableCapture)) {
            debouncer.tickFlush(extractor::markNeedsRecapture, coordinator::markChunkDirty);
            extractor.drainOnClientTick(level, camCx, camCz, LiveChunkSnapshotExtractor.DEFAULT_TICK_BUDGET_NANOS);
            turboPreloader.tick(
                    mc.getSingleplayerServer(),
                    camCx,
                    camCz,
                    mc.options.getEffectiveRenderDistance(),
                    lodRd,
                    effectiveTurboMode(),
                    VovklodConfig.CLIENT.turboPreloadRadiusChunks.get(),
                    VovklodConfig.CLIENT.turboPreloadConcurrency.get(),
                    VovklodConfig.CLIENT.turboPreloadMaxServerMspt.get());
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
                isOverworld,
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
        boolean isOverworld = level.dimension() == Level.OVERWORLD;
        boolean allowIrisCompat = this.cfgEnableIrisCompat;
        if (!guards.evaluateRenderingAllowed(
                isOverworld,
                this.cfgEnableRendering,
                allowIrisCompat,
                this::suspendRenderingOnClientThread)) {
            return;
        }
        boolean irisActive = allowIrisCompat && guards.isIrisShaderActive();
        if (!irisActive && stage != RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) {
            return;
        }
        if (irisActive && IrisCompatBridge.isRenderingShadowPass()) {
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
        if (mc.level == null || mc.level.dimension() != Level.OVERWORLD) {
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
        TurboPreloadMode cfgMode = VovklodConfig.CLIENT.turboPreloadMode.get();
        this.runtimeTurboModeOverride = null;
        if (cfgMode != lastAppliedTurboMode) {
            lastAppliedTurboMode = cfgMode;
            turboPreloader.reset();
        }
        boolean isOverworld = mc.level != null && mc.level.dimension() == Level.OVERWORLD;
        guards.evaluateRenderingAllowed(
                isOverworld,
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
        return override != null ? override : VovklodConfig.CLIENT.turboPreloadMode.get();
    }

    public CompletableFuture<Void> purgeCacheAndReseed(Minecraft mc) {
        if (closed) {
            return CompletableFuture.completedFuture(null);
        }
        purging = true;
        turboPreloader.reset();
        coordinator.invalidateAllGpuTiles();
        extractor.resetTracking();
        mc.execute(renderer::clearGpuResources);
        return regionStore.purgeAll().whenComplete((ignored, err) -> mc.execute(() -> {
            purging = false;
            if (!closed && mc.level != null && mc.level.dimension() == Level.OVERWORLD) {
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
        boolean isOverworld = mc.level != null && mc.level.dimension() == Level.OVERWORLD;
        return guards.isCaptureAllowed(isOverworld, VovklodConfig.CLIENT.enableCapture.get());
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
        if (level != null && level.dimension() == Level.OVERWORLD) {
            // Snapshot pending debounced edits synchronously before ClientLevel unloads
            debouncer.flushAllSync(extractor::markNeedsRecapture);
            int camCx = mc.player != null ? mc.player.chunkPosition().x : 0;
            int camCz = mc.player != null ? mc.player.chunkPosition().z : 0;
            extractor.drainOnClientTick(level, camCx, camCz, Long.MAX_VALUE / 4L);
        }

        closed = true;
        turboPreloader.close();
        ChunkRenderReadinessBridge.detach(readinessTracker);
        extractor.close();
        coordinator.close();
        renderer.close();

        CompletableFuture<Void> closeFut = regionStore.closeAsync();
        PENDING_CLOSES.put(cacheRoot, closeFut);
        closeFut.whenComplete((ignored, err) -> {
            workerPool.shutdown();
            stagingPool.close();
            PENDING_CLOSES.remove(cacheRoot, closeFut);
        });
        if (waitForFlush) {
            closeFut.join();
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
