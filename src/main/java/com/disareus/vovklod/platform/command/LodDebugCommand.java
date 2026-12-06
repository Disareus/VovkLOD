package com.disareus.vovklod.platform.command;

import com.disareus.vovklod.platform.OverworldLodSession;
import com.disareus.vovklod.platform.TurboPreloadMode;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.event.CustomizeGuiOverlayEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;

import java.util.List;

/**
 * Registers {@code /lod} client Brigadier commands and F3 debug overlay metrics.
 */
public final class LodDebugCommand {
    private static final long HUD_STATS_REFRESH_NS = 250_000_000L; // 4 Hz F3 HUD refresh
    private static long lastHudRefreshNs;
    private static String cachedHudLine = "";

    private LodDebugCommand() {
    }

    public static void onRegisterClientCommands(RegisterClientCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        dispatcher.register(Commands.literal("lod")
                .requires(src -> src.hasPermission(0))
                .then(Commands.literal("debug")
                        .then(Commands.literal("overlay")
                                .executes(ctx -> {
                                    OverworldLodSession session = OverworldLodSession.active();
                                    if (session == null) {
                                        ctx.getSource().sendSuccess(
                                                () -> Component.translatable("vovklod.command.session.unavailable"), false);
                                        return 0;
                                    }
                                    boolean enabled = session.toggleDebugOverlay();
                                    ctx.getSource().sendSuccess(
                                            () -> Component.translatable("vovklod.command.debug.overlay", enabled ? "ON" : "OFF"),
                                            false);
                                    return 1;
                                }))
                        .then(Commands.literal("stats")
                                .executes(ctx -> {
                                    OverworldLodSession session = OverworldLodSession.active();
                                    if (session == null) {
                                        ctx.getSource().sendSuccess(
                                                () -> Component.translatable("vovklod.command.session.unavailable"), false);
                                        return 0;
                                    }
                                    OverworldLodSession.DebugStats stats = session.snapshotStats();
                                    ctx.getSource().sendSuccess(
                                            () -> Component.translatable(
                                                    "vovklod.command.debug.stats",
                                                    stats.residentTiles(),
                                                    stats.visibleTiles(),
                                                    String.format("%.1f", stats.vramMb()),
                                                    String.format("%.1f", stats.stagingMb()),
                                                    stats.drawCalls(),
                                                    stats.maskedWindowSide(),
                                                    stats.burstUnloadDrops(),
                                                    stats.turboGenerated(),
                                                    stats.turboInFlight()),
                                            false);
                                    return 1;
                                })))
                .then(Commands.literal("turbo")
                        .then(Commands.literal("off")
                                .executes(ctx -> setTurboMode(ctx.getSource(), TurboPreloadMode.OFF)))
                        .then(Commands.literal("low")
                                .executes(ctx -> setTurboMode(ctx.getSource(), TurboPreloadMode.LOW)))
                        .then(Commands.literal("medium")
                                .executes(ctx -> setTurboMode(ctx.getSource(), TurboPreloadMode.MEDIUM)))
                        .then(Commands.literal("high")
                                .executes(ctx -> setTurboMode(ctx.getSource(), TurboPreloadMode.HIGH)))
                        .then(Commands.literal("extreme")
                                .executes(ctx -> setTurboMode(ctx.getSource(), TurboPreloadMode.EXTREME))))
                .then(Commands.literal("purge")
                        .executes(ctx -> {
                            OverworldLodSession session = OverworldLodSession.active();
                            if (session == null) {
                                ctx.getSource().sendSuccess(
                                        () -> Component.translatable("vovklod.command.purge.unavailable"), false);
                                return 0;
                            }
                            ctx.getSource().sendSuccess(
                                    () -> Component.translatable("vovklod.command.purge.started"), false);
                            Minecraft mc = Minecraft.getInstance();
                            session.purgeCacheAndReseed(mc)
                                    .thenRun(() -> mc.execute(() -> {
                                        if (mc.player != null && OverworldLodSession.active() == session) {
                                            mc.player.displayClientMessage(
                                                    Component.translatable("vovklod.command.purge.completed"), false);
                                        }
                                    }));
                            return 1;
                        })));
    }

    private static int setTurboMode(CommandSourceStack source, TurboPreloadMode mode) {
        OverworldLodSession session = OverworldLodSession.active();
        if (session == null) {
            source.sendSuccess(() -> Component.translatable("vovklod.command.session.unavailable"), false);
            return 0;
        }
        session.setTurboModeOverride(mode);
        source.sendSuccess(() -> Component.translatable("vovklod.command.turbo.set", mode.name()), false);
        return 1;
    }

    public static void onRenderDebugText(CustomizeGuiOverlayEvent.DebugText event) {
        Minecraft mc = Minecraft.getInstance();
        if (!mc.getDebugOverlay().showDebugScreen()) {
            return;
        }
        OverworldLodSession session = OverworldLodSession.active();
        if (session == null) {
            return;
        }
        long nowNs = System.nanoTime();
        if (cachedHudLine.isEmpty() || (nowNs - lastHudRefreshNs) >= HUD_STATS_REFRESH_NS) {
            lastHudRefreshNs = nowNs;
            OverworldLodSession.DebugStats stats = session.snapshotStats();
            cachedHudLine = Component.translatable(
                    "vovklod.hud.stats",
                    stats.residentTiles(),
                    stats.visibleTiles(),
                    String.format("%.1f", stats.vramMb()),
                    String.format("%.1f", stats.stagingMb()),
                    stats.maskedWindowSide(),
                    stats.turboGenerated(),
                    stats.turboInFlight()).getString();
        }
        List<String> left = event.getLeft();
        left.add(cachedHudLine);
    }
}
