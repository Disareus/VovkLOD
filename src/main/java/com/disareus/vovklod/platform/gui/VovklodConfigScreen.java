package com.disareus.vovklod.platform.gui;

import com.disareus.vovklod.core.mesh.LodBlockQuality;
import com.disareus.vovklod.platform.OverworldLodSession;
import com.disareus.vovklod.platform.TurboPreloadMode;
import com.disareus.vovklod.platform.VovklodConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.function.DoubleConsumer;
import java.util.function.IntConsumer;

/**
 * Clean two-column NeoForge configuration screen displaying all VovKLod settings side-by-side without scrolling.
 */
public final class VovklodConfigScreen extends Screen {
    private static final int ROW_HEIGHT = 20;
    private static final int ROW_STEP = 22;
    private static final int ROW_COUNT = 8;
    private static final int COL_GAP = 14;

    private final Screen parent;

    // Draft values edited before clicking Save & Done
    private boolean enableRendering;
    private int lodRenderDistanceChunks;
    private LodBlockQuality lodBlockQuality;
    private double lodTextureDetail;
    private boolean disableVanillaChunkFog;
    private double lodFogIntensity;
    private boolean enableIrisCompat;
    private double irisShaderBrightness;

    private TurboPreloadMode turboPreloadMode;
    private int turboPreloadRadiusChunks;
    private int turboPreloadConcurrency;
    private int turboPreloadMaxServerMspt;
    private boolean enableCapture;
    private boolean enableMultiplayer;
    private int maxCacheSizeMb;
    private int startupPreloadBudgetMs;

    private PercentSlider shaderBrightnessSlider;
    private IntStepSlider turboRadiusSlider;
    private IntStepSlider turboConcurrencySlider;
    private IntStepSlider turboMsptSlider;

    private int leftColX;
    private int rightColX;
    private int colWidth;
    private int contentTopY;

    public VovklodConfigScreen(Screen parent) {
        super(Component.translatable("vovklod.gui.title"));
        this.parent = parent;
        loadFromConfig();
    }

    private void loadFromConfig() {
        this.enableRendering = VovklodConfig.CLIENT.enableRendering.get();
        this.lodRenderDistanceChunks = VovklodConfig.CLIENT.lodRenderDistanceChunks.get();
        this.lodBlockQuality = VovklodConfig.CLIENT.lodBlockQuality.get();
        this.lodTextureDetail = VovklodConfig.CLIENT.lodTextureDetail.get();
        this.disableVanillaChunkFog = VovklodConfig.CLIENT.disableVanillaChunkFog.get();
        this.lodFogIntensity = VovklodConfig.CLIENT.lodFogIntensity.get();
        this.enableIrisCompat = VovklodConfig.CLIENT.enableIrisCompat.get();
        this.irisShaderBrightness = VovklodConfig.CLIENT.irisShaderBrightness.get();

        this.turboPreloadMode = VovklodConfig.CLIENT.turboPreloadMode.get();
        this.turboPreloadRadiusChunks = VovklodConfig.CLIENT.turboPreloadRadiusChunks.get();
        this.turboPreloadConcurrency = VovklodConfig.CLIENT.turboPreloadConcurrency.get();
        this.turboPreloadMaxServerMspt = VovklodConfig.CLIENT.turboPreloadMaxServerMspt.get();
        this.enableCapture = VovklodConfig.CLIENT.enableCapture.get();
        this.enableMultiplayer = VovklodConfig.CLIENT.enableMultiplayer.get();
        this.maxCacheSizeMb = VovklodConfig.CLIENT.maxCacheSizeMb.get();
        this.startupPreloadBudgetMs = VovklodConfig.CLIENT.startupPreloadBudgetMs.get();
    }

    private void resetDraftDefaults() {
        this.enableRendering = VovklodConfig.CLIENT.enableRendering.getDefault();
        this.lodRenderDistanceChunks = VovklodConfig.CLIENT.lodRenderDistanceChunks.getDefault();
        this.lodBlockQuality = VovklodConfig.CLIENT.lodBlockQuality.getDefault();
        this.lodTextureDetail = VovklodConfig.CLIENT.lodTextureDetail.getDefault();
        this.disableVanillaChunkFog = VovklodConfig.CLIENT.disableVanillaChunkFog.getDefault();
        this.lodFogIntensity = VovklodConfig.CLIENT.lodFogIntensity.getDefault();
        this.enableIrisCompat = VovklodConfig.CLIENT.enableIrisCompat.getDefault();
        this.irisShaderBrightness = VovklodConfig.CLIENT.irisShaderBrightness.getDefault();

        this.turboPreloadMode = VovklodConfig.CLIENT.turboPreloadMode.getDefault();
        this.turboPreloadRadiusChunks = VovklodConfig.CLIENT.turboPreloadRadiusChunks.getDefault();
        this.turboPreloadConcurrency = VovklodConfig.CLIENT.turboPreloadConcurrency.getDefault();
        this.turboPreloadMaxServerMspt = VovklodConfig.CLIENT.turboPreloadMaxServerMspt.getDefault();
        this.enableCapture = VovklodConfig.CLIENT.enableCapture.getDefault();
        this.enableMultiplayer = VovklodConfig.CLIENT.enableMultiplayer.getDefault();
        this.maxCacheSizeMb = VovklodConfig.CLIENT.maxCacheSizeMb.getDefault();
        this.startupPreloadBudgetMs = VovklodConfig.CLIENT.startupPreloadBudgetMs.getDefault();
    }

    @Override
    protected void init() {
        this.clearWidgets();
        int maxAllowedCol = Math.max(80, (this.width - 24 - COL_GAP) / 2);
        this.colWidth = Math.min(210, maxAllowedCol);
        int totalW = colWidth * 2 + COL_GAP;
        this.leftColX = (this.width - totalW) / 2;
        this.rightColX = leftColX + colWidth + COL_GAP;
        this.contentTopY = Math.max(34, (this.height - (ROW_STEP * ROW_COUNT + 58)) / 2 + 10);

        // --- LEFT COLUMN: Render & Visuals ---
        int ly = contentTopY;
        addRenderableWidget(CycleButton.onOffBuilder(enableRendering)
                .create(leftColX, ly, colWidth, ROW_HEIGHT, Component.translatable("vovklod.gui.lod_rendering"),
                        (btn, val) -> this.enableRendering = val));
        ly += ROW_STEP;

        addRenderableWidget(new IntStepSlider(
                leftColX, ly, colWidth, ROW_HEIGHT,
                Component.translatable("vovklod.gui.render_dist"),
                Component.translatable("vovklod.gui.unit.chunks"),
                32, 512, 16, lodRenderDistanceChunks,
                v -> this.lodRenderDistanceChunks = v));
        ly += ROW_STEP;

        addRenderableWidget(CycleButton.<LodBlockQuality>builder(q -> Component.literal(q.name()))
                .withValues(LodBlockQuality.values())
                .withInitialValue(lodBlockQuality)
                .create(leftColX, ly, colWidth, ROW_HEIGHT, Component.translatable("vovklod.gui.block_quality"),
                        (btn, val) -> this.lodBlockQuality = val));
        ly += ROW_STEP;

        addRenderableWidget(new PercentSlider(
                leftColX, ly, colWidth, ROW_HEIGHT,
                Component.translatable("vovklod.gui.texture_detail"), 0.0, 1.5, lodTextureDetail,
                v -> this.lodTextureDetail = v));
        ly += ROW_STEP;

        addRenderableWidget(CycleButton.onOffBuilder(disableVanillaChunkFog)
                .create(leftColX, ly, colWidth, ROW_HEIGHT, Component.translatable("vovklod.gui.hide_border_fog"),
                        (btn, val) -> this.disableVanillaChunkFog = val));
        ly += ROW_STEP;

        addRenderableWidget(new PercentSlider(
                leftColX, ly, colWidth, ROW_HEIGHT,
                Component.translatable("vovklod.gui.horizon_fog"), 0.0, 1.0, lodFogIntensity,
                v -> this.lodFogIntensity = v));
        ly += ROW_STEP;

        addRenderableWidget(CycleButton.onOffBuilder(enableIrisCompat)
                .create(leftColX, ly, colWidth, ROW_HEIGHT, Component.translatable("vovklod.gui.iris_shaders"),
                        (btn, val) -> {
                            this.enableIrisCompat = val;
                            if (this.shaderBrightnessSlider != null) {
                                this.shaderBrightnessSlider.active = val;
                            }
                        }));
        ly += ROW_STEP;

        this.shaderBrightnessSlider = new PercentSlider(
                leftColX, ly, colWidth, ROW_HEIGHT,
                Component.translatable("vovklod.gui.shader_brightness"), 0.5, 1.6, irisShaderBrightness,
                v -> this.irisShaderBrightness = v);
        this.shaderBrightnessSlider.active = enableIrisCompat;
        addRenderableWidget(this.shaderBrightnessSlider);

        // --- RIGHT COLUMN: Turbo Generator & Cache ---
        int ry = contentTopY;
        boolean turboActive = turboPreloadMode != null && turboPreloadMode.isEnabled();
        addRenderableWidget(CycleButton.<TurboPreloadMode>builder(m -> Component.literal(m.name()))
                .withValues(TurboPreloadMode.values())
                .withInitialValue(turboPreloadMode)
                .create(rightColX, ry, colWidth, ROW_HEIGHT, Component.translatable("vovklod.gui.turbo_mode"),
                        (btn, val) -> {
                            this.turboPreloadMode = val;
                            boolean enabled = val != null && val.isEnabled();
                            if (this.turboRadiusSlider != null) this.turboRadiusSlider.active = enabled;
                            if (this.turboConcurrencySlider != null) this.turboConcurrencySlider.active = enabled;
                            if (this.turboMsptSlider != null) this.turboMsptSlider.active = enabled;
                        }));
        ry += ROW_STEP;

        this.turboRadiusSlider = new IntStepSlider(
                rightColX, ry, colWidth, ROW_HEIGHT,
                Component.translatable("vovklod.gui.turbo_radius"),
                Component.translatable("vovklod.gui.unit.chunks"),
                16, 512, 16, turboPreloadRadiusChunks,
                v -> this.turboPreloadRadiusChunks = v);
        this.turboRadiusSlider.active = turboActive;
        addRenderableWidget(this.turboRadiusSlider);
        ry += ROW_STEP;

        this.turboConcurrencySlider = new IntStepSlider(
                rightColX, ry, colWidth, ROW_HEIGHT,
                Component.translatable("vovklod.gui.concurrency"),
                Component.empty(),
                1, 64, 1, turboPreloadConcurrency,
                v -> this.turboPreloadConcurrency = v);
        this.turboConcurrencySlider.active = turboActive;
        addRenderableWidget(this.turboConcurrencySlider);
        ry += ROW_STEP;

        this.turboMsptSlider = new IntStepSlider(
                rightColX, ry, colWidth, ROW_HEIGHT,
                Component.translatable("vovklod.gui.max_mspt"),
                Component.translatable("vovklod.gui.unit.ms"),
                15, 100, 5, turboPreloadMaxServerMspt,
                v -> this.turboPreloadMaxServerMspt = v);
        this.turboMsptSlider.active = turboActive;
        addRenderableWidget(this.turboMsptSlider);
        ry += ROW_STEP;

        addRenderableWidget(CycleButton.onOffBuilder(enableCapture)
                .create(rightColX, ry, colWidth, ROW_HEIGHT, Component.translatable("vovklod.gui.chunk_capture"),
                        (btn, val) -> this.enableCapture = val));
        ry += ROW_STEP;

        addRenderableWidget(new IntStepSlider(
                rightColX, ry, colWidth, ROW_HEIGHT,
                Component.translatable("vovklod.gui.disk_cache"),
                Component.translatable("vovklod.gui.unit.mb"),
                256, 16384, 256, maxCacheSizeMb,
                v -> this.maxCacheSizeMb = v));
        ry += ROW_STEP;

        addRenderableWidget(new IntStepSlider(
                rightColX, ry, colWidth, ROW_HEIGHT,
                Component.translatable("vovklod.gui.startup_prewarm"),
                Component.translatable("vovklod.gui.unit.ms"),
                0, 15000, 500, startupPreloadBudgetMs,
                v -> this.startupPreloadBudgetMs = v));
        ry += ROW_STEP;

        addRenderableWidget(CycleButton.onOffBuilder(enableMultiplayer)
                .create(rightColX, ry, colWidth, ROW_HEIGHT, Component.translatable("vovklod.gui.multiplayer_lod"),
                        (btn, val) -> this.enableMultiplayer = val));

        // --- BOTTOM ACTION BAR ---
        int barY = Math.min(this.height - 26, contentTopY + ROW_STEP * ROW_COUNT + 12);
        int btnW = Math.min(120, (totalW - 16) / 3);
        int barStartX = (this.width - (btnW * 3 + 16)) / 2;

        addRenderableWidget(Button.builder(Component.translatable("vovklod.gui.reset_defaults"), btn -> {
            resetDraftDefaults();
            rebuildWidgets();
        }).bounds(barStartX, barY, btnW, 20).build());

        Button purgeBtn = Button.builder(Component.translatable("vovklod.gui.purge_cache"), btn -> {
            OverworldLodSession session = OverworldLodSession.active();
            Minecraft mc = this.minecraft;
            if (session != null && mc != null) {
                btn.active = false;
                btn.setMessage(Component.translatable("vovklod.gui.purging"));
                session.purgeCacheAndReseed(mc).whenComplete((ignored, err) -> mc.execute(() -> {
                    btn.setMessage(Component.translatable("vovklod.gui.purge_cache"));
                    btn.active = (OverworldLodSession.active() != null);
                    if (mc.player != null && OverworldLodSession.active() == session) {
                        mc.player.displayClientMessage(Component.translatable("vovklod.command.purge.completed"), false);
                    }
                }));
            }
        }).bounds(barStartX + btnW + 8, barY, btnW, 20).build();
        purgeBtn.active = (OverworldLodSession.active() != null);
        addRenderableWidget(purgeBtn);

        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, btn -> saveAndClose())
                .bounds(barStartX + (btnW + 8) * 2, barY, btnW, 20).build());
    }

    private void saveAndClose() {
        VovklodConfig.CLIENT.enableRendering.set(enableRendering);
        VovklodConfig.CLIENT.lodRenderDistanceChunks.set(lodRenderDistanceChunks);
        VovklodConfig.CLIENT.lodBlockQuality.set(lodBlockQuality);
        VovklodConfig.CLIENT.lodTextureDetail.set(lodTextureDetail);
        VovklodConfig.CLIENT.disableVanillaChunkFog.set(disableVanillaChunkFog);
        VovklodConfig.CLIENT.lodFogIntensity.set(lodFogIntensity);
        VovklodConfig.CLIENT.enableIrisCompat.set(enableIrisCompat);
        VovklodConfig.CLIENT.irisShaderBrightness.set(irisShaderBrightness);

        VovklodConfig.CLIENT.turboPreloadMode.set(turboPreloadMode);
        VovklodConfig.CLIENT.turboPreloadRadiusChunks.set(turboPreloadRadiusChunks);
        VovklodConfig.CLIENT.turboPreloadConcurrency.set(turboPreloadConcurrency);
        VovklodConfig.CLIENT.turboPreloadMaxServerMspt.set(turboPreloadMaxServerMspt);
        VovklodConfig.CLIENT.enableCapture.set(enableCapture);
        VovklodConfig.CLIENT.enableMultiplayer.set(enableMultiplayer);
        VovklodConfig.CLIENT.maxCacheSizeMb.set(maxCacheSizeMb);
        VovklodConfig.CLIENT.startupPreloadBudgetMs.set(startupPreloadBudgetMs);

        VovklodConfig.SPEC.save();

        Minecraft mc = this.minecraft != null ? this.minecraft : Minecraft.getInstance();
        OverworldLodSession session = OverworldLodSession.active();
        if (session != null) {
            session.onConfigChanged(mc);
        }
        mc.setScreen(parent);
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) {
            this.minecraft.setScreen(parent);
        }
    }

    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.renderBackground(graphics, mouseX, mouseY, partialTick);
        int cardTop = contentTopY - 18;
        int cardBottom = contentTopY + ROW_STEP * ROW_COUNT + 4;
        graphics.fill(leftColX - 6, cardTop, leftColX + colWidth + 6, cardBottom, 0x66000000);
        graphics.fill(rightColX - 6, cardTop, rightColX + colWidth + 6, cardBottom, 0x66000000);
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        super.render(graphics, mouseX, mouseY, partialTick);
        int cardTop = contentTopY - 18;
        graphics.drawCenteredString(this.font, this.title, this.width / 2, Math.max(10, cardTop - 16), 0xFFFFFF);
        graphics.drawCenteredString(this.font, Component.translatable("vovklod.gui.section.render"),
                leftColX + colWidth / 2, cardTop + 5, 0x99CCFF);
        graphics.drawCenteredString(this.font, Component.translatable("vovklod.gui.section.turbo"),
                rightColX + colWidth / 2, cardTop + 5, 0x99FFCC);
    }

    private static final class IntStepSlider extends AbstractSliderButton {
        private final Component label;
        private final Component suffix;
        private final int min;
        private final int max;
        private final int step;
        private final IntConsumer onChange;
        private int current;

        IntStepSlider(
                int x, int y, int width, int height,
                Component label, Component suffix, int min, int max, int step, int initial,
                IntConsumer onChange) {
            super(x, y, width, height, Component.empty(), normalize(initial, min, max));
            this.label = label;
            this.suffix = suffix;
            this.min = min;
            this.max = max;
            this.step = Math.max(1, step);
            this.onChange = onChange;
            this.current = clampInt(initial, min, max);
            updateMessage();
        }

        private static double normalize(int val, int min, int max) {
            return max <= min ? 0.0 : Math.max(0.0, Math.min(1.0, (val - min) / (double) (max - min)));
        }

        private static int clampInt(int val, int min, int max) {
            return Math.max(min, Math.min(max, val));
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.empty().append(label).append(": " + current).append(suffix));
        }

        @Override
        protected void applyValue() {
            int raw = (int) Math.round(min + this.value * (max - min));
            int snapped = min + ((raw - min + (step / 2)) / step) * step;
            this.current = clampInt(snapped, min, max);
            onChange.accept(this.current);
            updateMessage();
        }
    }

    private static final class PercentSlider extends AbstractSliderButton {
        private final Component label;
        private final double min;
        private final double max;
        private final DoubleConsumer onChange;
        private double current;

        PercentSlider(
                int x, int y, int width, int height,
                Component label, double min, double max, double initial,
                DoubleConsumer onChange) {
            super(x, y, width, height, Component.empty(),
                    max <= min ? 0.0 : Math.max(0.0, Math.min(1.0, (initial - min) / (max - min))));
            this.label = label;
            this.min = min;
            this.max = max;
            this.onChange = onChange;
            this.current = Math.max(min, Math.min(max, initial));
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            int pct = (int) Math.round(current * 100.0);
            setMessage(Component.empty().append(label).append(": " + pct + "%"));
        }

        @Override
        protected void applyValue() {
            double raw = min + this.value * (max - min);
            double snapped = Math.round(raw * 20.0) / 20.0; // snap to 5% increments
            this.current = Math.max(min, Math.min(max, snapped));
            onChange.accept(this.current);
            updateMessage();
        }
    }
}
