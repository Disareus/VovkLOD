package com.disareus.vovklod.platform;

import com.disareus.vovklod.core.readiness.ChunkReadinessTracker;
import com.disareus.vovklod.platform.iris.IrisCompatBridge;
import com.disareus.vovklod.platform.sodium.ChunkRenderReadinessBridge;
import com.disareus.vovklod.storage.LodRegionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeSafetyGuardsTest {

    @Test
    void guardsHandleRemoteServersDimensionsIrisToggleAndCaptureIndependence() {
        AtomicBoolean localServer = new AtomicBoolean(true);
        AtomicBoolean irisLoaded = new AtomicBoolean(true);
        AtomicBoolean irisActive = new AtomicBoolean(false);
        List<String> warnings = new ArrayList<>();
        AtomicInteger vramPurges = new AtomicInteger();

        RuntimeSafetyGuards guards = new RuntimeSafetyGuards(
                localServer::get, irisLoaded::get, irisActive::get, warnings::add);

        // Singleplayer Overworld allows both capture and rendering
        assertTrue(guards.isCaptureAllowed(true, true));
        assertTrue(guards.evaluateRenderingAllowed(true, true, vramPurges::incrementAndGet));

        // Non-Overworld (Nether/End) disables both without remote notice
        assertFalse(guards.isCaptureAllowed(false, true));
        assertFalse(guards.evaluateRenderingAllowed(false, true, vramPurges::incrementAndGet));
        assertTrue(warnings.isEmpty());

        // Iris turns ON mid-session -> frees VRAM once, logs notice once, but capture remains active
        irisActive.set(true);
        assertFalse(guards.evaluateRenderingAllowed(true, true, vramPurges::incrementAndGet));
        assertFalse(guards.evaluateRenderingAllowed(true, true, vramPurges::incrementAndGet));
        assertEquals(1, vramPurges.get());
        assertEquals(List.of("vovklod.notice.iris_disabled"), warnings);
        assertTrue(guards.isCaptureAllowed(true, true));
        assertTrue(guards.isIrisSuspended());

        // Iris turns OFF -> rendering resumes cleanly; another ON cycle purges VRAM again without duplicate warning spam
        irisActive.set(false);
        assertTrue(guards.evaluateRenderingAllowed(true, true, vramPurges::incrementAndGet));
        assertFalse(guards.isIrisSuspended());
        irisActive.set(true);
        assertFalse(guards.evaluateRenderingAllowed(true, true, vramPurges::incrementAndGet));
        assertEquals(2, vramPurges.get());
        assertEquals(1, warnings.size());

        // Remote multiplayer disables both with one-time notice
        localServer.set(false);
        assertFalse(guards.isCaptureAllowed(true, true));
        assertFalse(guards.evaluateRenderingAllowed(true, true, vramPurges::incrementAndGet));
        assertTrue(warnings.contains("vovklod.notice.multiplayer_disabled"));
    }

    @Test
    void irisCompatModeAllowsShaderRenderingWithoutPurgeAndFallsBackWhenDisabled() {
        AtomicBoolean irisLoaded = new AtomicBoolean(true);
        AtomicBoolean irisActive = new AtomicBoolean(true);
        List<String> warnings = new ArrayList<>();
        AtomicInteger vramPurges = new AtomicInteger();

        RuntimeSafetyGuards guards = new RuntimeSafetyGuards(
                () -> true, irisLoaded::get, irisActive::get, warnings::add);

        // When enableIrisCompat is true, active Iris shaders keep LOD rendering alive with zero VRAM purge
        assertTrue(guards.isIrisShaderActive());
        assertTrue(guards.evaluateRenderingAllowed(true, true, true, vramPurges::incrementAndGet));
        assertFalse(guards.isIrisSuspended());
        assertEquals(0, vramPurges.get());
        assertTrue(warnings.isEmpty());

        // Switching enableIrisCompat to false while shaders are active suspends rendering safely once
        assertFalse(guards.evaluateRenderingAllowed(true, true, false, vramPurges::incrementAndGet));
        assertTrue(guards.isIrisSuspended());
        assertEquals(1, vramPurges.get());
        assertEquals(List.of("vovklod.notice.iris_disabled"), warnings);

        // Re-enabling Iris compat resumes immediately without restarting
        assertTrue(guards.evaluateRenderingAllowed(true, true, true, vramPurges::incrementAndGet));
        assertFalse(guards.isIrisSuspended());

        // Reflection bridge degrades gracefully when Iris is absent on the test classpath
        assertFalse(IrisCompatBridge.isApiAvailable());
        assertFalse(IrisCompatBridge.isShaderPackInUse());
        assertFalse(IrisCompatBridge.isRenderingShadowPass());
        assertEquals(0.0f, IrisCompatBridge.getSunPathRotation());
        assertEquals("", IrisCompatBridge.getCurrentPackName());
    }

    @Test
    void bridgeResetsOnDestroyAndStoreSerializesPriorClose(@TempDir Path tempDir) throws Exception {
        // Ensure clean bridge state before testing pre-attach replay
        ChunkRenderReadinessBridge.onRendererReset();

        // Simulate Sodium committing chunks (2+ sections) BEFORE OverworldLodSession attaches its tracker
        ChunkRenderReadinessBridge.onSectionCommitted(2, 3, -3);
        ChunkRenderReadinessBridge.onSectionCommitted(2, 4, -3);
        ChunkRenderReadinessBridge.onSectionCommitted(5, 0, 5);
        ChunkRenderReadinessBridge.onSectionCommitted(5, 1, 5);
        ChunkRenderReadinessBridge.onChunkUnloaded(5, 5);

        ChunkReadinessTracker tracker = new ChunkReadinessTracker(-4, 24, 16);
        tracker.recenter(0, 0);
        ChunkRenderReadinessBridge.attach(tracker);
        try {
            // Chunk (2, -3) was replayed with exact per-section bits for sections 3 & 4 (+1 above -> indices 7, 8, 9); (5, 5) was unloaded
            int expectedReplayMask = (1 << 7) | (1 << 8) | (1 << 9);
            assertEquals(expectedReplayMask, tracker.getChunkMask(2, -3));
            assertEquals(0, tracker.getChunkMask(5, 5));

            // Exact per-section masking never masks unbuilt sections below (prevents missing valleys under mountaintops)
            ChunkRenderReadinessBridge.onSectionCommitted(0, 0, 0);
            int expectedSingle = (1 << 4) | (1 << 5);
            assertEquals(expectedSingle, tracker.getChunkMask(0, 0));
            ChunkRenderReadinessBridge.onSectionCommitted(0, 1, 0);
            int expectedDouble = (1 << 4) | (1 << 5) | (1 << 6);
            assertEquals(expectedDouble, tracker.getChunkMask(0, 0));
            assertEquals(0, tracker.getChunkMask(0, 0) & (1 << 0), "Unbuilt deep section below must remain unmasked");

            // Simulate teleport clearing readiness window, then replaying already-committed sections in new window
            ChunkRenderReadinessBridge.onSectionCommitted(500, 0, -500);
            ChunkRenderReadinessBridge.onSectionCommitted(500, 1, -500);
            assertTrue(tracker.recenter(500, -500));
            assertEquals(0, tracker.getChunkMask(500, -500));
            ChunkRenderReadinessBridge.replayInto(tracker);
            assertEquals(expectedDouble, tracker.getChunkMask(500, -500));

            ChunkRenderReadinessBridge.onRendererReset();
            assertEquals(0, tracker.getChunkMask(0, 0));
            assertEquals(0, tracker.getChunkMask(2, -3));
            assertEquals(0, tracker.getChunkMask(500, -500));
        } finally {
            ChunkRenderReadinessBridge.detach(tracker);
        }

        // Simulate rapid dimension exit + Overworld reopen awaiting prior store closeFuture
        LodRegionStore first = new LodRegionStore(tempDir, 64);
        CompletableFuture<Void> closing = first.closeAsync();
        try (LodRegionStore second = new LodRegionStore(tempDir, 64, closing, null, null)) {
            assertTrue(closing.isDone());
            assertEquals(0, second.dirtyChunkCount());
        }
    }

    @Test
    void turboPreloadModesDefaultToOffAndScaleIntensityMonotonically() {
        assertEquals(TurboPreloadMode.OFF, VovklodConfig.CLIENT.turboPreloadMode.getDefault(),
                "Turbo LOD preloader must default to OFF");
        assertFalse(TurboPreloadMode.OFF.isEnabled());
        assertFalse(TurboPreloadMode.OFF.usesServerFeatures());

        assertTrue(TurboPreloadMode.LOW.isEnabled());
        assertFalse(TurboPreloadMode.LOW.usesServerFeatures());
        assertTrue(TurboPreloadMode.LOW.usesStructureHunt(),
                "Even LOW turbo mode must hunt visible surface structures so villages/castles appear from afar");
        assertTrue(TurboPreloadMode.MEDIUM.usesServerFeatures());
        assertTrue(TurboPreloadMode.HIGH.usesServerFeatures());
        assertTrue(TurboPreloadMode.EXTREME.usesServerFeatures());

        assertTrue(TurboPreloadMode.LOW.maxNoiseBatches() < TurboPreloadMode.MEDIUM.maxNoiseBatches());
        assertTrue(TurboPreloadMode.MEDIUM.maxNoiseBatches() < TurboPreloadMode.HIGH.maxNoiseBatches());
        assertTrue(TurboPreloadMode.HIGH.maxNoiseBatches() < TurboPreloadMode.EXTREME.maxNoiseBatches());

        assertTrue(TurboPreloadMode.MEDIUM.featuresMaxRadiusChunks() < TurboPreloadMode.HIGH.featuresMaxRadiusChunks());
        assertTrue(TurboPreloadMode.HIGH.featuresMaxRadiusChunks() < TurboPreloadMode.EXTREME.featuresMaxRadiusChunks());

        assertEquals(4, TurboPreloadMode.EXTREME.selectAnchorStep(40));
        assertEquals(1, TurboPreloadMode.EXTREME.selectFillStep(40));
        assertEquals(4, TurboPreloadMode.LOW.selectAnchorStep(16));
        assertEquals(8, TurboPreloadMode.LOW.selectAnchorStep(24));
        assertEquals(2, TurboPreloadMode.HIGH.selectFillStep(512),
                "HIGH/EXTREME Turbo modes must keep fillStep <= 2 out to 512 chunks so blocks never turn into 4x4 stairs");
    }

    @Test
    void resolveCacheRootIsolatesOverworldNetherEndAndCustomDimensions(@TempDir Path worldRoot) {
        assertEquals(
                worldRoot.normalize().resolve("vovklod_cache/overworld"),
                OverworldLodSession.resolveCacheRoot(worldRoot, net.minecraft.world.level.Level.OVERWORLD));
        assertEquals(
                worldRoot.normalize().resolve("vovklod_cache/the_nether"),
                OverworldLodSession.resolveCacheRoot(worldRoot, net.minecraft.world.level.Level.NETHER));
        assertEquals(
                worldRoot.normalize().resolve("vovklod_cache/the_end"),
                OverworldLodSession.resolveCacheRoot(worldRoot, net.minecraft.world.level.Level.END));

        var customDim = net.minecraft.resources.ResourceKey.create(
                net.minecraft.core.registries.Registries.DIMENSION,
                net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("aether", "the_aether"));
        assertEquals(
                worldRoot.normalize().resolve("vovklod_cache/dim_aether_the_aether"),
                OverworldLodSession.resolveCacheRoot(worldRoot, customDim));

        // Multiplayer cache root sanitizes server address (IP:port, traversal attempts) and isolates per dimension
        assertEquals(
                worldRoot.normalize().resolve("vovklod_cache/multiplayer/play.example.org_25565/overworld"),
                OverworldLodSession.resolveMultiplayerCacheRoot(
                        worldRoot, "Play.Example.Org:25565", net.minecraft.world.level.Level.OVERWORLD));
        Path sanitized = OverworldLodSession.resolveMultiplayerCacheRoot(
                worldRoot, "../../evil:server", net.minecraft.world.level.Level.NETHER);
        assertTrue(sanitized.startsWith(worldRoot.normalize().resolve("vovklod_cache/multiplayer")),
                "Sanitized multiplayer cache path must stay strictly inside vovklod_cache/multiplayer");
        assertEquals("the_nether", sanitized.getFileName().toString());
    }
}
