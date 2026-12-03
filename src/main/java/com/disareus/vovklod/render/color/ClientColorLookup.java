package com.disareus.vovklod.render.color;

import com.disareus.vovklod.core.mesh.ColorResolver;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.neoforge.client.model.data.ModelData;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe {@link ColorResolver} caching split top/side block RGB, biome tints, and {@code 16x16} RGBA texture layers.
 */
public final class ClientColorLookup implements ColorResolver {
    public static final int TEX_SIZE = 16;
    public static final int MAX_TEXTURE_LAYERS = 2048;

    private static final int LAYER_BYTES = TEX_SIZE * TEX_SIZE * 4;
    private static final int DEFAULT_FALLBACK_RGB = 0x7F7F7F;
    private static final int DEFAULT_WATER_RGB = 0x3F76E4;
    private static final int WATER_HARMONIZE_RGB = 0x3464B8;
    private static final int WATER_DEEP_RGB = 0x1A3D6E;
    private static final float WATER_BRIGHTNESS_SCALE = 0.90f;
    private static final BiomeEntry DEFAULT_BIOME = new BiomeEntry(0x91BD59, 0x77AB2F, DEFAULT_WATER_RGB);
    private static final ResourceLocation WATER_STILL_TEX = ResourceLocation.withDefaultNamespace("textures/block/water_still.png");
    private static final ResourceLocation GRASS_SIDE_TEX = ResourceLocation.withDefaultNamespace("textures/block/grass_block_side.png");
    private static final ResourceLocation GRASS_SIDE_OVERLAY_TEX = ResourceLocation.withDefaultNamespace("textures/block/grass_block_side_overlay.png");
    private static final AtomicLong ATLAS_VERSION = new AtomicLong(1L);

    public enum TintMode {
        NONE,
        GRASS,
        FOLIAGE,
        WATER,
        FIXED
    }

    public record TextureAtlasSnapshot(long version, int layerCount, byte[] packedRgba) {
    }

    public record BlockEntry(
            int topBaseRgb,
            int topAccentRgb,
            int topRoughness,
            int topTexLayer,
            TintMode topTintMode,
            int sideBaseRgb,
            int sideAccentRgb,
            int sideRoughness,
            int sideTexLayer,
            TintMode sideTintMode,
            int bottomBaseRgb,
            int bottomAccentRgb,
            int bottomRoughness,
            int bottomTexLayer,
            TintMode bottomTintMode,
            int fixedTintRgb,
            boolean grassSideOverlay,
            boolean foliage) {
    }

    public record BiomeEntry(int grassRgb, int foliageRgb, int waterRgb) {
    }

    public record ColorSnapshot(Map<String, BlockEntry> blocks, Map<String, BiomeEntry> biomes, int waterTexLayer) {
        public static final ColorSnapshot EMPTY = new ColorSnapshot(Map.of(), Map.of(), 0);
    }

    private volatile ColorSnapshot snapshot = ColorSnapshot.EMPTY;
    private volatile TextureAtlasSnapshot atlasSnapshot = createFallbackAtlas();

    public TextureAtlasSnapshot atlasSnapshot() {
        return atlasSnapshot;
    }

    @Override
    public int resolveRgb(String blockId, String biomeId, byte spanFlags, boolean isTopFace) {
        return resolveRgbForNormal(blockId, biomeId, (spanFlags & ColorResolver.FLAG_WATER) != 0,
                isTopFace ? ColorResolver.NORMAL_POS_Y : ColorResolver.NORMAL_POS_Z);
    }

    private int resolveRgbForNormal(String blockId, String biomeId, boolean isWater, int normalIdx) {
        ColorSnapshot current = this.snapshot;
        BiomeEntry biome = current.biomes().getOrDefault(biomeId, DEFAULT_BIOME);

        if (isWater) {
            return resolveCalibratedWaterRgb(biome.waterRgb());
        }

        BlockEntry entry = current.blocks().get(blockId);
        if (entry == null) {
            return DEFAULT_FALLBACK_RGB;
        }

        int base;
        TintMode mode;
        if (normalIdx == ColorResolver.NORMAL_POS_Y) {
            base = entry.topBaseRgb();
            mode = entry.topTintMode();
        } else if (normalIdx == ColorResolver.NORMAL_NEG_Y) {
            base = entry.bottomBaseRgb();
            mode = entry.bottomTintMode();
        } else {
            base = entry.sideBaseRgb();
            mode = entry.sideTintMode();
        }
        return applyTint(base, mode, biome, entry.fixedTintRgb());
    }

    public int resolveAccentRgb(String blockId, String biomeId, byte spanFlags, boolean isTopFace) {
        ColorSnapshot current = this.snapshot;
        BiomeEntry biome = current.biomes().getOrDefault(biomeId, DEFAULT_BIOME);

        if ((spanFlags & ColorResolver.FLAG_WATER) != 0) {
            return blendRgb(resolveCalibratedWaterRgb(biome.waterRgb()), WATER_DEEP_RGB, 0.45f);
        }

        BlockEntry entry = current.blocks().get(blockId);
        if (entry == null) {
            return scaleRgb(DEFAULT_FALLBACK_RGB, 0.82f);
        }

        int accent = isTopFace ? entry.topAccentRgb() : entry.sideAccentRgb();
        TintMode mode = isTopFace ? entry.topTintMode() : entry.sideTintMode();
        return applyTint(accent, mode, biome, entry.fixedTintRgb());
    }

    @Override
    public int resolveRoughness(String blockId, byte spanFlags, boolean isTopFace) {
        return resolveRoughness(blockId, (spanFlags & ColorResolver.FLAG_WATER) != 0,
                isTopFace ? ColorResolver.NORMAL_POS_Y : ColorResolver.NORMAL_POS_Z);
    }

    @Override
    public int resolveRoughness(String blockId, boolean isWater, int normalIdx) {
        if (isWater) {
            return 4;
        }
        BlockEntry entry = this.snapshot.blocks().get(blockId);
        if (entry == null) {
            return 6;
        }
        if (normalIdx == ColorResolver.NORMAL_POS_Y) {
            return entry.topRoughness();
        }
        if (normalIdx == ColorResolver.NORMAL_NEG_Y) {
            return entry.bottomRoughness();
        }
        return entry.sideRoughness();
    }

    @Override
    public int resolveTextureLayer(String blockId, byte spanFlags, boolean isTopFace) {
        return resolveTextureLayer(blockId, (spanFlags & ColorResolver.FLAG_WATER) != 0,
                isTopFace ? ColorResolver.NORMAL_POS_Y : ColorResolver.NORMAL_POS_Z);
    }

    @Override
    public int resolveTextureLayer(String blockId, boolean isWater, int normalIdx) {
        ColorSnapshot current = this.snapshot;
        if (isWater) {
            return current.waterTexLayer();
        }
        BlockEntry entry = current.blocks().get(blockId);
        if (entry == null) {
            return 0;
        }
        if (normalIdx == ColorResolver.NORMAL_POS_Y) {
            return entry.topTexLayer();
        }
        if (normalIdx == ColorResolver.NORMAL_NEG_Y) {
            return entry.bottomTexLayer();
        }
        return entry.sideTexLayer();
    }

    @Override
    public boolean isGrassOverlaySide(String blockId, boolean isTopFace) {
        return isGrassOverlaySide(blockId, isTopFace ? ColorResolver.NORMAL_POS_Y : ColorResolver.NORMAL_POS_Z);
    }

    @Override
    public boolean isGrassOverlaySide(String blockId, int normalIdx) {
        if (normalIdx == ColorResolver.NORMAL_POS_Y || normalIdx == ColorResolver.NORMAL_NEG_Y) {
            return false;
        }
        BlockEntry entry = this.snapshot.blocks().get(blockId);
        return entry != null && entry.grassSideOverlay();
    }

    @Override
    public boolean isFoliage(String blockId) {
        BlockEntry entry = this.snapshot.blocks().get(blockId);
        return entry != null && entry.foliage();
    }

    @Override
    public int resolveVertexTintRgb(String blockId, String biomeId, byte spanFlags, boolean isTopFace) {
        return resolveVertexTintRgb(blockId, biomeId, (spanFlags & ColorResolver.FLAG_WATER) != 0,
                isTopFace ? ColorResolver.NORMAL_POS_Y : ColorResolver.NORMAL_POS_Z);
    }

    @Override
    public int resolveVertexTintRgb(String blockId, String biomeId, boolean isWater, int normalIdx) {
        ColorSnapshot current = this.snapshot;
        BiomeEntry biome = current.biomes().getOrDefault(biomeId, DEFAULT_BIOME);

        if (isWater) {
            if (current.waterTexLayer() > 0) {
                int harmonized = blendRgb(biome.waterRgb(), WATER_HARMONIZE_RGB, 0.35f);
                return scaleRgb(harmonized, 1.28f);
            }
            return resolveCalibratedWaterRgb(biome.waterRgb());
        }

        BlockEntry entry = current.blocks().get(blockId);
        if (entry == null) {
            return DEFAULT_FALLBACK_RGB;
        }
        boolean isSide = normalIdx != ColorResolver.NORMAL_POS_Y && normalIdx != ColorResolver.NORMAL_NEG_Y;
        if (isSide && entry.grassSideOverlay() && entry.sideTexLayer() > 0) {
            return switch (entry.sideTintMode()) {
                case FOLIAGE -> biome.foliageRgb();
                case WATER -> resolveCalibratedWaterRgb(biome.waterRgb());
                case FIXED -> entry.fixedTintRgb();
                case GRASS, NONE -> biome.grassRgb();
            };
        }

        int layer;
        TintMode mode;
        if (normalIdx == ColorResolver.NORMAL_POS_Y) {
            layer = entry.topTexLayer();
            mode = entry.topTintMode();
        } else if (normalIdx == ColorResolver.NORMAL_NEG_Y) {
            layer = entry.bottomTexLayer();
            mode = entry.bottomTintMode();
        } else {
            layer = entry.sideTexLayer();
            mode = entry.sideTintMode();
        }

        if (layer > 0) {
            return switch (mode) {
                case NONE -> 0xFFFFFF;
                case GRASS -> biome.grassRgb();
                case FOLIAGE -> biome.foliageRgb();
                case WATER -> resolveCalibratedWaterRgb(biome.waterRgb());
                case FIXED -> entry.fixedTintRgb();
            };
        }
        return resolveRgbForNormal(blockId, biomeId, false, normalIdx);
    }

    /**
     * Rebuilds immutable {@link ColorSnapshot} and {@link TextureAtlasSnapshot} from a live {@link ClientLevel}.
     */
    public void rebuild(Minecraft mc, ClientLevel level, Runnable onReloaded) {
        if (mc == null || level == null) {
            return;
        }
        rebuild(mc, level.registryAccess(), onReloaded);
    }

    /**
     * Rebuilds immutable {@link ColorSnapshot} and {@link TextureAtlasSnapshot} from any {@link RegistryAccess}
     * (pure CPU / zero OpenGL calls — safe to run during {@code LevelEvent.Load(ServerLevel)} for early world-entry meshing!).
     */
    public synchronized void rebuild(Minecraft mc, RegistryAccess registryAccess, Runnable onReloaded) {
        if (mc == null || registryAccess == null) {
            return;
        }

        BlockRenderDispatcher blockRenderer = mc.getBlockRenderer();
        BlockColors blockColors = mc.getBlockColors();
        ResourceManager resourceManager = mc.getResourceManager();
        TintProbeGetter tintProbe = new TintProbeGetter();
        RandomSource random = RandomSource.create(42L);

        List<byte[]> atlasLayers = new ArrayList<>(512);
        byte[] whiteLayer = new byte[LAYER_BYTES];
        Arrays.fill(whiteLayer, (byte) 0xFF);
        atlasLayers.add(whiteLayer); // Layer 0: solid white fallback

        Map<ResourceLocation, TextureStats> spriteStatsCache = new HashMap<>(2048);

        int waterLayer = 0;
        TextureStats waterStats = loadDirectTexture(WATER_STILL_TEX, resourceManager, atlasLayers);
        if (waterStats != null) {
            waterLayer = waterStats.texLayer();
        }

        int grassCompositeLayer = loadGrassSideComposite(resourceManager, atlasLayers);

        Map<String, BlockEntry> blockTable = new HashMap<>(1024);
        for (Block block : BuiltInRegistries.BLOCK) {
            String key = BuiltInRegistries.BLOCK.getKey(block).toString();
            BlockState state = block.defaultBlockState();
            BakedModel model = blockRenderer.getBlockModel(state);

            FaceSample topSample = sampleFace(model, state, Direction.UP, random, resourceManager, atlasLayers, spriteStatsCache);
            FaceSample sideSample = sampleFace(model, state, Direction.NORTH, random, resourceManager, atlasLayers, spriteStatsCache);
            FaceSample bottomSample = sampleFace(model, state, Direction.DOWN, random, resourceManager, atlasLayers, spriteStatsCache);

            TintInfo tintInfo = detectTint(blockColors, state, key, topSample.avgRgb(), tintProbe);
            boolean forceAllFaceTint = tintInfo.mode() == TintMode.FIXED || tintInfo.mode() == TintMode.FOLIAGE;
            TintMode topTint = (topSample.tinted() || forceAllFaceTint)
                    ? tintInfo.mode()
                    : (state.is(Blocks.GRASS_BLOCK) ? TintMode.GRASS : TintMode.NONE);
            TintMode sideTint = (sideSample.tinted() || forceAllFaceTint) ? tintInfo.mode() : TintMode.NONE;
            TintMode bottomTint = (bottomSample.tinted() || forceAllFaceTint) ? tintInfo.mode() : TintMode.NONE;

            int sideTexLayer = sideSample.texLayer();
            boolean grassOverlay = sideSample.overlayComposite();
            if (state.is(Blocks.GRASS_BLOCK) && !grassOverlay && grassCompositeLayer > 0) {
                sideTexLayer = grassCompositeLayer;
                grassOverlay = true;
            }
            boolean isFoliageBlock = block instanceof LeavesBlock
                    || key.contains("leaves")
                    || key.contains("foliage");

            blockTable.put(key, new BlockEntry(
                    topSample.avgRgb(),
                    topSample.accentRgb(),
                    topSample.roughness(),
                    topSample.texLayer(),
                    topTint,
                    sideSample.avgRgb(),
                    sideSample.accentRgb(),
                    sideSample.roughness(),
                    sideTexLayer,
                    sideTint,
                    bottomSample.avgRgb(),
                    bottomSample.accentRgb(),
                    bottomSample.roughness(),
                    bottomSample.texLayer(),
                    bottomTint,
                    tintInfo.fixedRgb(),
                    grassOverlay,
                    isFoliageBlock));
        }

        Map<String, BiomeEntry> biomeTable = buildBiomeTable(registryAccess);

        byte[] packed = new byte[atlasLayers.size() * LAYER_BYTES];
        for (int i = 0; i < atlasLayers.size(); i++) {
            System.arraycopy(atlasLayers.get(i), 0, packed, i * LAYER_BYTES, LAYER_BYTES);
        }

        this.atlasSnapshot = new TextureAtlasSnapshot(ATLAS_VERSION.incrementAndGet(), atlasLayers.size(), packed);
        this.snapshot = new ColorSnapshot(Map.copyOf(blockTable), Map.copyOf(biomeTable), waterLayer);
        if (onReloaded != null) {
            onReloaded.run();
        }
    }

    /**
     * Rebuilds only the per-world biome color table from {@code registryAccess} while preserving the resource-pack
     * block/atlas cache. Pure registry read (zero client-thread / OpenGL access), safe on any thread!
     */
    public synchronized void rebuildBiomesOnly(RegistryAccess registryAccess) {
        if (registryAccess == null) {
            return;
        }
        ColorSnapshot cur = this.snapshot;
        Map<String, BiomeEntry> biomeTable = buildBiomeTable(registryAccess);
        this.snapshot = new ColorSnapshot(cur.blocks(), Map.copyOf(biomeTable), cur.waterTexLayer());
    }

    private static Map<String, BiomeEntry> buildBiomeTable(RegistryAccess registryAccess) {
        Map<String, BiomeEntry> biomeTable = new HashMap<>(128);
        Registry<Biome> biomeRegistry = registryAccess.registryOrThrow(Registries.BIOME);
        for (Map.Entry<ResourceKey<Biome>, Biome> e : biomeRegistry.entrySet()) {
            String key = e.getKey().location().toString();
            Biome biome = e.getValue();
            biomeTable.put(key, new BiomeEntry(
                    biome.getGrassColor(0.0, 0.0) & 0xFFFFFF,
                    biome.getFoliageColor() & 0xFFFFFF,
                    biome.getWaterColor() & 0xFFFFFF));
        }
        return biomeTable;
    }

    public int blockTableSize() {
        return snapshot.blocks().size();
    }

    public int biomeTableSize() {
        return snapshot.biomes().size();
    }

    private static FaceSample sampleFace(
            BakedModel model,
            BlockState state,
            Direction dir,
            RandomSource random,
            ResourceManager resourceManager,
            List<byte[]> atlasLayers,
            Map<ResourceLocation, TextureStats> spriteStatsCache) {
        TextureAtlasSprite sprite = null;
        TextureAtlasSprite overlaySprite = null;
        boolean tinted = false;
        try {
            List<BakedQuad> quads = model.getQuads(state, dir, random, ModelData.EMPTY, null);
            if (quads.isEmpty()) {
                quads = model.getQuads(state, null, random, ModelData.EMPTY, null);
            }
            if (!quads.isEmpty()) {
                BakedQuad quad = quads.get(0);
                sprite = quad.getSprite();
                tinted = quad.isTinted();
                // Auto-detect dual-layer untinted-base + biome-tinted-overlay side blocks (vanilla & modded grass/moss sides!)
                if (dir.getAxis().isHorizontal() && quads.size() >= 2 && !tinted) {
                    for (int qi = 1; qi < quads.size(); qi++) {
                        BakedQuad cand = quads.get(qi);
                        if (cand.isTinted() && cand.getSprite() != null) {
                            overlaySprite = cand.getSprite();
                            break;
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Fall back to particle icon below
        }
        if (sprite == null) {
            try {
                sprite = model.getParticleIcon(ModelData.EMPTY);
            } catch (RuntimeException ignored) {
                sprite = null;
            }
        }

        TextureStats stats = extractSpriteStats(sprite, resourceManager, atlasLayers, spriteStatsCache);
        if (stats == null) {
            int mapRgb = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col & 0xFFFFFF;
            return new FaceSample(mapRgb, scaleRgb(mapRgb, 0.82f), 6, 0, tinted, false);
        }
        if (overlaySprite != null && atlasLayers.size() < MAX_TEXTURE_LAYERS) {
            int compLayer = buildSpriteOverlayComposite(sprite, overlaySprite, resourceManager, atlasLayers);
            if (compLayer > 0) {
                return new FaceSample(stats.avgRgb(), stats.accentRgb(), stats.roughness(), compLayer, false, true);
            }
        }
        return new FaceSample(stats.avgRgb(), stats.accentRgb(), stats.roughness(), stats.texLayer(), tinted, false);
    }

    private static int buildSpriteOverlayComposite(
            TextureAtlasSprite baseSprite,
            TextureAtlasSprite overlaySprite,
            ResourceManager resourceManager,
            List<byte[]> atlasLayers) {
        if (baseSprite == null || overlaySprite == null || atlasLayers.size() >= MAX_TEXTURE_LAYERS) {
            return 0;
        }
        byte[] baseRgba = extractSpriteRgba16x16(baseSprite, resourceManager, false);
        byte[] ovRgba = extractSpriteRgba16x16(overlaySprite, resourceManager, true);
        if (baseRgba == null || ovRgba == null) {
            return 0;
        }
        byte[] composite = new byte[LAYER_BYTES];
        boolean anyOverlay = false;
        for (int p = 0; p < TEX_SIZE * TEX_SIZE; p++) {
            int off = p * 4;
            int ovAlpha = ovRgba[off + 3] & 0xFF;
            if (ovAlpha >= 128) {
                composite[off] = ovRgba[off];
                composite[off + 1] = ovRgba[off + 1];
                composite[off + 2] = ovRgba[off + 2];
                composite[off + 3] = (byte) 0xFF;
                anyOverlay = true;
            } else {
                composite[off] = baseRgba[off];
                composite[off + 1] = baseRgba[off + 1];
                composite[off + 2] = baseRgba[off + 2];
                composite[off + 3] = 0;
            }
        }
        if (!anyOverlay) {
            return 0;
        }
        int layerIdx = atlasLayers.size();
        atlasLayers.add(composite);
        return layerIdx;
    }

    private static byte[] extractSpriteRgba16x16(
            TextureAtlasSprite sprite, ResourceManager resourceManager, boolean preserveTransparency) {
        SpriteContents contents;
        try {
            contents = sprite.contents();
        } catch (RuntimeException ignored) {
            return null;
        }
        // Wrap each source independently so Sodium/ModernFix closed NativeImages cleanly fall through to mip/resourceManager
        try {
            NativeImage orig = contents.getOriginalImage();
            if (orig != null) {
                byte[] res = extractRgba16x16(orig, preserveTransparency);
                if (res != null) {
                    return res;
                }
            }
        } catch (RuntimeException ignored) {
            // Fall through to mip level 0
        }
        try {
            if (contents.byMipLevel != null && contents.byMipLevel.length > 0 && contents.byMipLevel[0] != null) {
                byte[] res = extractRgba16x16(contents.byMipLevel[0], preserveTransparency);
                if (res != null) {
                    return res;
                }
            }
        } catch (RuntimeException ignored) {
            // Fall through to ResourceManager PNG
        }
        if (resourceManager != null) {
            try {
                ResourceLocation spriteId = contents.name();
                ResourceLocation texLoc = ResourceLocation.fromNamespaceAndPath(
                        spriteId.getNamespace(), "textures/" + spriteId.getPath() + ".png");
                Optional<Resource> res = resourceManager.getResource(texLoc);
                if (res.isPresent()) {
                    try (InputStream in = res.get().open(); NativeImage img = NativeImage.read(in)) {
                        return extractRgba16x16(img, preserveTransparency);
                    } catch (IOException ignored) {
                        return null;
                    }
                }
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        return null;
    }

    private static TextureStats extractSpriteStats(
            TextureAtlasSprite sprite,
            ResourceManager resourceManager,
            List<byte[]> atlasLayers,
            Map<ResourceLocation, TextureStats> spriteStatsCache) {
        if (sprite == null) {
            return null;
        }
        try {
            SpriteContents contents = sprite.contents();
            ResourceLocation spriteId = contents.name();
            if (spriteStatsCache.containsKey(spriteId)) {
                return spriteStatsCache.get(spriteId);
            }

            TextureStats stats = analyzeAndRegister(contents.getOriginalImage(), atlasLayers);
            if (stats == null && contents.byMipLevel != null && contents.byMipLevel.length > 0) {
                stats = analyzeAndRegister(contents.byMipLevel[0], atlasLayers);
            }
            if (stats == null && resourceManager != null) {
                ResourceLocation texLoc = ResourceLocation.fromNamespaceAndPath(
                        spriteId.getNamespace(), "textures/" + spriteId.getPath() + ".png");
                stats = loadDirectTexture(texLoc, resourceManager, atlasLayers);
            }
            spriteStatsCache.put(spriteId, stats);
            return stats;
        } catch (RuntimeException ignored) {
            // Sodium 0.8 / ModernFix may release NativeImage after atlas upload; caller falls back to MapColor
        }
        return null;
    }

    private static TextureStats loadDirectTexture(
            ResourceLocation texLoc,
            ResourceManager resourceManager,
            List<byte[]> atlasLayers) {
        if (resourceManager == null) {
            return null;
        }
        Optional<Resource> res = resourceManager.getResource(texLoc);
        if (res.isEmpty()) {
            return null;
        }
        try (InputStream in = res.get().open(); NativeImage img = NativeImage.read(in)) {
            return analyzeAndRegister(img, atlasLayers);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static int loadGrassSideComposite(ResourceManager resourceManager, List<byte[]> atlasLayers) {
        if (resourceManager == null || atlasLayers.size() >= MAX_TEXTURE_LAYERS) {
            return 0;
        }
        Optional<Resource> baseRes = resourceManager.getResource(GRASS_SIDE_TEX);
        Optional<Resource> overlayRes = resourceManager.getResource(GRASS_SIDE_OVERLAY_TEX);
        if (baseRes.isEmpty() || overlayRes.isEmpty()) {
            return 0;
        }
        try (InputStream baseIn = baseRes.get().open();
             NativeImage baseImg = NativeImage.read(baseIn);
             InputStream ovIn = overlayRes.get().open();
             NativeImage ovImg = NativeImage.read(ovIn)) {
            byte[] baseRgba = extractRgba16x16(baseImg, false);
            byte[] ovRgba = extractRgba16x16(ovImg, true);
            if (baseRgba == null || ovRgba == null) {
                return 0;
            }
            byte[] composite = new byte[LAYER_BYTES];
            for (int p = 0; p < TEX_SIZE * TEX_SIZE; p++) {
                int off = p * 4;
                int ovAlpha = ovRgba[off + 3] & 0xFF;
                if (ovAlpha >= 128) {
                    // Preserve exact grayscale blade detail of grass_block_side_overlay.png with mask alpha = 255!
                    composite[off] = ovRgba[off];
                    composite[off + 1] = ovRgba[off + 1];
                    composite[off + 2] = ovRgba[off + 2];
                    composite[off + 3] = (byte) 0xFF;
                } else {
                    // Untinted dirt base with mask alpha = 0
                    composite[off] = baseRgba[off];
                    composite[off + 1] = baseRgba[off + 1];
                    composite[off + 2] = baseRgba[off + 2];
                    composite[off + 3] = 0;
                }
            }
            int layerIdx = atlasLayers.size();
            atlasLayers.add(composite);
            return layerIdx;
        } catch (IOException | RuntimeException ignored) {
            return 0;
        }
    }

    private static TextureStats analyzeAndRegister(NativeImage image, List<byte[]> atlasLayers) {
        if (image == null) {
            return null;
        }
        try {
            int w = image.getWidth();
            int h = image.getHeight();
            int sampleH = (w > 0 && h > w && (h % w) == 0) ? w : h;

            // Distinguish semi-transparent blocks (ice, frosted_ice, stained_glass, honey, slime) from binary-cutout leaves
            int opaquePixels = 0;
            int semiTransPixels = 0;
            for (int y = 0; y < sampleH; y++) {
                for (int x = 0; x < w; x++) {
                    int alpha = (image.getPixelRGBA(x, y) >>> 24) & 0xFF;
                    if (alpha >= 128) {
                        opaquePixels++;
                    } else if (alpha >= 16) {
                        semiTransPixels++;
                    }
                }
            }
            boolean isSemiTransparent = semiTransPixels > 0 && (opaquePixels == 0 || semiTransPixels * 4 >= opaquePixels);
            int alphaThreshold = isSemiTransparent ? 16 : 128;

            long rSum = 0L;
            long gSum = 0L;
            long bSum = 0L;
            double lumSum = 0.0;
            int count = 0;
            for (int y = 0; y < sampleH; y++) {
                for (int x = 0; x < w; x++) {
                    int abgr = image.getPixelRGBA(x, y);
                    int alpha = (abgr >>> 24) & 0xFF;
                    if (alpha >= alphaThreshold) {
                        int r = abgr & 0xFF;
                        int g = (abgr >>> 8) & 0xFF;
                        int b = (abgr >>> 16) & 0xFF;
                        rSum += r;
                        gSum += g;
                        bSum += b;
                        lumSum += 0.299 * r + 0.587 * g + 0.114 * b;
                        count++;
                    }
                }
            }
            if (count <= 0) {
                return null;
            }
            int avgR = (int) (rSum / count);
            int avgG = (int) (gSum / count);
            int avgB = (int) (bSum / count);
            int avgRgb = (avgR << 16) | (avgG << 8) | avgB;
            double lumAvg = lumSum / count;

            double varSum = 0.0;
            long darkR = 0L;
            long darkG = 0L;
            long darkB = 0L;
            int darkCount = 0;
            for (int y = 0; y < sampleH; y++) {
                for (int x = 0; x < w; x++) {
                    int abgr = image.getPixelRGBA(x, y);
                    int alpha = (abgr >>> 24) & 0xFF;
                    if (alpha >= alphaThreshold) {
                        int r = abgr & 0xFF;
                        int g = (abgr >>> 8) & 0xFF;
                        int b = (abgr >>> 16) & 0xFF;
                        double lum = 0.299 * r + 0.587 * g + 0.114 * b;
                        double diff = lum - lumAvg;
                        varSum += diff * diff;
                        if (lum < lumAvg) {
                            darkR += r;
                            darkG += g;
                            darkB += b;
                            darkCount++;
                        }
                    }
                }
            }
            int accentRgb = darkCount > 0
                    ? (((int) (darkR / darkCount)) << 16) | (((int) (darkG / darkCount)) << 8) | ((int) (darkB / darkCount))
                    : scaleRgb(avgRgb, 0.82f);
            double stdDev = Math.sqrt(varSum / count);
            int roughness = Math.max(1, Math.min(15, (int) Math.round(stdDev / 3.8)));

            int layerIdx = 0;
            if (atlasLayers.size() < MAX_TEXTURE_LAYERS) {
                byte[] rgba16 = extractRgba16x16(image, false);
                if (rgba16 != null) {
                    layerIdx = atlasLayers.size();
                    atlasLayers.add(rgba16);
                }
            }
            return new TextureStats(avgRgb, accentRgb, roughness, layerIdx);
        } catch (RuntimeException ignored) {
            // Closed or unallocated NativeImage
        }
        return null;
    }

    private static byte[] extractRgba16x16(NativeImage image, boolean preserveTransparency) {
        int w = image.getWidth();
        int h = image.getHeight();
        if (w <= 0 || h <= 0) {
            return null;
        }
        int frameSize = (h > w && (h % w) == 0) ? w : Math.min(w, h);
        int opaquePixels = 0;
        int semiTransPixels = 0;
        for (int y = 0; y < frameSize; y++) {
            for (int x = 0; x < frameSize; x++) {
                int a = (image.getPixelRGBA(x, y) >>> 24) & 0xFF;
                if (a >= 128) {
                    opaquePixels++;
                } else if (a >= 16) {
                    semiTransPixels++;
                }
            }
        }
        // Semi-transparent blocks (ice, frosted_ice, stained_glass, honey, slime) keep ALL pixels with alpha >= 16!
        boolean isSemiTransparent = !preserveTransparency
                && semiTransPixels > 0
                && (opaquePixels == 0 || semiTransPixels * 4 >= opaquePixels);
        int alphaThreshold = isSemiTransparent ? 16 : 128;

        long rSum = 0L;
        long gSum = 0L;
        long bSum = 0L;
        int validCount = 0;
        for (int y = 0; y < frameSize; y++) {
            for (int x = 0; x < frameSize; x++) {
                int abgr = image.getPixelRGBA(x, y);
                if (((abgr >>> 24) & 0xFF) >= alphaThreshold) {
                    rSum += abgr & 0xFF;
                    gSum += (abgr >>> 8) & 0xFF;
                    bSum += (abgr >>> 16) & 0xFF;
                    validCount++;
                }
            }
        }
        if (validCount == 0 && !preserveTransparency) {
            return null;
        }
        // Only true binary-cutout foliage (leaves with >15% alpha==0 holes) gets deep 0.36x canopy shadow fill!
        // Semi-transparent blocks (ice, glass) keep bright natural fill (0.92x) so ice NEVER looks like dark stone!
        int totalFramePixels = frameSize * frameSize;
        float holeShadowScale = isSemiTransparent
                ? 0.92f
                : ((validCount * 100 < totalFramePixels * 85) ? 0.36f : 0.62f);
        int fillR = validCount > 0 ? Math.min(255, Math.round((rSum / (float) validCount) * holeShadowScale)) : 0;
        int fillG = validCount > 0 ? Math.min(255, Math.round((gSum / (float) validCount) * holeShadowScale)) : 0;
        int fillB = validCount > 0 ? Math.min(255, Math.round((bSum / (float) validCount) * holeShadowScale)) : 0;

        byte[] out = new byte[LAYER_BYTES];
        for (int ty = 0; ty < TEX_SIZE; ty++) {
            int y0 = (ty * frameSize) / TEX_SIZE;
            int y1 = Math.max(y0 + 1, ((ty + 1) * frameSize) / TEX_SIZE);
            for (int tx = 0; tx < TEX_SIZE; tx++) {
                int x0 = (tx * frameSize) / TEX_SIZE;
                int x1 = Math.max(x0 + 1, ((tx + 1) * frameSize) / TEX_SIZE);

                long cr = 0L;
                long cg = 0L;
                long cb = 0L;
                long ca = 0L;
                int cnt = 0;
                int total = 0;
                for (int sy = y0; sy < y1; sy++) {
                    for (int sx = x0; sx < x1; sx++) {
                        int abgr = image.getPixelRGBA(sx, sy);
                        int a = (abgr >>> 24) & 0xFF;
                        total++;
                        if (a >= alphaThreshold) {
                            cr += abgr & 0xFF;
                            cg += (abgr >>> 8) & 0xFF;
                            cb += (abgr >>> 16) & 0xFF;
                            ca += a;
                            cnt++;
                        }
                    }
                }
                int off = ((ty * TEX_SIZE) + tx) * 4;
                if (cnt > 0) {
                    out[off] = (byte) (cr / cnt);
                    out[off + 1] = (byte) (cg / cnt);
                    out[off + 2] = (byte) (cb / cnt);
                    out[off + 3] = preserveTransparency ? (byte) (ca / total) : (byte) 0xFF;
                } else if (preserveTransparency) {
                    out[off] = 0;
                    out[off + 1] = 0;
                    out[off + 2] = 0;
                    out[off + 3] = 0;
                } else {
                    out[off] = (byte) fillR;
                    out[off + 1] = (byte) fillG;
                    out[off + 2] = (byte) fillB;
                    out[off + 3] = (byte) 0xFF;
                }
            }
        }
        return out;
    }

    private static TextureAtlasSnapshot createFallbackAtlas() {
        byte[] white = new byte[LAYER_BYTES];
        Arrays.fill(white, (byte) 0xFF);
        return new TextureAtlasSnapshot(0L, 1, white);
    }

    private static TintInfo detectTint(
            BlockColors blockColors, BlockState state, String blockKey, int topAvgRgb, TintProbeGetter probe) {
        if (!state.getFluidState().isEmpty()) {
            return new TintInfo(TintMode.WATER, 0xFFFFFF);
        }
        probe.reset();
        TintInfo probed = new TintInfo(TintMode.NONE, 0xFFFFFF);
        try {
            int color = blockColors.getColor(state, probe, BlockPos.ZERO, 0);
            if (probe.detected != TintMode.NONE) {
                probed = new TintInfo(probe.detected, 0xFFFFFF);
            } else if (color != -1 && (color & 0xFFFFFF) != 0xFFFFFF) {
                probed = new TintInfo(TintMode.FIXED, color & 0xFFFFFF);
            }
        } catch (RuntimeException ignored) {
            // Season/biome mods (e.g. Serene Seasons) may reject non-Level BlockAndTintGetter probes
        }

        // Guarantee grayscale vanilla & modded leaves never render as gray blocks when season mods intercept BlockColors
        if (state.is(Blocks.BIRCH_LEAVES)) {
            if (probed.mode() == TintMode.NONE || (probed.mode() == TintMode.FIXED && isGrayscaleRgb(probed.fixedRgb()))) {
                return new TintInfo(TintMode.FIXED, 0x80A755);
            }
        } else if (state.is(Blocks.SPRUCE_LEAVES)) {
            if (probed.mode() == TintMode.NONE || (probed.mode() == TintMode.FIXED && isGrayscaleRgb(probed.fixedRgb()))) {
                return new TintInfo(TintMode.FIXED, 0x619961);
            }
        } else if (probed.mode() == TintMode.NONE
                && (state.getBlock() instanceof LeavesBlock || (blockKey != null && blockKey.contains("leaves")))
                && isGrayscaleRgb(topAvgRgb)) {
            return new TintInfo(TintMode.FOLIAGE, 0xFFFFFF);
        }
        return probed;
    }

    private static boolean isGrayscaleRgb(int rgb) {
        int r = (rgb >>> 16) & 0xFF;
        int g = (rgb >>> 8) & 0xFF;
        int b = rgb & 0xFF;
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        return (max - min) <= 22;
    }

    private static int resolveCalibratedWaterRgb(int biomeWaterRgb) {
        int harmonized = blendRgb(biomeWaterRgb, WATER_HARMONIZE_RGB, 0.38f);
        return scaleRgb(harmonized, WATER_BRIGHTNESS_SCALE);
    }

    private static int applyTint(int baseRgb, TintMode mode, BiomeEntry biome, int fixedTintRgb) {
        return switch (mode) {
            case NONE -> baseRgb;
            case GRASS -> multiplyRgb(baseRgb, biome.grassRgb());
            case FOLIAGE -> multiplyRgb(baseRgb, biome.foliageRgb());
            case WATER -> resolveCalibratedWaterRgb(biome.waterRgb());
            case FIXED -> multiplyRgb(baseRgb, fixedTintRgb);
        };
    }

    private static int multiplyRgb(int a, int b) {
        int r = (((a >>> 16) & 0xFF) * ((b >>> 16) & 0xFF)) / 255;
        int g = (((a >>> 8) & 0xFF) * ((b >>> 8) & 0xFF)) / 255;
        int bl = ((a & 0xFF) * (b & 0xFF)) / 255;
        return (r << 16) | (g << 8) | bl;
    }

    private static int blendRgb(int a, int b, float t) {
        float inv = 1.0f - t;
        int r = Math.min(255, Math.round((((a >>> 16) & 0xFF) * inv) + (((b >>> 16) & 0xFF) * t)));
        int g = Math.min(255, Math.round((((a >>> 8) & 0xFF) * inv) + (((b >>> 8) & 0xFF) * t)));
        int bl = Math.min(255, Math.round(((a & 0xFF) * inv) + ((b & 0xFF) * t)));
        return (r << 16) | (g << 8) | bl;
    }

    private static int scaleRgb(int rgb, float factor) {
        int r = Math.min(255, Math.round(((rgb >>> 16) & 0xFF) * factor));
        int g = Math.min(255, Math.round(((rgb >>> 8) & 0xFF) * factor));
        int b = Math.min(255, Math.round((rgb & 0xFF) * factor));
        return (r << 16) | (g << 8) | b;
    }

    private record TintInfo(TintMode mode, int fixedRgb) {
    }

    private record TextureStats(int avgRgb, int accentRgb, int roughness, int texLayer) {
    }

    private record FaceSample(
            int avgRgb, int accentRgb, int roughness, int texLayer, boolean tinted, boolean overlayComposite) {
    }

    private static final class TintProbeGetter implements BlockAndTintGetter {
        private TintMode detected = TintMode.NONE;

        private void reset() {
            this.detected = TintMode.NONE;
        }

        @Override
        public float getShade(Direction direction, boolean shade) {
            return 1.0f;
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return null;
        }

        @Override
        public int getBlockTint(BlockPos pos, net.minecraft.world.level.ColorResolver colorResolver) {
            if (colorResolver == BiomeColors.GRASS_COLOR_RESOLVER) {
                detected = TintMode.GRASS;
            } else if (colorResolver == BiomeColors.FOLIAGE_COLOR_RESOLVER) {
                detected = TintMode.FOLIAGE;
            } else if (colorResolver == BiomeColors.WATER_COLOR_RESOLVER) {
                detected = TintMode.WATER;
            }
            return 0xFFFFFF;
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return Blocks.AIR.defaultBlockState();
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return Fluids.EMPTY.defaultFluidState();
        }

        @Override
        public int getHeight() {
            return 1;
        }

        @Override
        public int getMinBuildHeight() {
            return 0;
        }
    }
}
