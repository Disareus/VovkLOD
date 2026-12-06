package com.disareus.vovklod.platform;

import com.disareus.vovklod.platform.command.LodDebugCommand;
import com.disareus.vovklod.platform.gui.VovklodConfigScreen;
import com.disareus.vovklod.producer.RealSurfaceRuleEvaluator;
import com.disareus.vovklod.producer.StartupLodPrewarmer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.world.level.Level;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.CrashReportCallables;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.ViewportEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;

/**
 * Client-side NeoForge entrypoint for VovKLod wiring Mod Event Bus, Game Event Bus, Mixins, config, and crash reporting.
 */
@Mod(value = VovklodMod.MOD_ID, dist = Dist.CLIENT)
public final class VovklodMod {
    public static final String MOD_ID = "vovklod";

    public VovklodMod(IEventBus modEventBus, ModContainer modContainer) {
        modContainer.registerConfig(ModConfig.Type.CLIENT, VovklodConfig.SPEC, "vovklod-client.toml");
        modContainer.registerExtensionPoint(
                IConfigScreenFactory.class,
                (container, parent) -> new VovklodConfigScreen(parent));

        // Mod Event Bus listeners
        modEventBus.addListener(VovklodMod::onConfigLoading);
        modEventBus.addListener(VovklodMod::onConfigReloading);
        modEventBus.addListener(VovklodMod::onRegisterClientReloadListeners);
        modEventBus.addListener(VovklodKeybinds::onRegisterKeyMappings);

        // NeoForge Game Event Bus listeners
        NeoForge.EVENT_BUS.addListener(VovklodMod::onLevelLoad);
        NeoForge.EVENT_BUS.addListener(VovklodMod::onLevelUnload);
        NeoForge.EVENT_BUS.addListener(VovklodMod::onServerStarted);
        NeoForge.EVENT_BUS.addListener(VovklodMod::onServerStopping);
        NeoForge.EVENT_BUS.addListener(VovklodMod::onLoggingOut);
        NeoForge.EVENT_BUS.addListener(VovklodMod::onChunkLoad);
        NeoForge.EVENT_BUS.addListener(VovklodMod::onChunkUnload);
        NeoForge.EVENT_BUS.addListener(VovklodMod::onClientTickPost);
        NeoForge.EVENT_BUS.addListener(VovklodMod::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(VovklodMod::onRenderFog);
        NeoForge.EVENT_BUS.addListener(LodDebugCommand::onRegisterClientCommands);
        NeoForge.EVENT_BUS.addListener(LodDebugCommand::onRenderDebugText);

        // Crash diagnostics
        CrashReportCallables.registerCrashCallable("VovKLod", () -> {
            String sodiumVer = ModList.get().getModContainerById("sodium")
                    .map(c -> c.getModInfo().getVersion().toString())
                    .orElse("missing");
            OverworldLodSession session = OverworldLodSession.active();
            return "sodium=" + sodiumVer + ", "
                    + (session != null ? session.crashSummary() : "session=inactive");
        });
    }

    private static void onConfigLoading(ModConfigEvent.Loading event) {
        handleConfigEvent(event.getConfig());
    }

    private static void onConfigReloading(ModConfigEvent.Reloading event) {
        handleConfigEvent(event.getConfig());
    }

    private static void handleConfigEvent(ModConfig config) {
        if (config.getSpec() != VovklodConfig.SPEC) {
            return;
        }
        OverworldLodSession session = OverworldLodSession.active();
        if (session != null) {
            Minecraft mc = Minecraft.getInstance();
            mc.execute(() -> session.onConfigChanged(mc));
        }
    }

    private static void onRegisterClientReloadListeners(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener((ResourceManagerReloadListener) resourceManager -> {
            StartupLodPrewarmer.invalidateCachedColorLookup();
            OverworldLodSession session = OverworldLodSession.active();
            if (session != null) {
                session.onResourcePackReload(Minecraft.getInstance());
            }
        });
    }

    private static void onLevelLoad(LevelEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel serverLevel
                && serverLevel.dimension() == Level.OVERWORLD
                && !serverLevel.getServer().isDedicatedServer()) {
            OverworldLodSession.beginStartupPrewarm(Minecraft.getInstance(), serverLevel);
        } else if (event.getLevel() instanceof ClientLevel clientLevel) {
            OverworldLodSession.openForLevel(Minecraft.getInstance(), clientLevel);
        }
    }

    private static void onServerStarted(ServerStartedEvent event) {
        if (!event.getServer().isDedicatedServer()) {
            StartupLodPrewarmer.awaitBaseHorizon();
        }
    }

    private static void onServerStopping(ServerStoppingEvent event) {
        StartupLodPrewarmer.cancelAndCloseUnadopted();
        RealSurfaceRuleEvaluator.clearCache();
        OverworldLodSession.awaitPendingCloses();
    }

    private static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ClientLevel clientLevel) {
            OverworldLodSession session = OverworldLodSession.active();
            if (session != null && clientLevel.dimension().equals(session.dimension())) {
                OverworldLodSession.closeActive(false);
            }
        }
    }

    private static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        OverworldLodSession.closeActive(true);
    }

    private static void onChunkLoad(ChunkEvent.Load event) {
        if (event.getLevel() instanceof ClientLevel clientLevel) {
            OverworldLodSession session = OverworldLodSession.active();
            if (session != null && clientLevel.dimension().equals(session.dimension())) {
                session.onChunkLoaded(event.getChunk().getPos().x, event.getChunk().getPos().z);
            }
        }
    }

    private static void onChunkUnload(ChunkEvent.Unload event) {
        if (event.getLevel() instanceof ClientLevel clientLevel) {
            OverworldLodSession session = OverworldLodSession.active();
            if (session != null && clientLevel.dimension().equals(session.dimension())) {
                net.minecraft.world.level.chunk.LevelChunk lc =
                        (event.getChunk() instanceof net.minecraft.world.level.chunk.LevelChunk c) ? c : null;
                session.onChunkUnloaded(clientLevel, lc, event.getChunk().getPos().x, event.getChunk().getPos().z);
            }
        }
    }

    private static void onClientTickPost(ClientTickEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        VovklodKeybinds.handleClientTick(mc);
        OverworldLodSession session = OverworldLodSession.active();
        if (session != null) {
            session.onClientTick(mc);
        }
    }

    private static void onRenderLevelStage(RenderLevelStageEvent event) {
        OverworldLodSession session = OverworldLodSession.active();
        if (session != null) {
            session.onRenderLevelStage(event);
        }
    }

    private static void onRenderFog(ViewportEvent.RenderFog event) {
        OverworldLodSession session = OverworldLodSession.active();
        if (session != null) {
            session.onRenderFog(event);
        }
    }
}
