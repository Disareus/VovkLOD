package com.disareus.vovklod.platform;

import com.disareus.vovklod.platform.gui.VovklodConfigScreen;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import org.lwjgl.glfw.GLFW;

/**
 * Rebindable Minecraft keybinds for opening the VovKLod settings screen and toggling LOD rendering on the fly.
 */
public final class VovklodKeybinds {
    public static final String CATEGORY = "key.categories.vovklod";

    public static final KeyMapping OPEN_SETTINGS = new KeyMapping(
            "key.vovklod.open_settings",
            KeyConflictContext.IN_GAME,
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F8,
            CATEGORY);

    public static final KeyMapping TOGGLE_RENDERING = new KeyMapping(
            "key.vovklod.toggle_rendering",
            KeyConflictContext.IN_GAME,
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_F9,
            CATEGORY);

    private VovklodKeybinds() {
    }

    public static void onRegisterKeyMappings(RegisterKeyMappingsEvent event) {
        event.register(OPEN_SETTINGS);
        event.register(TOGGLE_RENDERING);
    }

    public static void handleClientTick(Minecraft mc) {
        if (mc == null || mc.screen != null) {
            return;
        }
        while (OPEN_SETTINGS.consumeClick()) {
            mc.setScreen(new VovklodConfigScreen(null));
        }
        while (TOGGLE_RENDERING.consumeClick()) {
            boolean next = !VovklodConfig.CLIENT.enableRendering.get();
            VovklodConfig.CLIENT.enableRendering.set(next);
            VovklodConfig.SPEC.save();
            OverworldLodSession session = OverworldLodSession.active();
            if (session != null) {
                session.onConfigChanged(mc);
            }
            if (mc.player != null) {
                mc.player.displayClientMessage(
                        Component.translatable("vovklod.notice.rendering_toggled", next ? "ON" : "OFF"),
                        true);
            }
        }
    }
}
