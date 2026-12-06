package com.disareus.vovklod.platform;

import com.disareus.vovklod.core.mesh.LodBlockQuality;
import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * NeoForge client TOML configuration ({@code vovklod-client.toml}) exposing VovKLod user controls.
 */
public final class VovklodConfig {
    public static final ModConfigSpec SPEC;
    public static final VovklodConfig CLIENT;

    static {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        CLIENT = new VovklodConfig(builder);
        SPEC = builder.build();
    }

    public final ModConfigSpec.IntValue lodRenderDistanceChunks;
    public final ModConfigSpec.IntValue maxCacheSizeMb;
    public final ModConfigSpec.BooleanValue enableRendering;
    public final ModConfigSpec.BooleanValue enableCapture;
    public final ModConfigSpec.BooleanValue enableMultiplayer;
    public final ModConfigSpec.EnumValue<LodBlockQuality> lodBlockQuality;
    public final ModConfigSpec.DoubleValue lodTextureDetail;
    public final ModConfigSpec.BooleanValue disableVanillaChunkFog;
    public final ModConfigSpec.DoubleValue lodFogIntensity;
    public final ModConfigSpec.BooleanValue enableIrisCompat;
    public final ModConfigSpec.DoubleValue irisShaderBrightness;
    public final ModConfigSpec.EnumValue<TurboPreloadMode> turboPreloadMode;
    public final ModConfigSpec.IntValue turboPreloadRadiusChunks;
    public final ModConfigSpec.IntValue turboPreloadConcurrency;
    public final ModConfigSpec.IntValue turboPreloadMaxServerMspt;
    public final ModConfigSpec.IntValue startupPreloadBudgetMs;

    private VovklodConfig(ModConfigSpec.Builder builder) {
        builder.push("vovklod");
        this.lodRenderDistanceChunks = builder
                .comment("Maximum LOD render distance in chunks")
                .translation("vovklod.config.lodRenderDistanceChunks")
                .defineInRange("lodRenderDistanceChunks", 128, 32, 512);

        this.maxCacheSizeMb = builder
                .comment("Maximum per-world Overworld LOD cache size in megabytes")
                .translation("vovklod.config.maxCacheSizeMb")
                .defineInRange("maxCacheSizeMb", 2048, 256, 16384);

        this.enableRendering = builder
                .comment("Enable client-side LOD terrain rendering")
                .translation("vovklod.config.enableRendering")
                .define("enableRendering", true);

        this.enableCapture = builder
                .comment("Enable capturing visited and edited chunks into the LOD cache")
                .translation("vovklod.config.enableCapture")
                .define("enableCapture", true);

        this.enableMultiplayer = builder
                .comment("Enable client-side visited-chunk LOD capture and rendering on remote multiplayer servers (stored under vovklod_cache/multiplayer/)")
                .translation("vovklod.config.enableMultiplayer")
                .define("enableMultiplayer", true);

        this.lodBlockQuality = builder
                .comment("LOD mesh resolution preset (LOW, MEDIUM, HIGH=1x1 near blocks, ULTRA=extended 1x1)")
                .translation("vovklod.config.lodBlockQuality")
                .defineEnum("lodBlockQuality", LodBlockQuality.HIGH);

        this.lodTextureDetail = builder
                .comment("Procedural block surface texture detail strength in LOD rendering (0.0 = flat, 1.5 = crisp)")
                .translation("vovklod.config.lodTextureDetail")
                .defineInRange("lodTextureDetail", 1.0, 0.0, 1.5);

        this.disableVanillaChunkFog = builder
                .comment("Disable vanilla terrain chunk-border fog so real chunks blend seamlessly into LODs without a white halo")
                .translation("vovklod.config.disableVanillaChunkFog")
                .define("disableVanillaChunkFog", true);

        this.lodFogIntensity = builder
                .comment("Distant LOD horizon fog & haze intensity (0.0 = completely clear / no fog, 0.35 = subtle horizon fade, 1.0 = full fog)")
                .translation("vovklod.config.lodFogIntensity")
                .defineInRange("lodFogIntensity", 0.35, 0.0, 1.0);

        this.enableIrisCompat = builder
                .comment("Enable Iris shaderpack compatibility (renders LODs after Iris final pass with shader sky horizon blending and Early-Z depth occlusion)")
                .translation("vovklod.config.enableIrisCompat")
                .define("enableIrisCompat", true);

        this.irisShaderBrightness = builder
                .comment("Brightness/exposure multiplier for LOD terrain when an Iris shaderpack is active (0.5 = darker moody packs, 1.0 = balanced, 1.6 = bright packs)")
                .translation("vovklod.config.irisShaderBrightness")
                .defineInRange("irisShaderBrightness", 1.0, 0.5, 1.6);

        this.turboPreloadMode = builder
                .comment("Background spiral Turbo LOD preloader mode (OFF=disabled by default, LOW, MEDIUM, HIGH, EXTREME)")
                .translation("vovklod.config.turboPreloadMode")
                .defineEnum("turboPreloadMode", TurboPreloadMode.OFF);

        this.turboPreloadRadiusChunks = builder
                .comment("Maximum radius in chunks for automatic background LOD preloading around the player")
                .translation("vovklod.config.turboPreloadRadiusChunks")
                .defineInRange("turboPreloadRadiusChunks", 128, 16, 512);

        this.turboPreloadConcurrency = builder
                .comment("Maximum concurrent chunk generation futures queued by the Turbo LOD preloader")
                .translation("vovklod.config.turboPreloadConcurrency")
                .defineInRange("turboPreloadConcurrency", 16, 1, 64);

        this.turboPreloadMaxServerMspt = builder
                .comment("Pause background LOD preloading when smoothed integrated-server MSPT exceeds this threshold")
                .translation("vovklod.config.turboPreloadMaxServerMspt")
                .defineInRange("turboPreloadMaxServerMspt", 40, 15, 100);

        this.startupPreloadBudgetMs = builder
                .comment("Max time budget in milliseconds to pre-generate and pre-mesh the 360-degree LOD horizon during world load (0 = disable)")
                .translation("vovklod.config.startupPreloadBudgetMs")
                .defineInRange("startupPreloadBudgetMs", 2000, 0, 15000);
        builder.pop();
    }
}
