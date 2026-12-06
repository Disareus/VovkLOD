package com.disareus.vovklod.producer;

import com.disareus.vovklod.core.downsample.VoxelMipDownsampler;
import com.disareus.vovklod.core.mesh.VoxelGreedyMesher;
import com.disareus.vovklod.core.model.CanonicalPalette;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.core.model.VoxelSection;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Ultra-fast off-server 3D LOD terrain synthesizer.
 *
 * <p>For noise-based generators (vanilla Overworld, Terralith, Tectonic, Lithostitched, etc.), evaluates
 * {@link NoiseRouter#finalDensity()} directly with a coarse-to-fine vertical binary search across a shared
 * tile-level anchor grid ({@code 5x5} or {@code 9x9} anchors per {@code 4x4}-chunk tile), then bilinearly
 * interpolates smooth terrain slopes and floating islands across all missing chunks in the tile.
 */
public final class NoiseColumnLodGenerator {
    private static final int SKY_ISLAND_CHECK_ABOVE_SEA = 24;
    private static final int SKY_ISLAND_PROBE_DROP = 40;
    private static final int MAX_EXPOSED_CLIFF_EVAL_DEPTH = 48;
    private static final ThreadLocal<SynthScratch> SYNTH_SCRATCH = ThreadLocal.withInitial(SynthScratch::new);

    private static final class SynthScratch {
        final int[] colGroundY = new int[256];
        final int[] colIslandBot = new int[256];
        final int[] colIslandTop = new int[256];
        final int[] colCanopyTopY = new int[256];
        final TreeCanopyStyle[] colCanopyStyle = new TreeCanopyStyle[256];
        final String[] colBiomeKey = new String[256];
        final Biome[] colBiomeObj = new Biome[256];
        final int[] colBiomeId = new int[256];
        int[] coarseGroundY = new int[0];
        int[] coarseIslandBot = new int[0];
        int[] coarseIslandTop = new int[0];
        int[] coarseCanopyTopY = new int[0];
        TreeCanopyStyle[] coarseCanopyStyle = new TreeCanopyStyle[0];
        String[] coarseBiomeKey = new String[0];
        Biome[] coarseBiomeObj = new Biome[0];
        int[] coarseBiomeId = new int[0];
        final List<ProceduralTree> chunkTrees = new ArrayList<>(16);

        void ensureCoarseColumns(int xzCount) {
            if (coarseGroundY.length < xzCount) {
                coarseGroundY = new int[xzCount];
                coarseIslandBot = new int[xzCount];
                coarseIslandTop = new int[xzCount];
                coarseCanopyTopY = new int[xzCount];
                coarseCanopyStyle = new TreeCanopyStyle[xzCount];
                coarseBiomeKey = new String[xzCount];
                coarseBiomeObj = new Biome[xzCount];
                coarseBiomeId = new int[xzCount];
            }
        }
        final int[] sectionScratch = new int[VoxelSection.VOLUME];
        final Object2IntOpenHashMap<String> blockIdCache = new Object2IntOpenHashMap<>(64);
        final Object2IntOpenHashMap<String> biomeIdCache = new Object2IntOpenHashMap<>(32);
        final RealSurfaceRuleEvaluator.EvalContext surfaceEvalCtx = new RealSurfaceRuleEvaluator.EvalContext();
        boolean sectionDirty;

        SynthScratch() {
            blockIdCache.defaultReturnValue(-1);
            biomeIdCache.defaultReturnValue(-1);
        }
    }

    /**
     * Releases thread-local synthesis scratch buffers for the current thread (call in worker thread {@code finally} blocks).
     */
    public static void clearThreadScratch() {
        SYNTH_SCRATCH.remove();
    }

    private static int cachedRegister(CanonicalPalette palette, Object2IntOpenHashMap<String> cache, String key) {
        int id = cache.getInt(key);
        if (id >= 0) {
            return id;
        }
        id = palette.getOrRegister(key);
        cache.put(key, id);
        return id;
    }

    public record SurfaceBlocks(String topBlock, String subBlock, String waterTopBlock) {
    }

    /**
     * Biome-specific procedural tree canopy specification for fast Turbo-pass forest synthesis.
     */
    public record TreeCanopyStyle(
            String leafBlock,
            String logBlock,
            float density,
            int minHeight,
            int maxHeight,
            int radius,
            boolean conical,
            boolean snowyTop,
            int maxTreeY) {
    }

    private record ProceduralTree(
            int lx,
            int baseY,
            int lz,
            int topY,
            int biomeId,
            TreeCanopyStyle style) {
    }

    /**
     * Terrain column summary sampled at a single tile-grid anchor point.
     */
    public record AnchorSample(int groundY, int islandBottomY, int islandTopY, String biomeKey, Biome biomeObj) {
        public AnchorSample(int groundY, int islandBottomY, int islandTopY, String biomeKey) {
            this(groundY, islandBottomY, islandTopY, biomeKey, null);
        }

        public boolean isVoid() {
            return groundY == Integer.MIN_VALUE && islandBottomY == Integer.MIN_VALUE;
        }

        public boolean hasIsland() {
            return islandBottomY != Integer.MIN_VALUE && islandTopY >= islandBottomY;
        }
    }

    private static final int BF_FROZEN_WATER = 1 << 0;
    private static final int BF_BADLANDS = 1 << 1;
    private static final int BF_ICE_SPIKES = 1 << 2;
    private static final int BF_GLACIAL_CLIFF = 1 << 3;
    private static final int BF_DESERT_OR_BEACH = 1 << 4;
    private static final int BF_CALCITE_CLIFF = 1 << 5;
    private static final int BF_PEAKS_OR_JAGGED = 1 << 6;
    private static final int BF_SNOWY = 1 << 7;
    private static final int BF_PODZOL = 1 << 8;
    private static final int BF_MUSHROOM = 1 << 9;
    private static final int BF_WARM_HIGH = 1 << 10;
    private static final int BF_STONY = 1 << 11;
    private static final int BF_WOODED_BADLANDS = 1 << 12;
    private static final int BF_VOLCANIC_BLACKSTONE = 1 << 13;
    private static final int BF_WHITE_CLIFF = 1 << 14;
    private static final int BF_GRAVELLY = 1 << 15;

    private record BiomeSynthProfile(
            int flags,
            String waterTopBlock,
            SurfaceBlocks flatDefaultSurface,
            SurfaceBlocks underwaterShallow,
            SurfaceBlocks underwaterDeep,
            SurfaceBlocks steepCliffSurface,
            TreeCanopyStyle treeStyle) {
    }

    private static final ConcurrentHashMap<String, BiomeSynthProfile> BIOME_PROFILE_CACHE = new ConcurrentHashMap<>(128);
    private static final BiomeSynthProfile DEFAULT_BIOME_PROFILE = computeBiomeProfile("minecraft:plains");

    private static BiomeSynthProfile profileForBiome(String biomeKey) {
        if (biomeKey == null || biomeKey.isEmpty()) {
            return DEFAULT_BIOME_PROFILE;
        }
        BiomeSynthProfile cached = BIOME_PROFILE_CACHE.get(biomeKey);
        if (cached != null) {
            return cached;
        }
        BiomeSynthProfile computed = computeBiomeProfile(biomeKey);
        if (BIOME_PROFILE_CACHE.size() < 4096) {
            BIOME_PROFILE_CACHE.putIfAbsent(biomeKey, computed);
        }
        return computed;
    }

    private static BiomeSynthProfile computeBiomeProfile(String biomeKey) {
        String key = (biomeKey != null && !biomeKey.isEmpty()) ? biomeKey.toLowerCase(Locale.ROOT) : "minecraft:plains";
        int flags = 0;
        if (key.contains("frozen_ocean") || key.contains("frozen_river") || key.contains("deep_frozen_ocean")) {
            flags |= BF_FROZEN_WATER;
        }
        if (key.contains("badlands") || key.contains("mesa") || key.contains("canyon")
                || key.contains("bryce") || key.contains("painted")) {
            flags |= BF_BADLANDS;
            if (key.contains("wooded_badlands")) {
                flags |= BF_WOODED_BADLANDS;
            }
        }
        if (key.contains("volcanic") || key.contains("basalt") || key.contains("caldera")
                || key.contains("blackstone") || key.contains("obsidian") || key.contains("ash")
                || key.contains("magma") || key.contains("scorched")) {
            flags |= BF_VOLCANIC_BLACKSTONE;
        }
        if (key.contains("white_cliff") || key.contains("calcite") || key.contains("chalk") || key.contains("marble")) {
            flags |= BF_WHITE_CLIFF;
        }
        if (key.contains("gravelly")) {
            flags |= BF_GRAVELLY;
        }
        if (key.contains("ice_spikes")) {
            flags |= BF_ICE_SPIKES;
        }
        if (key.contains("frozen") || key.contains("ice") || key.contains("glacial") || key.contains("glacier")) {
            flags |= BF_GLACIAL_CLIFF;
        }
        if (key.contains("desert") || key.contains("beach")) {
            flags |= BF_DESERT_OR_BEACH;
        }
        if (key.contains("peaks") || key.contains("stony")) {
            flags |= BF_CALCITE_CLIFF;
        }
        if (key.contains("peaks") || key.contains("jagged")) {
            flags |= BF_PEAKS_OR_JAGGED;
        }
        if (key.contains("snow") || key.contains("frozen") || key.contains("ice") || key.contains("grove")
                || key.contains("alpine") || key.contains("glacial") || key.contains("tundra")) {
            flags |= BF_SNOWY;
        }
        if (key.contains("old_growth") || key.contains("redwood") || key.contains("giant")) {
            flags |= BF_PODZOL;
        }
        if (key.contains("mushroom")) {
            flags |= BF_MUSHROOM;
        }
        if (key.contains("savanna") || key.contains("jungle") || key.contains("swamp")) {
            flags |= BF_WARM_HIGH;
        }
        if (key.contains("stony")) {
            flags |= BF_STONY;
        }

        String waterTop = (flags & BF_FROZEN_WATER) != 0 ? "minecraft:ice" : "minecraft:water";
        SurfaceBlocks underwaterShallow = new SurfaceBlocks("minecraft:sand", "minecraft:sandstone", waterTop);
        SurfaceBlocks underwaterDeep = new SurfaceBlocks("minecraft:gravel", "minecraft:stone", waterTop);
        SurfaceBlocks steepCliff;
        if ((flags & BF_VOLCANIC_BLACKSTONE) != 0) {
            steepCliff = new SurfaceBlocks("minecraft:blackstone", "minecraft:basalt", waterTop);
        } else if ((flags & BF_WHITE_CLIFF) != 0) {
            steepCliff = new SurfaceBlocks("minecraft:calcite", "minecraft:diorite", waterTop);
        } else if ((flags & BF_GLACIAL_CLIFF) != 0) {
            steepCliff = new SurfaceBlocks("minecraft:packed_ice", "minecraft:packed_ice", waterTop);
        } else if ((flags & BF_DESERT_OR_BEACH) != 0) {
            steepCliff = new SurfaceBlocks("minecraft:sandstone", "minecraft:sandstone", waterTop);
        } else {
            steepCliff = new SurfaceBlocks("minecraft:stone", "minecraft:stone", waterTop);
        }
        SurfaceBlocks flatDefault;
        if ((flags & BF_VOLCANIC_BLACKSTONE) != 0) {
            flatDefault = new SurfaceBlocks("minecraft:basalt", "minecraft:blackstone", waterTop);
        } else if ((flags & BF_WHITE_CLIFF) != 0) {
            flatDefault = new SurfaceBlocks("minecraft:calcite", "minecraft:diorite", waterTop);
        } else if ((flags & BF_ICE_SPIKES) != 0) {
            flatDefault = new SurfaceBlocks("minecraft:snow_block", "minecraft:packed_ice", waterTop);
        } else if ((flags & BF_PEAKS_OR_JAGGED) != 0) {
            flatDefault = new SurfaceBlocks("minecraft:snow_block", "minecraft:stone", waterTop);
        } else if ((flags & BF_SNOWY) != 0) {
            flatDefault = new SurfaceBlocks("minecraft:snow_block", "minecraft:dirt", waterTop);
        } else if ((flags & BF_DESERT_OR_BEACH) != 0) {
            flatDefault = new SurfaceBlocks("minecraft:sand", "minecraft:sandstone", waterTop);
        } else if ((flags & BF_GRAVELLY) != 0) {
            flatDefault = new SurfaceBlocks("minecraft:gravel", "minecraft:stone", waterTop);
        } else if ((flags & BF_PODZOL) != 0) {
            flatDefault = new SurfaceBlocks("minecraft:podzol", "minecraft:dirt", waterTop);
        } else if ((flags & BF_MUSHROOM) != 0) {
            flatDefault = new SurfaceBlocks("minecraft:mycelium", "minecraft:dirt", waterTop);
        } else if ((flags & BF_STONY) != 0) {
            flatDefault = new SurfaceBlocks("minecraft:stone", "minecraft:stone", waterTop);
        } else {
            flatDefault = new SurfaceBlocks("minecraft:grass_block", "minecraft:dirt", waterTop);
        }
        TreeCanopyStyle treeStyle = computeTreeCanopyStyle(key);
        return new BiomeSynthProfile(flags, waterTop, flatDefault, underwaterShallow, underwaterDeep, steepCliff, treeStyle);
    }

    private static TreeCanopyStyle computeTreeCanopyStyle(String key) {
        if (key.contains("wooded_badlands")) {
            return new TreeCanopyStyle("minecraft:oak_leaves", "minecraft:oak_log", 0.34f, 5, 7, 2, false, false, 140);
        }
        // Check mangrove & tropical/jungle biomes BEFORE generic keywords ("grove", "old_growth", "giant", "swamp")
        // so mangrove_swamp, bamboo_grove, giant_jungle, palm_grove, etc. NEVER misclassify as spruce/pine!
        if (key.contains("mangrove")) {
            return new TreeCanopyStyle("minecraft:mangrove_leaves", "minecraft:mangrove_log", 0.42f, 5, 8, 2, false, false, 100);
        }
        if (key.contains("jungle") || key.contains("bamboo") || key.contains("rainforest")
                || key.contains("tropical") || key.contains("tropics") || key.contains("palm") || key.contains("monsoon")) {
            return new TreeCanopyStyle("minecraft:jungle_leaves", "minecraft:jungle_log", 0.72f, 7, 12, 2, false, false, 148);
        }
        if (key.contains("ocean") || key.contains("river") || key.contains("beach") || key.contains("desert")
                || key.contains("badlands") || key.contains("mesa") || key.contains("canyon")
                || key.contains("plains") || key.contains("meadow") || key.contains("mushroom")
                || key.contains("ice_spikes") || key.contains("stony") || key.contains("peaks")
                || key.contains("jagged") || key.contains("barren") || key.contains("wasteland")
                || key.contains("tundra") || key.contains("glacier") || key.contains("void")) {
            return null;
        }
        if (key.contains("cherry") || key.contains("sakura") || key.contains("blossom")) {
            return new TreeCanopyStyle("minecraft:cherry_leaves", "minecraft:cherry_log", 0.44f, 5, 8, 2, false, false, 146);
        }
        if (key.contains("dark_forest") || key.contains("roofed") || key.contains("spooky") || key.contains("shadow")) {
            return new TreeCanopyStyle("minecraft:dark_oak_leaves", "minecraft:dark_oak_log", 0.74f, 6, 9, 2, false, false, 134);
        }
        if (key.contains("birch") || key.contains("aspen")) {
            return new TreeCanopyStyle("minecraft:birch_leaves", "minecraft:birch_log", 0.46f, 5, 8, 2, false, false, 136);
        }
        if (key.contains("swamp") || key.contains("marsh") || key.contains("bog") || key.contains("bayou")) {
            return new TreeCanopyStyle("minecraft:oak_leaves", "minecraft:oak_log", 0.30f, 5, 7, 2, false, false, 96);
        }
        if (key.contains("savanna") || key.contains("steppe") || key.contains("shrub") || key.contains("brushland")) {
            return new TreeCanopyStyle("minecraft:acacia_leaves", "minecraft:acacia_log", 0.16f, 5, 7, 2, false, false, 132);
        }
        if (key.contains("taiga") || key.contains("pine") || key.contains("spruce") || key.contains("redwood")
                || key.contains("boreal") || key.contains("alpine") || key.contains("cedar")
                || ((key.contains("grove") || key.contains("old_growth") || key.contains("giant"))
                        && !key.contains("lush") && !key.contains("warm") && !key.contains("oasis"))) {
            boolean snowy = key.contains("snow") || key.contains("grove") || key.contains("frozen") || key.contains("alpine");
            int maxH = (key.contains("old_growth") || key.contains("redwood") || key.contains("giant")) ? 12 : 9;
            return new TreeCanopyStyle("minecraft:spruce_leaves", "minecraft:spruce_log", 0.52f, 6, maxH, 2, true, snowy, 150);
        }
        if (key.contains("forest") || key.contains("wood") || key.contains("timber") || key.contains("orchard")
                || key.contains("autumn") || key.contains("maple") || key.contains("highland") || key.contains("hills")
                || key.contains("lush")) {
            return new TreeCanopyStyle("minecraft:oak_leaves", "minecraft:oak_log", 0.48f, 5, 8, 2, false, false, 136);
        }
        return null;
    }

    private static final TreeCanopyStyle WARM_JUNGLE_FALLBACK_TREE =
            new TreeCanopyStyle("minecraft:jungle_leaves", "minecraft:jungle_log", 0.58f, 6, 10, 2, false, false, 144);

    /**
     * Temperature-guarded tree canopy selector: prevents modded warm/tropical biomes (baseTemperature &gt;= 0.85)
     * from ever rendering cold spruce/snowy trees even if their registry ID uses generic words like "grove" or "giant".
     */
    private static TreeCanopyStyle classifyTreeCanopy(String biomeKey, Biome biomeObj) {
        TreeCanopyStyle base = classifyTreeCanopy(biomeKey);
        if (base != null && biomeObj != null && biomeObj.getBaseTemperature() >= 0.82f) {
            if ("minecraft:spruce_leaves".equals(base.leafBlock()) || base.snowyTop()) {
                return WARM_JUNGLE_FALLBACK_TREE;
            }
        }
        return base;
    }

    private static final String[] FLOWER_FOREST_PALETTE = {
            "minecraft:poppy", "minecraft:dandelion", "minecraft:allium", "minecraft:azure_bluet",
            "minecraft:red_tulip", "minecraft:orange_tulip", "minecraft:white_tulip", "minecraft:pink_tulip",
            "minecraft:oxeye_daisy", "minecraft:cornflower", "minecraft:lily_of_the_valley"
    };
    private static final String[] MEADOW_FLOWER_PALETTE = {
            "minecraft:dandelion", "minecraft:cornflower", "minecraft:allium", "minecraft:azure_bluet",
            "minecraft:oxeye_daisy", "minecraft:poppy", "minecraft:short_grass", "minecraft:tall_grass"
    };
    private static final String[] PLAINS_FLORA_PALETTE = {
            "minecraft:short_grass", "minecraft:short_grass", "minecraft:short_grass", "minecraft:tall_grass",
            "minecraft:dandelion", "minecraft:poppy", "minecraft:oxeye_daisy", "minecraft:cornflower"
    };

    /**
     * Deterministically selects biome-appropriate grass/flower flora for procedural Turbo terrain at {@code (wx, wz)},
     * or {@code null} if this column remains open grass.
     */
    static String pickProceduralGroundFlora(String biomeKey, int wx, int wz, int worldY, int seaLevel) {
        if (biomeKey == null || worldY < seaLevel || worldY > 142) {
            return null;
        }
        String k = biomeKey.toLowerCase(Locale.ROOT);
        if (k.contains("ocean") || k.contains("river") || k.contains("beach") || k.contains("desert")
                || k.contains("badlands") || k.contains("mesa") || k.contains("canyon") || k.contains("stony")
                || k.contains("peaks") || k.contains("jagged") || k.contains("snow") || k.contains("frozen")
                || k.contains("ice") || k.contains("glacier") || k.contains("volcanic") || k.contains("basalt")
                || k.contains("blackstone") || k.contains("mushroom")) {
            return null;
        }
        int h = hash2d(wx * 3 + 17, wz * 3 - 29);
        int roll = h & 0xFF;
        // Patch-level coherence (4x4 cell) creates natural flower clusters and grass meadows instead of random static!
        int patchHash = hash2d((wx >> 2) + 71, (wz >> 2) - 43);
        int patchRoll = patchHash & 0xFF;

        if (k.contains("flower_forest") || k.contains("blooming") || k.contains("lavender")) {
            if (roll < 72) {
                return FLOWER_FOREST_PALETTE[((patchHash >>> 8) + ((h >>> 12) & 1)) % FLOWER_FOREST_PALETTE.length];
            }
            return (roll < 120) ? "minecraft:short_grass" : null;
        }
        if (k.contains("cherry") || k.contains("sakura") || k.contains("blossom")) {
            if (roll < 84) {
                return "minecraft:pink_petals";
            }
            return (roll < 118) ? "minecraft:short_grass" : null;
        }
        if (k.contains("meadow")) {
            if (patchRoll < 150 && roll < 68) {
                return MEADOW_FLOWER_PALETTE[(patchHash >>> 8) % MEADOW_FLOWER_PALETTE.length];
            }
            return (roll < 112) ? "minecraft:short_grass" : null;
        }
        if (k.contains("sunflower")) {
            if (patchRoll < 120 && roll < 52) {
                return "minecraft:sunflower";
            }
            return (roll < 110) ? "minecraft:short_grass" : null;
        }
        if (k.contains("plains")) {
            if (patchRoll < 130 && roll < 54) {
                return PLAINS_FLORA_PALETTE[((patchHash >>> 8) + ((h >>> 10) & 3)) % PLAINS_FLORA_PALETTE.length];
            }
            return null;
        }
        if (k.contains("savanna") || k.contains("steppe")) {
            return (roll < 64) ? ((roll < 24) ? "minecraft:tall_grass" : "minecraft:short_grass") : null;
        }
        if (k.contains("taiga") || k.contains("spruce") || k.contains("pine") || k.contains("redwood")) {
            return (roll < 42) ? "minecraft:fern" : null;
        }
        if (k.contains("swamp") || k.contains("marsh") || k.contains("jungle") || k.contains("forest") || k.contains("birch")) {
            if (k.contains("swamp") && roll < 18) {
                return "minecraft:blue_orchid";
            }
            return (roll < 44) ? ((roll < 12) ? "minecraft:fern" : "minecraft:short_grass") : null;
        }
        return null;
    }

    private NoiseColumnLodGenerator() {
    }

    /**
     * Classifies biome-appropriate surface, subsurface, and water-cap block IDs for a terrain column.
     */
    public static SurfaceBlocks classifySurface(String biomeKey, int worldY, int seaLevel, boolean underwater) {
        return classifySurface(biomeKey, worldY, seaLevel, underwater, 0.0f);
    }

    /**
     * Classifies biome- and slope-aware surface blocks in O(1) via cached {@link BiomeSynthProfile} bitflags.
     */
    public static SurfaceBlocks classifySurface(
            String biomeKey, int worldY, int seaLevel, boolean underwater, float slopePerBlock) {
        BiomeSynthProfile prof = profileForBiome(biomeKey);
        if (underwater) {
            return (worldY >= seaLevel - 8) ? prof.underwaterShallow() : prof.underwaterDeep();
        }
        int flags = prof.flags();
        if ((flags & BF_BADLANDS) != 0) {
            String band = RealSurfaceRuleEvaluator.fallbackClayBand(worldY);
            String subBand = RealSurfaceRuleEvaluator.fallbackClayBand(worldY - 1);
            if ((flags & BF_WOODED_BADLANDS) != 0 && worldY >= seaLevel + 34 && slopePerBlock < 1.15f) {
                return new SurfaceBlocks("minecraft:coarse_dirt", subBand, prof.waterTopBlock());
            }
            // In vanilla Badlands, red_sand only sits on low valley floors (Y <= seaLevel + 11 == 74);
            // plateaus, ceramic hills, and cliffs are layered terracotta bands!
            if (worldY <= seaLevel + 11 && slopePerBlock < 1.15f) {
                return new SurfaceBlocks("minecraft:red_sand", subBand, prof.waterTopBlock());
            }
            return new SurfaceBlocks(band, subBand, prof.waterTopBlock());
        }
        if ((flags & BF_VOLCANIC_BLACKSTONE) != 0) {
            int stratum = Math.floorMod(worldY, 9);
            String top = (slopePerBlock >= 1.10f || stratum < 4) ? "minecraft:blackstone"
                    : (stratum < 7 ? "minecraft:basalt" : "minecraft:deepslate");
            return new SurfaceBlocks(top, "minecraft:blackstone", prof.waterTopBlock());
        }
        if ((flags & BF_ICE_SPIKES) != 0) {
            return prof.flatDefaultSurface();
        }
        if (slopePerBlock >= 1.35f) {
            if ((flags & BF_CALCITE_CLIFF) != 0 && (flags & (BF_GLACIAL_CLIFF | BF_DESERT_OR_BEACH)) == 0
                    && worldY >= 120 && Math.floorMod(worldY, 7) < 2) {
                return new SurfaceBlocks("minecraft:calcite", "minecraft:stone", prof.waterTopBlock());
            }
            return prof.steepCliffSurface();
        }
        if ((flags & (BF_PEAKS_OR_JAGGED | BF_SNOWY | BF_DESERT_OR_BEACH | BF_WHITE_CLIFF
                | BF_GRAVELLY | BF_PODZOL | BF_MUSHROOM)) != 0) {
            return prof.flatDefaultSurface();
        }
        if (worldY >= 138 && slopePerBlock <= 0.85f && (flags & BF_WARM_HIGH) == 0) {
            return new SurfaceBlocks("minecraft:snow_block", "minecraft:stone", prof.waterTopBlock());
        }
        if ((flags & BF_STONY) != 0 || worldY >= 132) {
            return new SurfaceBlocks("minecraft:stone", "minecraft:stone", prof.waterTopBlock());
        }
        return prof.flatDefaultSurface();
    }

    /**
     * Fallback exposed-cliff strata classifier used when real {@link RealSurfaceRuleEvaluator} is unavailable:
     * keeps Badlands terracotta bands, volcanic blackstone/basalt cliffs, desert sandstone, and calcite veins intact
     * down exposed cliff walls instead of reverting to plain gray stone below depth 3.
     */
    private static String classifyCliffStratumFallback(String biomeKey, int wy, int seaLevel, float slopePerBlock) {
        int flags = profileForBiome(biomeKey).flags();
        if ((flags & BF_BADLANDS) != 0) {
            return RealSurfaceRuleEvaluator.fallbackClayBand(wy);
        }
        if ((flags & BF_VOLCANIC_BLACKSTONE) != 0) {
            int m = Math.floorMod(wy, 7);
            return (m < 4) ? "minecraft:blackstone" : (m < 6 ? "minecraft:basalt" : "minecraft:deepslate");
        }
        if ((flags & BF_WHITE_CLIFF) != 0) {
            return (Math.floorMod(wy, 5) == 0) ? "minecraft:diorite" : "minecraft:calcite";
        }
        if ((flags & BF_GLACIAL_CLIFF) != 0 && wy >= seaLevel) {
            return "minecraft:packed_ice";
        }
        if ((flags & BF_DESERT_OR_BEACH) != 0 && wy >= seaLevel - 4) {
            return "minecraft:sandstone";
        }
        if ((flags & BF_CALCITE_CLIFF) != 0 && slopePerBlock >= 1.25f && wy >= 112 && Math.floorMod(wy, 7) < 2) {
            return "minecraft:calcite";
        }
        return (wy < 0) ? "minecraft:deepslate" : "minecraft:stone";
    }

    /**
     * Classifies procedural Turbo-pass tree canopy style for forested biomes in O(1) via cached profile, or {@code null}.
     */
    public static TreeCanopyStyle classifyTreeCanopy(String biomeKey) {
        if (biomeKey == null || biomeKey.isEmpty()) {
            return null;
        }
        return profileForBiome(biomeKey).treeStyle();
    }

    private static float computeColumnSlopePerBlock(
            int[] colGroundY, int colsAxis, int cxIdx, int czIdx, int fillStep) {
        int g = colGroundY[czIdx * colsAxis + cxIdx];
        if (g == Integer.MIN_VALUE) {
            return 0.0f;
        }
        int maxDiff = 0;
        if (cxIdx > 0) {
            int n = colGroundY[czIdx * colsAxis + (cxIdx - 1)];
            if (n != Integer.MIN_VALUE) {
                maxDiff = Math.max(maxDiff, Math.abs(g - n));
            }
        }
        if (cxIdx + 1 < colsAxis) {
            int n = colGroundY[czIdx * colsAxis + (cxIdx + 1)];
            if (n != Integer.MIN_VALUE) {
                maxDiff = Math.max(maxDiff, Math.abs(g - n));
            }
        }
        if (czIdx > 0) {
            int n = colGroundY[(czIdx - 1) * colsAxis + cxIdx];
            if (n != Integer.MIN_VALUE) {
                maxDiff = Math.max(maxDiff, Math.abs(g - n));
            }
        }
        if (czIdx + 1 < colsAxis) {
            int n = colGroundY[(czIdx + 1) * colsAxis + cxIdx];
            if (n != Integer.MIN_VALUE) {
                maxDiff = Math.max(maxDiff, Math.abs(g - n));
            }
        }
        return maxDiff / (float) Math.max(1, fillStep);
    }

    private static int computeMinNeighborGroundY(
            int[] colGroundY, int colsAxis, int cxIdx, int czIdx, int defaultY) {
        int minN = defaultY;
        if (cxIdx > 0) {
            int n = colGroundY[czIdx * colsAxis + (cxIdx - 1)];
            if (n != Integer.MIN_VALUE && n < minN) minN = n;
        }
        if (cxIdx + 1 < colsAxis) {
            int n = colGroundY[czIdx * colsAxis + (cxIdx + 1)];
            if (n != Integer.MIN_VALUE && n < minN) minN = n;
        }
        if (czIdx > 0) {
            int n = colGroundY[(czIdx - 1) * colsAxis + cxIdx];
            if (n != Integer.MIN_VALUE && n < minN) minN = n;
        }
        if (czIdx + 1 < colsAxis) {
            int n = colGroundY[(czIdx + 1) * colsAxis + cxIdx];
            if (n != Integer.MIN_VALUE && n < minN) minN = n;
        }
        return minN;
    }

    /**
     * Bilinearly interpolates 4 integer corner heights using normalized cell coordinates {@code fx, fz in [0, 1]}.
     */
    public static int bilinearInt(int h00, int h10, int h01, int h11, float fx, float fz) {
        float top = h00 + (h10 - h00) * fx;
        float bottom = h01 + (h11 - h01) * fx;
        return Math.round(top + (bottom - top) * fz);
    }

    /**
     * Synthesizes all missing chunks of a {@code 4x4}-chunk tile in one shared anchor-grid pass.
     *
     * @param anchorStep spacing in blocks between sampled anchors ({@code 8} for {@code 9x9} or {@code 16} for {@code 5x5})
     * @param fillStep   horizontal write granularity in blocks ({@code 2} or {@code 4})
     * @param chunkMissingMask length-16 mask ({@code dz * 4 + dx}) specifying which chunks need synthesis
     * @return length-16 array containing synthesized {@link VoxelChunkSnapshot}s for requested slots, {@code null} otherwise
     */
    public static VoxelChunkSnapshot[] generateTileFast(
            ChunkGenerator generator,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            int tileX,
            int tileZ,
            int anchorStep,
            int fillStep,
            boolean[] chunkMissingMask) {
        return generateTileFast(
                generator, randomState, heightAccessor, tileX, tileZ, anchorStep, fillStep, chunkMissingMask, null);
    }

    /**
     * Synthesizes all missing chunks of a {@code 4x4}-chunk tile using DAG-memoized density probing, adaptive
     * flat-cell skipping, and an optional shared world-aligned anchor cache across neighbor tiles.
     */
    public static VoxelChunkSnapshot[] generateTileFast(
            ChunkGenerator generator,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            int tileX,
            int tileZ,
            int anchorStep,
            int fillStep,
            boolean[] chunkMissingMask,
            ConcurrentHashMap<Long, AnchorSample> sharedAnchors) {
        return generateTileFast(
                generator, randomState, heightAccessor, tileX, tileZ, anchorStep, fillStep,
                anchorStep >= 32, chunkMissingMask, sharedAnchors);
    }

    /**
     * Synthesizes all missing chunks of a {@code 4x4}-chunk tile using DAG-memoized density probing, adaptive
     * flat-cell skipping, explicit {@code fastFarMode} ({@code initialDensityWithoutJaggedness}), and shared anchors.
     */
    public static VoxelChunkSnapshot[] generateTileFast(
            ChunkGenerator generator,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            int tileX,
            int tileZ,
            int anchorStep,
            int fillStep,
            boolean fastFarMode,
            boolean[] chunkMissingMask,
            ConcurrentHashMap<Long, AnchorSample> sharedAnchors) {
        int aStep = (anchorStep == 4 || anchorStep == 8 || anchorStep == 16 || anchorStep == 32) ? anchorStep : 16;
        int fStep = (fillStep == 1 || fillStep == 2 || fillStep == 4 || fillStep == 8) ? fillStep : 4;
        int minSectionY = heightAccessor.getMinSection();
        int sectionCount = heightAccessor.getSectionsCount();
        int minY = heightAccessor.getMinBuildHeight();
        int maxY = heightAccessor.getMaxBuildHeight();
        int seaLevel = generator.getSeaLevel();

        AnchorSample[] anchors = sampleTileAnchorGrid(
                generator, randomState, heightAccessor, tileX, tileZ, aStep, fastFarMode, sharedAnchors);
        RealSurfaceRuleEvaluator surfaceEval =
                RealSurfaceRuleEvaluator.forGenerator(generator, randomState, heightAccessor);
        BiomeSource biomeSource = generator.getBiomeSource();
        FastDensityCompiler.CompiledRouter compiled = (generator instanceof NoiseBasedChunkGenerator)
                ? FastDensityCompiler.forCurrentThread(randomState)
                : null;
        Climate.Sampler climateSampler = (compiled != null && compiled.climateSampler() != null)
                ? compiled.climateSampler()
                : (randomState != null ? randomState.sampler() : null);

        return synthesizeTileFromAnchors(
                tileX, tileZ, minSectionY, sectionCount, minY, maxY, seaLevel, aStep, fStep,
                anchors, chunkMissingMask, surfaceEval, biomeSource, climateSampler);
    }

    /**
     * Cosmic zero-intermediate fast path: synthesizes a coarse {@link VoxelMipDownsampler.VolumeWithWaterDrops}
     * DIRECTLY at the tile's target LOD {@code stride} ({@code 2, 4, 8, 16}), completely bypassing 16-chunk
     * {@code VoxelSection} allocation, bit-packing, unpacking, and 3D MIP downsampling (15x-50x faster!).
     */
    public static VoxelMipDownsampler.VolumeWithWaterDrops generateCoarseTileVolumeFast(
            ChunkGenerator generator,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            int tileX,
            int tileZ,
            int stride,
            int anchorStep,
            boolean fastFarMode,
            CanonicalPalette outBlockPalette,
            CanonicalPalette outBiomePalette,
            ConcurrentHashMap<Long, AnchorSample> sharedAnchors) {
        int aStep = (anchorStep == 4 || anchorStep == 8 || anchorStep == 16 || anchorStep == 32) ? anchorStep : 16;
        int minY = heightAccessor.getMinBuildHeight();
        int maxY = heightAccessor.getMaxBuildHeight();
        int seaLevel = generator.getSeaLevel();

        AnchorSample[] anchors = sampleTileAnchorGrid(
                generator, randomState, heightAccessor, tileX, tileZ, aStep, fastFarMode, sharedAnchors);
        RealSurfaceRuleEvaluator surfaceEval =
                RealSurfaceRuleEvaluator.forGenerator(generator, randomState, heightAccessor);
        BiomeSource biomeSource = generator.getBiomeSource();
        FastDensityCompiler.CompiledRouter compiled = (generator instanceof NoiseBasedChunkGenerator)
                ? FastDensityCompiler.forCurrentThread(randomState)
                : null;
        Climate.Sampler climateSampler = (compiled != null && compiled.climateSampler() != null)
                ? compiled.climateSampler()
                : (randomState != null ? randomState.sampler() : null);
        return synthesizeCoarseVolumeFromAnchors(
                tileX, tileZ, minY, maxY, seaLevel, stride, aStep, anchors, outBlockPalette, outBiomePalette,
                surfaceEval, biomeSource, climateSampler);
    }

    /**
     * Pure-Java direct-at-stride coarse {@link VoxelMipDownsampler.VolumeWithWaterDrops} synthesizer from pre-sampled anchors.
     * Snaps ocean top cells to exact {@code seaLevel} ({@code Y = 63}) via {@code waterTopDrops} so zero stride-seam slits appear.
     */
    public static VoxelMipDownsampler.VolumeWithWaterDrops synthesizeCoarseVolumeFromAnchors(
            int tileX,
            int tileZ,
            int minY,
            int maxY,
            int seaLevel,
            int stride,
            int anchorStep,
            AnchorSample[] anchors,
            CanonicalPalette blockPalette,
            CanonicalPalette biomePalette) {
        return synthesizeCoarseVolumeFromAnchors(
                tileX, tileZ, minY, maxY, seaLevel, stride, anchorStep, anchors, blockPalette, biomePalette, null, null, null);
    }

    private static VoxelMipDownsampler.VolumeWithWaterDrops synthesizeCoarseVolumeFromAnchors(
            int tileX,
            int tileZ,
            int minY,
            int maxY,
            int seaLevel,
            int stride,
            int anchorStep,
            AnchorSample[] anchors,
            CanonicalPalette blockPalette,
            CanonicalPalette biomePalette,
            RealSurfaceRuleEvaluator surfaceEval,
            BiomeSource biomeSource,
            Climate.Sampler climateSampler) {
        int s = (stride == 1 || stride == 2 || stride == 4 || stride == 8 || stride == 16) ? stride : 4;
        int tileBlocks = VoxelGreedyMesher.TILE_BLOCK_SIDE;
        int sizeXZ = tileBlocks / s;
        int cellsPerTile = tileBlocks / anchorStep;
        int gridSide = cellsPerTile + 1;
        int xzCount = sizeXZ * sizeXZ;

        SynthScratch scratch = SYNTH_SCRATCH.get();
        Object2IntOpenHashMap<String> blockCache = scratch.blockIdCache;
        Object2IntOpenHashMap<String> biomeCache = scratch.biomeIdCache;
        blockCache.clear();
        biomeCache.clear();

        cachedRegister(blockPalette, blockCache, "minecraft:air");
        int stoneId = cachedRegister(blockPalette, blockCache, "minecraft:stone");
        int deepslateId = cachedRegister(blockPalette, blockCache, "minecraft:deepslate");
        int waterId = cachedRegister(blockPalette, blockCache, "minecraft:water");

        scratch.ensureCoarseColumns(xzCount);
        int[] colGroundY = scratch.coarseGroundY;
        int[] colIslandBot = scratch.coarseIslandBot;
        int[] colIslandTop = scratch.coarseIslandTop;
        int[] colCanopyTopY = scratch.coarseCanopyTopY;
        TreeCanopyStyle[] colCanopyStyle = scratch.coarseCanopyStyle;
        String[] colBiomeKey = scratch.coarseBiomeKey;
        Biome[] colBiomeObj = scratch.coarseBiomeObj;
        int[] colBiomeId = scratch.coarseBiomeId;
        Arrays.fill(colCanopyStyle, 0, xzCount, null);
        Arrays.fill(colBiomeKey, 0, xzCount, null);
        Arrays.fill(colBiomeObj, 0, xzCount, null);

        int baseWx = tileX * tileBlocks;
        int baseWz = tileZ * tileBlocks;
        int halfS = s >>> 1;
        int minActiveY = Integer.MAX_VALUE;
        int maxActiveY = Integer.MIN_VALUE;
        IdentityHashMap<Biome, String> localBiomeKeyMap = (biomeSource != null && climateSampler != null)
                ? new IdentityHashMap<>(16)
                : null;

        for (int gz = 0; gz < sizeXZ; gz++) {
            int tzBlock = gz * s + halfS;
            int az = Math.min(cellsPerTile - 1, tzBlock / anchorStep);
            float fz = (tzBlock - az * anchorStep) / (float) anchorStep;
            int row0 = az * gridSide;
            int row1 = (az + 1) * gridSide;
            int zOff = gz * sizeXZ;

            for (int gx = 0; gx < sizeXZ; gx++) {
                int txBlock = gx * s + halfS;
                int ax = Math.min(cellsPerTile - 1, txBlock / anchorStep);
                float fx = (txBlock - ax * anchorStep) / (float) anchorStep;

                AnchorSample a00 = anchors[row0 + ax];
                AnchorSample a10 = anchors[row0 + ax + 1];
                AnchorSample a01 = anchors[row1 + ax];
                AnchorSample a11 = anchors[row1 + ax + 1];

                int colIdx = zOff + gx;
                int gY = interpolateGroundY(a00, a10, a01, a11, fx, fz, minY, maxY);
                colGroundY[colIdx] = gY;

                int nearestAx = (fx >= 0.5f) ? ax + 1 : ax;
                int nearestAz = (fz >= 0.5f) ? az + 1 : az;
                AnchorSample nearestAnchor = anchors[nearestAz * gridSide + nearestAx];
                String bKey = nearestAnchor.biomeKey();
                Biome bObj = nearestAnchor.biomeObj();
                // Exact 4x4 quartet biome lookup at biome borders so Taiga/Spruce NEVER bleeds into adjacent Jungle!
                if (localBiomeKeyMap != null && gY != Integer.MIN_VALUE && !haveUniformBiome(a00, a10, a01, a11)) {
                    Holder<Biome> exactH = lookupBiomeHolder(biomeSource, climateSampler, baseWx + txBlock, gY, baseWz + tzBlock);
                    if (exactH != null && exactH.isBound()) {
                        bObj = exactH.value();
                        bKey = resolveBiomeKey(exactH, localBiomeKeyMap);
                    }
                }
                if (bKey == null) {
                    bKey = "minecraft:plains";
                }
                colBiomeKey[colIdx] = bKey;
                colBiomeObj[colIdx] = bObj;
                colBiomeId[colIdx] = cachedRegister(biomePalette, biomeCache, bKey);
                colCanopyTopY[colIdx] = Integer.MIN_VALUE;
                colCanopyStyle[colIdx] = null;

                if (gY != Integer.MIN_VALUE) {
                    int lowSurf = Math.max(minY, gY - Math.max(s * 2, 12));
                    if (lowSurf < minActiveY) minActiveY = lowSurf;
                    int topCol = Math.max(gY, seaLevel - 1);
                    if (topCol > maxActiveY) maxActiveY = topCol;

                    if (gY >= seaLevel) {
                        TreeCanopyStyle treeStyle = classifyTreeCanopy(bKey, bObj);
                        if (treeStyle != null && gY <= treeStyle.maxTreeY()) {
                            int h = hash2d(baseWx + gx * s, baseWz + gz * s);
                            float prob = (h & 0xFFFF) / 65536.0f;
                            if (prob < treeStyle.density()) {
                                int span = Math.max(1, (treeStyle.maxHeight() - treeStyle.minHeight()) + 1);
                                int treeH = Math.max(s, (treeStyle.minHeight() + ((h >>> 16) & 0x7FFF) % span) - 1);
                                int cTop = Math.min(maxY - 1, gY + treeH);
                                colCanopyTopY[colIdx] = cTop;
                                colCanopyStyle[colIdx] = treeStyle;
                                if (cTop > maxActiveY) maxActiveY = cTop;
                            }
                        }
                    }
                }

                // Floating island slab interpolation
                float w00 = (1.0f - fx) * (1.0f - fz);
                float w10 = fx * (1.0f - fz);
                float w01 = (1.0f - fx) * fz;
                float w11 = fx * fz;
                float islandW = 0.0f;
                float sumBot = 0.0f;
                float sumTop = 0.0f;
                if (a00.hasIsland()) { islandW += w00; sumBot += a00.islandBottomY() * w00; sumTop += a00.islandTopY() * w00; }
                if (a10.hasIsland()) { islandW += w10; sumBot += a10.islandBottomY() * w10; sumTop += a10.islandTopY() * w10; }
                if (a01.hasIsland()) { islandW += w01; sumBot += a01.islandBottomY() * w01; sumTop += a01.islandTopY() * w01; }
                if (a11.hasIsland()) { islandW += w11; sumBot += a11.islandBottomY() * w11; sumTop += a11.islandTopY() * w11; }
                if (islandW >= 0.5f) {
                    int iBot = clampY(Math.round(sumBot / islandW), minY, maxY - 1);
                    int iTop = clampY(Math.round(sumTop / islandW), iBot, maxY - 1);
                    colIslandBot[colIdx] = iBot;
                    colIslandTop[colIdx] = iTop;
                    if (iBot < minActiveY) minActiveY = iBot;
                    if (iTop > maxActiveY) maxActiveY = iTop;
                } else {
                    colIslandBot[colIdx] = Integer.MIN_VALUE;
                    colIslandTop[colIdx] = Integer.MIN_VALUE;
                }
            }
        }

        if (minActiveY > maxActiveY) {
            return null;
        }

        // Align active vertical window to 16-block section boundaries so stride-grid coordinates match VoxelMipDownsampler!
        int minSecY = Math.max(Math.floorDiv(minY, 16), Math.floorDiv(minActiveY, 16));
        int maxSecY = Math.min(Math.floorDiv(maxY - 1, 16), Math.floorDiv(maxActiveY, 16));
        int volMinWorldY = minSecY * 16;
        int sizeY = ((maxSecY - minSecY + 1) * 16) / s;
        int totalCells = xzCount * sizeY;
        int[] voxels = new int[totalCells];
        byte[] waterDrops = new byte[totalCells];
        Arrays.fill(waterDrops, (byte) -1);

        int seaTopCellY = Math.floorDiv((seaLevel - 1) - volMinWorldY, s);
        int seaTopDrop = Math.max(0, Math.min(s - 1, (volMinWorldY + (seaTopCellY + 1) * s - 1) - (seaLevel - 1)));

        RealSurfaceRuleEvaluator.EvalContext evalCtx = scratch.surfaceEvalCtx;
        for (int gz = 0; gz < sizeXZ; gz++) {
            int zOff = gz * sizeXZ;
            int colWz = baseWz + gz * s + halfS;
            for (int gx = 0; gx < sizeXZ; gx++) {
                int colIdx = zOff + gx;
                int gY = colGroundY[colIdx];
                String bKey = colBiomeKey[colIdx];
                Biome bObj = colBiomeObj[colIdx];
                int bId = colBiomeId[colIdx];
                int iBot = colIslandBot[colIdx];
                int iTop = colIslandTop[colIdx];
                boolean hasIsland = iBot != Integer.MIN_VALUE;

                if (gY != Integer.MIN_VALUE) {
                    int colWx = baseWx + gx * s + halfS;
                    boolean underwater = gY < seaLevel - 1;
                    float slope = computeColumnSlopePerBlock(colGroundY, sizeXZ, gx, gz, s);
                    int minNeighborY = computeMinNeighborGroundY(colGroundY, sizeXZ, gx, gz, gY);
                    int exposedFloorY = Math.max(minY, Math.max(gY - MAX_EXPOSED_CLIFF_EVAL_DEPTH, Math.min(gY - 3, minNeighborY)));

                    int topCellY = clampInt(Math.floorDiv(gY - volMinWorldY, s), 0, sizeY - 1);
                    if (surfaceEval != null) {
                        surfaceEval.beginColumn(
                                evalCtx, colWx, colWz, gY, minNeighborY, seaLevel, underwater, slope >= 1.0f, bKey, bObj);
                        for (int cy = 0; cy <= topCellY; cy++) {
                            int cellTopWorldY = Math.min(gY, volMinWorldY + (cy + 1) * s - 1);
                            int packed;
                            if (cy == topCellY) {
                                int topBlkId = cachedRegister(blockPalette, blockCache,
                                        surfaceEval.evaluateAt(evalCtx, gY, 1, 64));
                                boolean skyExposed = !underwater && !hasIsland;
                                int skyLight = underwater ? 11 : (hasIsland ? 13 : 15);
                                packed = VoxelSection.pack(topBlkId, bId, skyLight, 0, false, skyExposed, true);
                            } else if (cellTopWorldY >= exposedFloorY) {
                                int cliffBlkId = cachedRegister(blockPalette, blockCache,
                                        surfaceEval.evaluateAt(evalCtx, cellTopWorldY, (gY - cellTopWorldY) + 1, 64));
                                packed = VoxelSection.pack(cliffBlkId, bId, underwater ? 11 : 13, 0, false, false, false);
                            } else {
                                int blk = (cellTopWorldY < 0) ? deepslateId : stoneId;
                                packed = VoxelSection.pack(blk, bId, 13, 0, false, false, false);
                            }
                            voxels[cy * xzCount + colIdx] = packed;
                        }
                    } else {
                        SurfaceBlocks sb = classifySurface(bKey, gY, seaLevel, underwater, slope);
                        int topBlkId = cachedRegister(blockPalette, blockCache, sb.topBlock());
                        int subBlkId = cachedRegister(blockPalette, blockCache, sb.subBlock());

                        for (int cy = 0; cy <= topCellY; cy++) {
                            int cellTopWorldY = Math.min(gY, volMinWorldY + (cy + 1) * s - 1);
                            int packed;
                            if (cy == topCellY) {
                                boolean skyExposed = !underwater && !hasIsland;
                                int skyLight = underwater ? 11 : (hasIsland ? 13 : 15);
                                packed = VoxelSection.pack(topBlkId, bId, skyLight, 0, false, skyExposed, true);
                            } else if (cy == topCellY - 1) {
                                packed = VoxelSection.pack(subBlkId, bId, underwater ? 11 : 13, 0, false, false, false);
                            } else if (cellTopWorldY >= exposedFloorY) {
                                int cliffBlkId = cachedRegister(blockPalette, blockCache,
                                        classifyCliffStratumFallback(bKey, cellTopWorldY, seaLevel, slope));
                                packed = VoxelSection.pack(cliffBlkId, bId, 13, 0, false, false, false);
                            } else {
                                int blk = (cellTopWorldY < 0) ? deepslateId : stoneId;
                                packed = VoxelSection.pack(blk, bId, 13, 0, false, false, false);
                            }
                            voxels[cy * xzCount + colIdx] = packed;
                        }
                    }

                    if (underwater && seaTopCellY >= topCellY && seaTopCellY >= 0 && seaTopCellY < sizeY) {
                        boolean iceCap = (profileForBiome(bKey).flags() & BF_FROZEN_WATER) != 0;
                        int iceId = iceCap ? cachedRegister(blockPalette, blockCache, "minecraft:ice") : waterId;
                        // Include topCellY when shallow rivers/coasts share the same coarse cell as seaLevel - 1 (water priority!)
                        int wStart = (seaTopCellY == topCellY) ? seaTopCellY : Math.max(0, topCellY + 1);
                        int wEnd = Math.min(sizeY - 1, seaTopCellY);
                        for (int cy = wStart; cy <= wEnd; cy++) {
                            int idx = cy * xzCount + colIdx;
                            if (cy == seaTopCellY) {
                                int skyLight = hasIsland ? 13 : 15;
                                if (iceCap) {
                                    voxels[idx] = VoxelSection.pack(iceId, bId, skyLight, 0, false, !hasIsland, false);
                                } else {
                                    voxels[idx] = VoxelSection.pack(waterId, bId, skyLight, 0, true, !hasIsland, false);
                                    waterDrops[idx] = (byte) seaTopDrop;
                                }
                            } else {
                                voxels[idx] = VoxelSection.pack(waterId, bId, 13, 0, true, false, false);
                                waterDrops[idx] = 0;
                            }
                        }
                    }

                    // Natural multi-cell tree crowns (stride <= 2) or cohesive rolling woodland canopy (stride >= 4)
                    // Avoids ugly isolated single-column rectangular sticks on coarse hills!
                    int cTop = colCanopyTopY[colIdx];
                    if (cTop != Integer.MIN_VALUE && slope < 1.15f && !hasIsland && topCellY + 1 < sizeY) {
                        TreeCanopyStyle st = colCanopyStyle[colIdx];
                        int leafId = cachedRegister(blockPalette, blockCache, st.leafBlock());
                        int logId = cachedRegister(blockPalette, blockCache, st.logBlock());
                        int snowId = st.snowyTop() ? cachedRegister(blockPalette, blockCache, "minecraft:snow_block") : leafId;
                        int cStart = topCellY + 1;
                        int cEnd = clampInt(Math.floorDiv(cTop - volMinWorldY, s), cStart, sizeY - 1);
                        if (s <= 2 && cEnd > cStart) {
                            // Crisp 3D trunk + wide rounded crown at stride 1..2!
                            voxels[cStart * xzCount + colIdx] = VoxelSection.pack(logId, bId, 13, 0, false, false, true);
                            int crownStart = cStart + 1;
                            for (int cy = crownStart; cy <= cEnd; cy++) {
                                boolean top = (cy == cEnd);
                                int blk = (top && st.snowyTop()) ? snowId : leafId;
                                int packedLeaf = VoxelSection.pack(blk, bId, top ? 15 : 14, 0, false, top, true);
                                int rad = top ? 0 : 1;
                                for (int dz = -rad; dz <= rad; dz++) {
                                    int nz = gz + dz;
                                    if (nz < 0 || nz >= sizeXZ) continue;
                                    for (int dx = -rad; dx <= rad; dx++) {
                                        int nx = gx + dx;
                                        if (nx < 0 || nx >= sizeXZ) continue;
                                        if (Math.abs(dx) == 1 && Math.abs(dz) == 1 && (cy == cEnd - 1)) continue;
                                        int nCellIdx = cy * xzCount + nz * sizeXZ + nx;
                                        if (VoxelSection.isAir(voxels[nCellIdx])) {
                                            voxels[nCellIdx] = packedLeaf;
                                        }
                                    }
                                }
                            }
                        } else {
                            // Coarse stride >= 4: cap canopy height to 1 coarse voxel (4m) & form cohesive forest canopy blankets
                            int clampedEnd = Math.min(cEnd, cStart);
                            int blk = st.snowyTop() ? snowId : leafId;
                            voxels[clampedEnd * xzCount + colIdx] = VoxelSection.pack(blk, bId, 15, 0, false, true, true);
                        }
                    }
                }

                if (hasIsland) {
                    SurfaceBlocks sb = classifySurface(bKey, iTop, seaLevel, false, 0.0f);
                    int topBlkId = cachedRegister(blockPalette, blockCache, sb.topBlock());
                    int subBlkId = cachedRegister(blockPalette, blockCache, sb.subBlock());
                    int yStart = clampInt(Math.floorDiv(iBot - volMinWorldY, s), 0, sizeY - 1);
                    int yEnd = clampInt(Math.floorDiv(iTop - volMinWorldY, s), yStart, sizeY - 1);
                    for (int cy = yStart; cy <= yEnd; cy++) {
                        int blk = (cy == yEnd) ? topBlkId : ((cy == yEnd - 1) ? subBlkId : stoneId);
                        voxels[cy * xzCount + colIdx] = VoxelSection.pack(
                                blk, bId, cy == yEnd ? 15 : 13, 0, false, cy == yEnd, cy == yEnd);
                    }
                }
            }
        }

        // Clear Biome references from thread-local scratch so world unloads never retain Biome instances
        Arrays.fill(colBiomeObj, 0, xzCount, null);
        return new VoxelMipDownsampler.VolumeWithWaterDrops(
                new VoxelMipDownsampler.VoxelVolume(sizeXZ, sizeY, sizeXZ, volMinWorldY, s, voxels),
                waterDrops);
    }

    /**
     * Samples the tile's anchor grid using DAG-memoized density functions, coherent neighbor height warm-start,
     * optional world-shared anchor cache, and adaptive flat-cell skipping when {@code anchorStep == 8}.
     */
    private static AnchorSample[] sampleTileAnchorGrid(
            ChunkGenerator generator,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            int tileX,
            int tileZ,
            int anchorStep,
            boolean fastFarMode,
            ConcurrentHashMap<Long, AnchorSample> sharedAnchors) {
        int minY = heightAccessor.getMinBuildHeight();
        int maxY = heightAccessor.getMaxBuildHeight();
        int seaLevel = generator.getSeaLevel();
        BiomeSource biomeSource = generator.getBiomeSource();

        FastDensityCompiler.CompiledRouter compiled = (generator instanceof NoiseBasedChunkGenerator)
                ? FastDensityCompiler.forCurrentThread(randomState)
                : null;
        DensityFunction initialDensity = compiled != null ? compiled.initialDensity() : null;
        DensityFunction finalDensity = compiled != null ? compiled.finalDensity() : extractFinalDensity(generator, randomState);
        Climate.Sampler climateSampler = (compiled != null && compiled.climateSampler() != null)
                ? compiled.climateSampler()
                : (randomState != null ? randomState.sampler() : null);

        int tileBlocks = VoxelGreedyMesher.TILE_BLOCK_SIDE;
        int gridSide = (tileBlocks / anchorStep) + 1;
        AnchorSample[] anchors = new AnchorSample[gridSide * gridSide];
        IdentityHashMap<Biome, String> biomeKeyCache = new IdentityHashMap<>(16);
        MutablePointContext ctx = new MutablePointContext();

        int baseWx = tileX * tileBlocks;
        int baseWz = tileZ * tileBlocks;

        if (anchorStep == 8 && gridSide == 9) {
            // Adaptive 2-pass grid: sample 5x5 coarse (16-block) corners first, then skip 8-block refinement on flat ocean/plains!
            int hintY = seaLevel;
            for (int az = 0; az < 9; az += 2) {
                int wz = baseWz + az * 8;
                int rowOff = az * 9;
                for (int ax = 0; ax < 9; ax += 2) {
                    int wx = baseWx + ax * 8;
                    AnchorSample s = sampleOrCacheAnchor(
                            sharedAnchors, generator, randomState, heightAccessor,
                            initialDensity, finalDensity, climateSampler, ctx,
                            wx, wz, minY, maxY, seaLevel, hintY, fastFarMode, biomeSource, biomeKeyCache);
                    anchors[rowOff + ax] = s;
                    if (s.groundY() != Integer.MIN_VALUE) {
                        hintY = s.groundY();
                    }
                }
            }

            // Precompute flatness for all 4x4 coarse cells so shared interior edges interpolate ONLY if both sides are flat,
            // and ALWAYS sample outer tile perimeter midpoints so adjacent tiles share bit-identical border heights (zero seams!)
            boolean[] cellFlat = new boolean[16];
            for (int cz = 0; cz < 4; cz++) {
                int az0 = cz << 1;
                for (int cx = 0; cx < 4; cx++) {
                    int ax0 = cx << 1;
                    cellFlat[(cz << 2) | cx] = isFlatUniformCell(
                            anchors[az0 * 9 + ax0],
                            anchors[az0 * 9 + ax0 + 2],
                            anchors[(az0 + 2) * 9 + ax0],
                            anchors[(az0 + 2) * 9 + ax0 + 2],
                            seaLevel);
                }
            }
            for (int cz = 0; cz < 8; cz += 2) {
                int cellZ = cz >> 1;
                for (int cx = 0; cx < 8; cx += 2) {
                    int cellX = cx >> 1;
                    AnchorSample c00 = anchors[cz * 9 + cx];
                    AnchorSample c10 = anchors[cz * 9 + cx + 2];
                    AnchorSample c01 = anchors[(cz + 2) * 9 + cx];
                    AnchorSample c11 = anchors[(cz + 2) * 9 + cx + 2];

                    boolean flatCell = cellFlat[(cellZ << 2) | cellX];
                    int cellHint = (c00.groundY() != Integer.MIN_VALUE) ? c00.groundY() : seaLevel;

                    // Top edge midpoint (cx+1, cz): outer perimeter (cz==0) ALWAYS sampled; interior needs both neighbors flat
                    if (anchors[cz * 9 + cx + 1] == null) {
                        boolean interpTop = (cz > 0) && flatCell && cellFlat[((cellZ - 1) << 2) | cellX];
                        anchors[cz * 9 + cx + 1] = interpTop
                                ? midpointAnchor(c00, c10)
                                : sampleOrCacheAnchor(sharedAnchors, generator, randomState, heightAccessor,
                                        initialDensity, finalDensity, climateSampler, ctx,
                                        baseWx + (cx + 1) * 8, baseWz + cz * 8,
                                        minY, maxY, seaLevel, cellHint, fastFarMode, biomeSource, biomeKeyCache);
                    }
                    // Bottom edge midpoint (cx+1, cz+2): outer perimeter (cz==6) ALWAYS sampled
                    if (anchors[(cz + 2) * 9 + cx + 1] == null) {
                        boolean interpBot = (cz < 6) && flatCell && cellFlat[((cellZ + 1) << 2) | cellX];
                        anchors[(cz + 2) * 9 + cx + 1] = interpBot
                                ? midpointAnchor(c01, c11)
                                : sampleOrCacheAnchor(sharedAnchors, generator, randomState, heightAccessor,
                                        initialDensity, finalDensity, climateSampler, ctx,
                                        baseWx + (cx + 1) * 8, baseWz + (cz + 2) * 8,
                                        minY, maxY, seaLevel, cellHint, fastFarMode, biomeSource, biomeKeyCache);
                    }
                    // Left edge midpoint (cx, cz+1): outer perimeter (cx==0) ALWAYS sampled
                    if (anchors[(cz + 1) * 9 + cx] == null) {
                        boolean interpLeft = (cx > 0) && flatCell && cellFlat[(cellZ << 2) | (cellX - 1)];
                        anchors[(cz + 1) * 9 + cx] = interpLeft
                                ? midpointAnchor(c00, c01)
                                : sampleOrCacheAnchor(sharedAnchors, generator, randomState, heightAccessor,
                                        initialDensity, finalDensity, climateSampler, ctx,
                                        baseWx + cx * 8, baseWz + (cz + 1) * 8,
                                        minY, maxY, seaLevel, cellHint, fastFarMode, biomeSource, biomeKeyCache);
                    }
                    // Right edge midpoint (cx+2, cz+1): outer perimeter (cx==6) ALWAYS sampled
                    if (anchors[(cz + 1) * 9 + cx + 2] == null) {
                        boolean interpRight = (cx < 6) && flatCell && cellFlat[(cellZ << 2) | (cellX + 1)];
                        anchors[(cz + 1) * 9 + cx + 2] = interpRight
                                ? midpointAnchor(c10, c11)
                                : sampleOrCacheAnchor(sharedAnchors, generator, randomState, heightAccessor,
                                        initialDensity, finalDensity, climateSampler, ctx,
                                        baseWx + (cx + 2) * 8, baseWz + (cz + 1) * 8,
                                        minY, maxY, seaLevel, cellHint, fastFarMode, biomeSource, biomeKeyCache);
                    }
                    // Center point (cx+1, cz+1)
                    anchors[(cz + 1) * 9 + cx + 1] = flatCell
                            ? quadMidpointAnchor(c00, c10, c01, c11)
                            : sampleOrCacheAnchor(sharedAnchors, generator, randomState, heightAccessor,
                                    initialDensity, finalDensity, climateSampler, ctx,
                                    baseWx + (cx + 1) * 8, baseWz + (cz + 1) * 8,
                                    minY, maxY, seaLevel, cellHint, fastFarMode, biomeSource, biomeKeyCache);
                }
            }
            return anchors;
        }

        int hintY = seaLevel;
        for (int az = 0; az < gridSide; az++) {
            int wz = baseWz + az * anchorStep;
            int rowOff = az * gridSide;
            for (int ax = 0; ax < gridSide; ax++) {
                int wx = baseWx + ax * anchorStep;
                AnchorSample s = sampleOrCacheAnchor(
                        sharedAnchors, generator, randomState, heightAccessor,
                        initialDensity, finalDensity, climateSampler, ctx,
                        wx, wz, minY, maxY, seaLevel, hintY, fastFarMode, biomeSource, biomeKeyCache);
                anchors[rowOff + ax] = s;
                if (s.groundY() != Integer.MIN_VALUE) {
                    hintY = s.groundY();
                }
            }
        }
        return anchors;
    }

    private static boolean haveUniformBiome(AnchorSample a00, AnchorSample a10, AnchorSample a01, AnchorSample a11) {
        String b0 = a00.biomeKey();
        return b0 != null && b0.equals(a10.biomeKey()) && b0.equals(a01.biomeKey()) && b0.equals(a11.biomeKey());
    }

    private static boolean isFlatUniformCell(AnchorSample c00, AnchorSample c10, AnchorSample c01, AnchorSample c11, int seaLevel) {
        if (c00.hasIsland() || c10.hasIsland() || c01.hasIsland() || c11.hasIsland()) {
            return false;
        }
        int g0 = c00.groundY(), g1 = c10.groundY(), g2 = c01.groundY(), g3 = c11.groundY();
        if (g0 == Integer.MIN_VALUE || g1 == Integer.MIN_VALUE || g2 == Integer.MIN_VALUE || g3 == Integer.MIN_VALUE) {
            return false;
        }
        int minG = Math.min(Math.min(g0, g1), Math.min(g2, g3));
        int maxG = Math.max(Math.max(g0, g1), Math.max(g2, g3));
        if (maxG - minG > 2) {
            return false;
        }
        // Never skip midpoint sampling in shallow coastal waters (seaLevel - 14 .. seaLevel + 4) so small islands never get skipped!
        if (maxG >= seaLevel - 14 && minG <= seaLevel + 4) {
            return false;
        }
        return haveUniformBiome(c00, c10, c01, c11);
    }

    private static AnchorSample midpointAnchor(AnchorSample a, AnchorSample b) {
        int g = (a.groundY() + b.groundY()) >> 1;
        return new AnchorSample(g, Integer.MIN_VALUE, g, a.biomeKey(), a.biomeObj());
    }

    private static AnchorSample quadMidpointAnchor(AnchorSample a, AnchorSample b, AnchorSample c, AnchorSample d) {
        int g = (a.groundY() + b.groundY() + c.groundY() + d.groundY() + 2) >> 2;
        return new AnchorSample(g, Integer.MIN_VALUE, g, a.biomeKey(), a.biomeObj());
    }

    private static AnchorSample sampleOrCacheAnchor(
            ConcurrentHashMap<Long, AnchorSample> sharedAnchors,
            ChunkGenerator generator,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            DensityFunction initialDensity,
            DensityFunction finalDensity,
            Climate.Sampler climateSampler,
            MutablePointContext ctx,
            int wx,
            int wz,
            int minY,
            int maxY,
            int seaLevel,
            int hintY,
            boolean fastFarMode,
            BiomeSource biomeSource,
            IdentityHashMap<Biome, String> biomeKeyCache) {
        // Unified exact cache key (finalDensity is now ALWAYS evaluated so far islands/mountains never vanish or poison cache!)
        long exactKey = (((long) wx) << 32) | (wz & 0xFFFFFFFFL);
        if (sharedAnchors != null) {
            AnchorSample cached = sharedAnchors.get(exactKey);
            if (cached != null) {
                return cached;
            }
        }
        AnchorSample sampled;
        if (finalDensity != null) {
            sampled = sampleAnchorFromDensity(
                    initialDensity, finalDensity, climateSampler, ctx,
                    wx, wz, minY, maxY, seaLevel, hintY, fastFarMode, biomeSource, biomeKeyCache);
        } else {
            sampled = sampleAnchorFromBaseColumn(
                    generator, randomState, heightAccessor, wx, wz, minY, maxY, biomeSource, biomeKeyCache);
        }
        if (sharedAnchors != null && sharedAnchors.size() < 65536) {
            sharedAnchors.putIfAbsent(exactKey, sampled);
        }
        return sampled;
    }

    /**
     * Pure-Java tile synthesis from pre-sampled anchor points. Collapse uniform underground sections directly
     * to {@link VoxelSection#ofUniform(int)} without allocating intermediate {@code int[4096]} arrays.
     */
    public static VoxelChunkSnapshot[] synthesizeTileFromAnchors(
            int tileX,
            int tileZ,
            int minSectionY,
            int sectionCount,
            int minY,
            int maxY,
            int seaLevel,
            int anchorStep,
            int fillStep,
            AnchorSample[] anchors,
            boolean[] chunkMissingMask) {
        return synthesizeTileFromAnchors(
                tileX, tileZ, minSectionY, sectionCount, minY, maxY, seaLevel, anchorStep, fillStep,
                anchors, chunkMissingMask, null, null, null);
    }

    private static VoxelChunkSnapshot[] synthesizeTileFromAnchors(
            int tileX,
            int tileZ,
            int minSectionY,
            int sectionCount,
            int minY,
            int maxY,
            int seaLevel,
            int anchorStep,
            int fillStep,
            AnchorSample[] anchors,
            boolean[] chunkMissingMask,
            RealSurfaceRuleEvaluator surfaceEval,
            BiomeSource biomeSource,
            Climate.Sampler climateSampler) {
        int side = VoxelGreedyMesher.TILE_CHUNK_SIDE;
        int tileBlocks = VoxelGreedyMesher.TILE_BLOCK_SIDE;
        int cellsPerTile = tileBlocks / anchorStep;
        int gridSide = cellsPerTile + 1;
        int colsPerChunkAxis = 16 / fillStep;
        int colsPerChunk = colsPerChunkAxis * colsPerChunkAxis;

        VoxelChunkSnapshot[] results = new VoxelChunkSnapshot[side * side];
        int baseCx = tileX * side;
        int baseCz = tileZ * side;

        // ThreadLocal zero-allocation scratch buffers + shared immutable tile palettes (eliminates 16 KB/tile GC!)
        SynthScratch scratch = SYNTH_SCRATCH.get();
        int[] colGroundY = scratch.colGroundY;
        int[] colIslandBot = scratch.colIslandBot;
        int[] colIslandTop = scratch.colIslandTop;
        int[] colCanopyTopY = scratch.colCanopyTopY;
        TreeCanopyStyle[] colCanopyStyle = scratch.colCanopyStyle;
        String[] colBiomeKey = scratch.colBiomeKey;
        Biome[] colBiomeObj = scratch.colBiomeObj;
        int[] colBiomeId = scratch.colBiomeId;
        List<ProceduralTree> chunkTrees = scratch.chunkTrees;
        int[] sectionScratch = scratch.sectionScratch;
        RealSurfaceRuleEvaluator.EvalContext evalCtx = scratch.surfaceEvalCtx;
        if (scratch.sectionDirty) {
            Arrays.fill(sectionScratch, 0);
            scratch.sectionDirty = false;
        }
        Object2IntOpenHashMap<String> blockCache = scratch.blockIdCache;
        Object2IntOpenHashMap<String> biomeCache = scratch.biomeIdCache;
        blockCache.clear();
        biomeCache.clear();

        CanonicalPalette blockPalette = CanonicalPalette.forBlocks("minecraft:air");
        CanonicalPalette biomePalette = CanonicalPalette.forBiomes("minecraft:plains");
        int stoneId = cachedRegister(blockPalette, blockCache, "minecraft:stone");
        int deepslateId = cachedRegister(blockPalette, blockCache, "minecraft:deepslate");
        int waterId = cachedRegister(blockPalette, blockCache, "minecraft:water");
        IdentityHashMap<Biome, String> localBiomeKeyMap = (biomeSource != null && climateSampler != null)
                ? new IdentityHashMap<>(16)
                : null;

        for (int cdz = 0; cdz < side; cdz++) {
            for (int cdx = 0; cdx < side; cdx++) {
                int chunkSlot = cdz * side + cdx;
                if (chunkMissingMask != null && !chunkMissingMask[chunkSlot]) {
                    continue;
                }

                chunkTrees.clear();

                int chunkWorldX = (baseCx + cdx) << 4;
                int chunkWorldZ = (baseCz + cdz) << 4;

                int minSolidY = Integer.MAX_VALUE;
                int maxSolidY = Integer.MIN_VALUE;
                int maxFillY = Integer.MIN_VALUE;
                int defaultBiomeId = 0;
                boolean singleBiome = true;
                boolean anyIsland = false;
                boolean anyVoid = false;

                int halfStep = fillStep >> 1;
                for (int czIdx = 0; czIdx < colsPerChunkAxis; czIdx++) {
                    int tzBlock = (cdz << 4) + (czIdx * fillStep) + halfStep;
                    int az = Math.min(cellsPerTile - 1, tzBlock / anchorStep);
                    float fz = (tzBlock - az * anchorStep) / (float) anchorStep;
                    int row0 = az * gridSide;
                    int row1 = (az + 1) * gridSide;

                    for (int cxIdx = 0; cxIdx < colsPerChunkAxis; cxIdx++) {
                        int txBlock = (cdx << 4) + (cxIdx * fillStep) + halfStep;
                        int ax = Math.min(cellsPerTile - 1, txBlock / anchorStep);
                        float fx = (txBlock - ax * anchorStep) / (float) anchorStep;

                        AnchorSample a00 = anchors[row0 + ax];
                        AnchorSample a10 = anchors[row0 + ax + 1];
                        AnchorSample a01 = anchors[row1 + ax];
                        AnchorSample a11 = anchors[row1 + ax + 1];

                        int colIdx = czIdx * colsPerChunkAxis + cxIdx;
                        int gY = interpolateGroundY(a00, a10, a01, a11, fx, fz, minY, maxY);
                        colGroundY[colIdx] = gY;

                        int nearestAx = (fx >= 0.5f) ? ax + 1 : ax;
                        int nearestAz = (fz >= 0.5f) ? az + 1 : az;
                        AnchorSample nearestAnchor = anchors[nearestAz * gridSide + nearestAx];
                        String bKey = nearestAnchor.biomeKey();
                        Biome bObj = nearestAnchor.biomeObj();
                        // Exact 4x4 quartet biome lookup on biome transition cells eliminates spruce-in-jungle border errors!
                        if (localBiomeKeyMap != null && gY != Integer.MIN_VALUE && !haveUniformBiome(a00, a10, a01, a11)) {
                            int exactWx = chunkWorldX + (cxIdx * fillStep) + halfStep;
                            int exactWz = chunkWorldZ + (czIdx * fillStep) + halfStep;
                            Holder<Biome> exactH = lookupBiomeHolder(biomeSource, climateSampler, exactWx, gY, exactWz);
                            if (exactH != null && exactH.isBound()) {
                                bObj = exactH.value();
                                bKey = resolveBiomeKey(exactH, localBiomeKeyMap);
                            }
                        }
                        if (bKey == null) {
                            bKey = "minecraft:plains";
                        }
                        int bId = cachedRegister(biomePalette, biomeCache, bKey);
                        colBiomeKey[colIdx] = bKey;
                        colBiomeObj[colIdx] = bObj;
                        colBiomeId[colIdx] = bId;
                        colCanopyTopY[colIdx] = Integer.MIN_VALUE;
                        colCanopyStyle[colIdx] = null;
                        if (colIdx == 0) {
                            defaultBiomeId = bId;
                        } else if (bId != defaultBiomeId) {
                            singleBiome = false;
                        }

                        if (gY == Integer.MIN_VALUE) {
                            anyVoid = true;
                        } else {
                            if (gY < minSolidY) {
                                minSolidY = gY;
                            }
                            if (gY > maxSolidY) {
                                maxSolidY = gY;
                            }
                            int colTop = Math.max(gY + (fillStep <= 2 ? 1 : 0), seaLevel - 1);
                            if (colTop > maxFillY) {
                                maxFillY = colTop;
                            }
                            // For coarse far tiles (fillStep >= 4), synthesize fluffy column-level forest canopies
                            if (fillStep >= 4 && gY >= seaLevel) {
                                TreeCanopyStyle treeStyle = classifyTreeCanopy(bKey, bObj);
                                if (treeStyle != null && gY <= treeStyle.maxTreeY()) {
                                    int h = hash2d(chunkWorldX + cxIdx * fillStep, chunkWorldZ + czIdx * fillStep);
                                    float prob = (h & 0xFFFF) / 65536.0f;
                                    if (prob < treeStyle.density()) {
                                        int span = Math.max(1, (treeStyle.maxHeight() - treeStyle.minHeight()) + 1);
                                        int treeH = Math.max(3, (treeStyle.minHeight() + ((h >>> 16) & 0x7FFF) % span) - 1);
                                        int cTop = Math.min(maxY - 1, gY + treeH);
                                        colCanopyTopY[colIdx] = cTop;
                                        colCanopyStyle[colIdx] = treeStyle;
                                        if (cTop > maxFillY) {
                                            maxFillY = cTop;
                                        }
                                    }
                                }
                            }
                        }

                        // Interpolate floating island slab cleanly without stretching down to the seafloor
                        float w00 = (1.0f - fx) * (1.0f - fz);
                        float w10 = fx * (1.0f - fz);
                        float w01 = (1.0f - fx) * fz;
                        float w11 = fx * fz;
                        float islandW = 0.0f;
                        float sumBot = 0.0f;
                        float sumTop = 0.0f;
                        if (a00.hasIsland()) {
                            islandW += w00;
                            sumBot += a00.islandBottomY() * w00;
                            sumTop += a00.islandTopY() * w00;
                        }
                        if (a10.hasIsland()) {
                            islandW += w10;
                            sumBot += a10.islandBottomY() * w10;
                            sumTop += a10.islandTopY() * w10;
                        }
                        if (a01.hasIsland()) {
                            islandW += w01;
                            sumBot += a01.islandBottomY() * w01;
                            sumTop += a01.islandTopY() * w01;
                        }
                        if (a11.hasIsland()) {
                            islandW += w11;
                            sumBot += a11.islandBottomY() * w11;
                            sumTop += a11.islandTopY() * w11;
                        }

                        if (islandW >= 0.5f) {
                            int iBot = clampY(Math.round(sumBot / islandW), minY, maxY - 1);
                            int iTop = clampY(Math.round(sumTop / islandW), iBot, maxY - 1);
                            colIslandBot[colIdx] = iBot;
                            colIslandTop[colIdx] = iTop;
                            anyIsland = true;
                            if (iTop > maxFillY) {
                                maxFillY = iTop;
                            }
                        } else {
                            colIslandBot[colIdx] = Integer.MIN_VALUE;
                            colIslandTop[colIdx] = Integer.MIN_VALUE;
                        }
                    }
                }

                // For high-detail near/mid Turbo tiles (fillStep <= 2), place crisp 3D procedural trees inside chunk bounds
                if (fillStep <= 2) {
                    for (int gz = 0; gz < 4; gz++) {
                        for (int gx = 0; gx < 4; gx++) {
                            int cellWx = chunkWorldX + gx * 4 + 2;
                            int cellWz = chunkWorldZ + gz * 4 + 2;
                            int h = hash2d(cellWx, cellWz);
                            int lx = clampInt(gx * 4 + 1 + ((h >>> 4) & 3), 2, 13);
                            int lz = clampInt(gz * 4 + 1 + ((h >>> 8) & 3), 2, 13);
                            int cIdx = (lz / fillStep) * colsPerChunkAxis + (lx / fillStep);
                            int gY = colGroundY[cIdx];
                            if (gY < seaLevel || colIslandBot[cIdx] != Integer.MIN_VALUE) {
                                continue;
                            }
                            if (computeColumnSlopePerBlock(colGroundY, colsPerChunkAxis, lx / fillStep, lz / fillStep, fillStep) >= 1.25f) {
                                continue; // Never spawn trees perched on sheer rock cliffs
                            }
                            TreeCanopyStyle style = classifyTreeCanopy(colBiomeKey[cIdx], colBiomeObj[cIdx]);
                            if (style == null || gY > style.maxTreeY()) {
                                continue;
                            }
                            float prob = ((h >>> 12) & 0xFFFF) / 65536.0f;
                            if (prob >= style.density()) {
                                continue;
                            }
                            int span = Math.max(1, (style.maxHeight() - style.minHeight()) + 1);
                            int treeH = style.minHeight() + ((h & 0x7FFFFFFF) % span);
                            int topY = Math.min(maxY - 1, gY + treeH);
                            if (topY > maxFillY) {
                                maxFillY = topY;
                            }
                            chunkTrees.add(new ProceduralTree(lx, gY, lz, topY, colBiomeId[cIdx], style));
                        }
                    }
                }

                int uniformStone = VoxelSection.pack(stoneId, defaultBiomeId, 13, 0, false, false, false);
                int uniformDeepslate = VoxelSection.pack(deepslateId, defaultBiomeId, 13, 0, false, false, false);
                int uniformWater = VoxelSection.pack(waterId, defaultBiomeId, 13, 0, true, false, false);
                boolean hasSpecialStrataBiome = false;
                for (int ci = 0; ci < colsPerChunk; ci++) {
                    int bFlags = profileForBiome(colBiomeKey[ci]).flags();
                    if ((bFlags & (BF_BADLANDS | BF_VOLCANIC_BLACKSTONE | BF_WHITE_CLIFF | BF_DESERT_OR_BEACH)) != 0) {
                        hasSpecialStrataBiome = true;
                        break;
                    }
                }
                int uniformUndergroundMargin = (surfaceEval != null || hasSpecialStrataBiome) ? 32 : 4;

                VoxelSection[] sections = new VoxelSection[sectionCount];
                for (int s = 0; s < sectionCount; s++) {
                    int secMinY = (minSectionY + s) << 4;
                    int secMaxY = secMinY + 15;

                    if (maxFillY < secMinY) {
                        sections[s] = VoxelSection.EMPTY;
                        continue;
                    }
                    if (!anyVoid && minSolidY != Integer.MAX_VALUE
                            && (secMaxY < minSolidY - uniformUndergroundMargin || (secMaxY < minSolidY - 4 && secMaxY < 32))) {
                        sections[s] = VoxelSection.ofUniform(secMaxY < 0 ? uniformDeepslate : uniformStone);
                        continue;
                    }
                    // Collapse deep interior ocean sections directly to uniform water (0 B RAM, 0 voxel fills!)
                    if (!anyVoid && !anyIsland && singleBiome && maxSolidY != Integer.MIN_VALUE
                            && maxSolidY < secMinY && secMaxY < seaLevel - 1) {
                        sections[s] = VoxelSection.ofUniform(uniformWater);
                        continue;
                    }

                    int[] arr = sectionScratch;
                    scratch.sectionDirty = true;
                    boolean anyWritten = false;

                    for (int czIdx = 0; czIdx < colsPerChunkAxis; czIdx++) {
                        int lz0 = czIdx * fillStep;
                        int colWz = chunkWorldZ + lz0 + halfStep;
                        for (int cxIdx = 0; cxIdx < colsPerChunkAxis; cxIdx++) {
                            int lx0 = cxIdx * fillStep;
                            int colWx = chunkWorldX + lx0 + halfStep;
                            int colIdx = czIdx * colsPerChunkAxis + cxIdx;
                            int gY = colGroundY[colIdx];
                            int iBot = colIslandBot[colIdx];
                            int iTop = colIslandTop[colIdx];
                            boolean hasIsland = iBot != Integer.MIN_VALUE;
                            String bKey = colBiomeKey[colIdx];
                            Biome bObj = colBiomeObj[colIdx];
                            int bId = colBiomeId[colIdx];

                            if (gY != Integer.MIN_VALUE) {
                                boolean underwater = gY < seaLevel - 1;
                                // 1. Solid ground column up to gY (evaluates real SurfaceRules down exposed cliff walls!)
                                if (secMinY <= gY) {
                                    int yTop = Math.min(secMaxY, gY);
                                    int minNeighborY = computeMinNeighborGroundY(colGroundY, colsPerChunkAxis, cxIdx, czIdx, gY);
                                    boolean onChunkEdge = (cxIdx == 0 || cxIdx == colsPerChunkAxis - 1
                                            || czIdx == 0 || czIdx == colsPerChunkAxis - 1);
                                    if (onChunkEdge && (surfaceEval != null || hasSpecialStrataBiome)) {
                                        minNeighborY = Math.min(minNeighborY, gY - 32);
                                    }
                                    int exposedFloorY = Math.max(minY, Math.max(gY - MAX_EXPOSED_CLIFF_EVAL_DEPTH, Math.min(gY - 3, minNeighborY)));
                                    boolean inExposedRange = yTop >= exposedFloorY;
                                    float slope = inExposedRange
                                            ? computeColumnSlopePerBlock(colGroundY, colsPerChunkAxis, cxIdx, czIdx, fillStep)
                                            : 0.0f;

                                    if (surfaceEval != null && inExposedRange) {
                                        surfaceEval.beginColumn(
                                                evalCtx, colWx, colWz, gY, minNeighborY, seaLevel, underwater, slope >= 1.0f, bKey, bObj);
                                        for (int wy = secMinY; wy <= yTop; wy++) {
                                            int depth = gY - wy;
                                            int packed;
                                            if (wy >= exposedFloorY) {
                                                String blkKey = surfaceEval.evaluateAt(evalCtx, wy, depth + 1, 64);
                                                int blkId = cachedRegister(blockPalette, blockCache, blkKey);
                                                if (depth == 0) {
                                                    boolean skyExposed = !underwater && !hasIsland;
                                                    int skyLight = underwater ? 11 : (hasIsland ? 13 : 15);
                                                    packed = VoxelSection.pack(blkId, bId, skyLight, 0, false, skyExposed, true);
                                                } else {
                                                    int skyLight = underwater ? 11 : 13;
                                                    packed = VoxelSection.pack(blkId, bId, skyLight, 0, false, false, false);
                                                }
                                            } else {
                                                int blk = (wy < 0) ? deepslateId : stoneId;
                                                packed = VoxelSection.pack(blk, bId, 13, 0, false, false, false);
                                            }
                                            fillColumnVoxel(arr, wy & 15, lx0, lz0, fillStep, packed);
                                            anyWritten = true;
                                        }
                                    } else {
                                        SurfaceBlocks sb = (yTop >= gY - 3)
                                                ? classifySurface(bKey, gY, seaLevel, underwater, slope)
                                                : null;
                                        int topBlkId = (sb != null) ? cachedRegister(blockPalette, blockCache, sb.topBlock()) : stoneId;
                                        int subBlkId = (sb != null) ? cachedRegister(blockPalette, blockCache, sb.subBlock()) : stoneId;

                                        for (int wy = secMinY; wy <= yTop; wy++) {
                                            int depth = gY - wy;
                                            int packed;
                                            if (depth == 0) {
                                                boolean skyExposed = !underwater && !hasIsland;
                                                int skyLight = underwater ? 11 : (hasIsland ? 13 : 15);
                                                packed = VoxelSection.pack(topBlkId, bId, skyLight, 0, false, skyExposed, true);
                                            } else if (depth <= 3) {
                                                int skyLight = underwater ? 11 : 13;
                                                packed = VoxelSection.pack(subBlkId, bId, skyLight, 0, false, false, false);
                                            } else if (wy >= exposedFloorY) {
                                                int blk = cachedRegister(blockPalette, blockCache,
                                                        classifyCliffStratumFallback(bKey, wy, seaLevel, slope));
                                                packed = VoxelSection.pack(blk, bId, 13, 0, false, false, false);
                                            } else {
                                                int blk = (wy < 0) ? deepslateId : stoneId;
                                                packed = VoxelSection.pack(blk, bId, 13, 0, false, false, false);
                                            }
                                            fillColumnVoxel(arr, wy & 15, lx0, lz0, fillStep, packed);
                                            anyWritten = true;
                                        }
                                    }
                                }

                                // 2. Water / ice column between gY + 1 and seaLevel - 1
                                if (underwater && secMaxY > gY && secMinY < seaLevel) {
                                    int wStart = Math.max(secMinY, gY + 1);
                                    int wEnd = Math.min(secMaxY, seaLevel - 1);
                                    boolean iceCap = (wEnd == seaLevel - 1)
                                            && (profileForBiome(bKey).flags() & BF_FROZEN_WATER) != 0;
                                    int iceId = iceCap ? cachedRegister(blockPalette, blockCache, "minecraft:ice") : waterId;

                                    for (int wy = wStart; wy <= wEnd; wy++) {
                                        int packed;
                                        if (wy == seaLevel - 1) {
                                            boolean skyExposed = !hasIsland;
                                            int skyLight = hasIsland ? 13 : 15;
                                            if (iceCap) {
                                                packed = VoxelSection.pack(iceId, bId, skyLight, 0, false, skyExposed, false);
                                            } else {
                                                packed = VoxelSection.pack(waterId, bId, skyLight, 0, true, skyExposed, false);
                                            }
                                        } else {
                                            packed = VoxelSection.pack(waterId, bId, 13, 0, true, false, false);
                                        }
                                        fillColumnVoxel(arr, wy & 15, lx0, lz0, fillStep, packed);
                                        anyWritten = true;
                                    }
                                }
                            }

                            // 3. Floating island slab [iBot..iTop]
                            if (hasIsland && secMinY <= iTop && secMaxY >= iBot) {
                                int yStart = Math.max(secMinY, iBot);
                                int yEnd = Math.min(secMaxY, iTop);
                                SurfaceBlocks sb = (yEnd >= iTop - 3)
                                        ? classifySurface(bKey, iTop, seaLevel, false)
                                        : null;
                                int topBlkId = (sb != null) ? cachedRegister(blockPalette, blockCache, sb.topBlock()) : stoneId;
                                int subBlkId = (sb != null) ? cachedRegister(blockPalette, blockCache, sb.subBlock()) : stoneId;

                                for (int wy = yStart; wy <= yEnd; wy++) {
                                    int depth = iTop - wy;
                                    int packed;
                                    if (depth == 0) {
                                        packed = VoxelSection.pack(topBlkId, bId, 15, 0, false, true, true);
                                    } else if (depth <= 3) {
                                        packed = VoxelSection.pack(subBlkId, bId, 13, 0, false, false, false);
                                    } else {
                                        packed = VoxelSection.pack(stoneId, bId, 13, 0, false, false, false);
                                    }
                                    fillColumnVoxel(arr, wy & 15, lx0, lz0, fillStep, packed);
                                    anyWritten = true;
                                }
                            }

                            // 4. Coarse far-tile forest canopy silhouette (fillStep >= 4), capped to natural rolling woodland
                            int cTop = colCanopyTopY[colIdx];
                            if (cTop != Integer.MIN_VALUE && !hasIsland && secMaxY > gY && secMinY <= cTop
                                    && computeColumnSlopePerBlock(colGroundY, colsPerChunkAxis, cxIdx, czIdx, fillStep) < 1.15f) {
                                TreeCanopyStyle st = colCanopyStyle[colIdx];
                                int leafId = cachedRegister(blockPalette, blockCache, st.leafBlock());
                                int snowId = st.snowyTop() ? cachedRegister(blockPalette, blockCache, "minecraft:snow_block") : leafId;
                                int clampedTop = Math.min(cTop, gY + 4);
                                int yStart = Math.max(secMinY, gY + 1);
                                int yEnd = Math.min(secMaxY, clampedTop);
                                for (int wy = yStart; wy <= yEnd; wy++) {
                                    boolean top = (wy == clampedTop);
                                    int blk = (top && st.snowyTop()) ? snowId : leafId;
                                    int packed = VoxelSection.pack(blk, bId, top ? 15 : 14, 0, false, top, true);
                                    fillColumnVoxel(arr, wy & 15, lx0, lz0, fillStep, packed);
                                    anyWritten = true;
                                }
                            } else if (fillStep <= 2 && gY != Integer.MIN_VALUE && !hasIsland
                                    && gY >= seaLevel && (gY + 1) >= secMinY && (gY + 1) <= secMaxY
                                    && computeColumnSlopePerBlock(colGroundY, colsPerChunkAxis, cxIdx, czIdx, fillStep) < 0.85f) {
                                // Procedural grass, wildflowers & pink petals on flat/rolling meadows and plains!
                                String floraKey = pickProceduralGroundFlora(bKey, colWx, colWz, gY, seaLevel);
                                if (floraKey != null) {
                                    int floraId = cachedRegister(blockPalette, blockCache, floraKey);
                                    int packedFlora = VoxelSection.pack(floraId, bId, 15, 0, false, true, true);
                                    fillColumnVoxel(arr, (gY + 1) & 15, lx0, lz0, fillStep, packedFlora);
                                    anyWritten = true;
                                }
                            }
                        }
                    }

                    // 5. High-detail 3D procedural trees for near/mid Turbo tiles (fillStep <= 2)
                    if (!chunkTrees.isEmpty()) {
                        for (int ti = 0, tn = chunkTrees.size(); ti < tn; ti++) {
                            ProceduralTree tree = chunkTrees.get(ti);
                            if (tree.topY() < secMinY || tree.baseY() + 1 > secMaxY) {
                                continue;
                            }
                            if (stampProceduralTreeInSection(arr, secMinY, secMaxY, tree, blockPalette)) {
                                anyWritten = true;
                            }
                        }
                    }

                    if (anyWritten) {
                        sections[s] = VoxelSection.of(arr);
                        Arrays.fill(arr, 0);
                    } else {
                        sections[s] = VoxelSection.EMPTY;
                    }
                    scratch.sectionDirty = false;
                }

                results[chunkSlot] = new VoxelChunkSnapshot(
                        baseCx + cdx, baseCz + cdz, minSectionY, sectionCount, blockPalette, biomePalette, sections);
            }
        }
        return results;
    }

    /**
     * Checks whether the current world generator supports direct {@link NoiseRouter#finalDensity()} probing.
     */
    public static boolean supportsDirectDensity(ChunkGenerator generator, RandomState randomState) {
        return extractFinalDensity(generator, randomState) != null;
    }

    private static DensityFunction extractFinalDensity(ChunkGenerator generator, RandomState randomState) {
        if (generator instanceof NoiseBasedChunkGenerator && randomState != null && randomState.router() != null) {
            return randomState.router().finalDensity();
        }
        return null;
    }

    private static AnchorSample sampleAnchorFromDensity(
            DensityFunction initialDensity,
            DensityFunction finalDensity,
            Climate.Sampler climateSampler,
            MutablePointContext ctx,
            int wx,
            int wz,
            int minY,
            int maxY,
            int seaLevel,
            int hintY,
            boolean fastFarMode,
            BiomeSource biomeSource,
            IdentityHashMap<Biome, String> biomeKeyCache) {
        int topBound = maxY - 1;
        if (topBound < minY) {
            return new AnchorSample(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, "minecraft:plains");
        }
        // Always scan top-down with true finalDensity (2D splines are already DAG-memoized per column in FastDensityCompiler!).
        // Never substitute initialDensityWithoutJaggedness and never walk bottom-up from hintY, which previously got trapped
        // inside caves beneath coastal islands, jagged peaks, shattered savannas, and mesa hoodoos — making whole mountains/islands vanish!
        int topY = findHighestSolidSurfaceTopDown(finalDensity, ctx, wx, wz, minY, topBound, seaLevel, hintY, 1);
        if (topY == Integer.MIN_VALUE) {
            return new AnchorSample(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, "minecraft:plains");
        }

        Holder<Biome> biomeHolder = lookupBiomeHolder(biomeSource, climateSampler, wx, topY, wz);
        String biomeKey = resolveBiomeKey(biomeHolder, biomeKeyCache);
        Biome biomeObj = (biomeHolder != null && biomeHolder.isBound()) ? biomeHolder.value() : null;

        // Detect floating islands / sky arches at ALL distances (> seaLevel + 24) so sky islands never pop in late!
        if (topY >= seaLevel + SKY_ISLAND_CHECK_ABOVE_SEA) {
            int probeA = Math.max(seaLevel + 2, topY - 24);
            int probeB = Math.max(seaLevel + 2, topY - SKY_ISLAND_PROBE_DROP);
            int airProbe = !isSolidDensity(finalDensity, ctx, wx, probeA, wz)
                    ? probeA
                    : (!isSolidDensity(finalDensity, ctx, wx, probeB, wz) ? probeB : Integer.MIN_VALUE);
            if (airProbe != Integer.MIN_VALUE) {
                int islandBot = refineIslandBottom(finalDensity, ctx, wx, wz, airProbe, topY);
                int groundY = findHighestSolidSurfaceTopDown(finalDensity, ctx, wx, wz, minY, airProbe - 1, seaLevel, seaLevel, 2);
                return new AnchorSample(groundY, islandBot, topY, biomeKey, biomeObj);
            }
        }

        return new AnchorSample(topY, Integer.MIN_VALUE, topY, biomeKey, biomeObj);
    }

    public static int findHighestSolidSurfaceTopDown(
            DensityFunction probeFn,
            int wx,
            int wz,
            int minY,
            int topBound,
            int seaLevel,
            int hintY,
            int refineTol) {
        return findHighestSolidSurfaceTopDown(
                probeFn, new MutablePointContext(), wx, wz, minY, topBound, seaLevel, hintY, refineTol);
    }

    /**
     * Strictly top-down surface finder: scans high sky down to {@code hintCeiling} in 16-block steps, then scans
     * {@code hintCeiling} down to {@code minY} in 8-block steps before binary-refining to 1-block precision.
     * Guarantees caves underneath mountains or islands can NEVER hide the mountain/island above them!
     */
    private static int findHighestSolidSurfaceTopDown(
            DensityFunction probeFn,
            MutablePointContext ctx,
            int wx,
            int wz,
            int minY,
            int topBound,
            int seaLevel,
            int hintY,
            int refineTol) {
        if (topBound < minY) {
            return Integer.MIN_VALUE;
        }
        if (isSolidDensity(probeFn, ctx, wx, topBound, wz)) {
            return topBound;
        }

        int hintCeiling = clampInt(Math.max(hintY + 48, seaLevel + 112), minY, topBound);
        int prevAir = topBound;

        // Phase 1: Fast 16-block scan through upper atmosphere (topBound down to hintCeiling)
        int y = topBound - 16;
        while (y > hintCeiling) {
            if (isSolidDensity(probeFn, ctx, wx, y, wz)) {
                return refineTopSurface(probeFn, ctx, wx, wz, y, prevAir, refineTol);
            }
            prevAir = y;
            y -= 16;
        }

        // Phase 2: Fine 8-block top-down scan from hintCeiling down to minY (catches thin floating islands, arches & peaks!)
        y = Math.min(prevAir - 8, hintCeiling);
        while (y >= minY) {
            if (isSolidDensity(probeFn, ctx, wx, y, wz)) {
                return refineTopSurface(probeFn, ctx, wx, wz, y, prevAir, refineTol);
            }
            prevAir = y;
            y -= 8;
        }

        if (prevAir > minY && isSolidDensity(probeFn, ctx, wx, minY, wz)) {
            return refineTopSurface(probeFn, ctx, wx, wz, minY, prevAir, refineTol);
        }
        return Integer.MIN_VALUE;
    }

    private static int refineTopSurface(
            DensityFunction density, MutablePointContext ctx, int wx, int wz, int solidLo, int airHi, int tolerance) {
        int lo = solidLo;
        int hi = airHi;
        while (hi - lo > tolerance) {
            int mid = lo + ((hi - lo) >> 1);
            if (isSolidDensity(density, ctx, wx, mid, wz)) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static int refineIslandBottom(
            DensityFunction density, MutablePointContext ctx, int wx, int wz, int airLo, int solidHi) {
        int lo = airLo;
        int hi = solidHi;
        while (hi - lo > 1) {
            int mid = lo + ((hi - lo) >> 1);
            if (isSolidDensity(density, ctx, wx, mid, wz)) {
                hi = mid;
            } else {
                lo = mid;
            }
        }
        return hi;
    }

    private static boolean isSolidDensity(DensityFunction density, MutablePointContext ctx, int wx, int wy, int wz) {
        ctx.set(wx, wy, wz);
        return density.compute(ctx) > 0.0;
    }

    private static AnchorSample sampleAnchorFromBaseColumn(
            ChunkGenerator generator,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            int wx,
            int wz,
            int minY,
            int maxY,
            BiomeSource biomeSource,
            IdentityHashMap<Biome, String> biomeKeyCache) {
        NoiseColumn col = generator.getBaseColumn(wx, wz, heightAccessor, randomState);
        if (col == null) {
            return new AnchorSample(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, "minecraft:plains");
        }
        int topSolid = Integer.MIN_VALUE;
        for (int wy = maxY - 1; wy >= minY; wy--) {
            BlockState state = col.getBlock(wy);
            if (isSolidTerrain(state)) {
                topSolid = wy;
                break;
            }
        }
        if (topSolid == Integer.MIN_VALUE) {
            return new AnchorSample(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, "minecraft:plains");
        }
        Holder<Biome> biomeHolder = lookupBiomeHolder(
                biomeSource, randomState != null ? randomState.sampler() : null, wx, topSolid, wz);
        String biomeKey = resolveBiomeKey(biomeHolder, biomeKeyCache);
        Biome biomeObj = (biomeHolder != null && biomeHolder.isBound()) ? biomeHolder.value() : null;
        return new AnchorSample(topSolid, Integer.MIN_VALUE, topSolid, biomeKey, biomeObj);
    }

    private static Holder<Biome> lookupBiomeHolder(
            BiomeSource biomeSource, Climate.Sampler sampler, int wx, int wy, int wz) {
        if (biomeSource == null || sampler == null) {
            return null;
        }
        return biomeSource.getNoiseBiome(wx >> 2, wy >> 2, wz >> 2, sampler);
    }

    private static String resolveBiomeKey(Holder<Biome> holder, IdentityHashMap<Biome, String> biomeKeyCache) {
        if (holder == null || !holder.isBound()) {
            return "minecraft:plains";
        }
        Biome biomeObj = holder.value();
        String cached = biomeKeyCache.get(biomeObj);
        if (cached != null) {
            return cached;
        }
        String key = holder.unwrapKey()
                .map(k -> k.location().toString())
                .orElse("minecraft:plains");
        biomeKeyCache.put(biomeObj, key);
        return key;
    }

    private static int interpolateGroundY(
            AnchorSample a00, AnchorSample a10, AnchorSample a01, AnchorSample a11,
            float fx, float fz, int minY, int maxY) {
        int g00 = a00.groundY();
        int g10 = a10.groundY();
        int g01 = a01.groundY();
        int g11 = a11.groundY();
        if (g00 != Integer.MIN_VALUE && g10 != Integer.MIN_VALUE
                && g01 != Integer.MIN_VALUE && g11 != Integer.MIN_VALUE) {
            return clampY(bilinearInt(g00, g10, g01, g11, fx, fz), minY, maxY - 1);
        }
        float w00 = (1.0f - fx) * (1.0f - fz);
        float w10 = fx * (1.0f - fz);
        float w01 = (1.0f - fx) * fz;
        float w11 = fx * fz;
        float validW = 0.0f;
        float sum = 0.0f;
        if (g00 != Integer.MIN_VALUE) {
            validW += w00;
            sum += g00 * w00;
        }
        if (g10 != Integer.MIN_VALUE) {
            validW += w10;
            sum += g10 * w10;
        }
        if (g01 != Integer.MIN_VALUE) {
            validW += w01;
            sum += g01 * w01;
        }
        if (g11 != Integer.MIN_VALUE) {
            validW += w11;
            sum += g11 * w11;
        }
        if (validW < 0.25f) {
            return Integer.MIN_VALUE;
        }
        return clampY(Math.round(sum / validW), minY, maxY - 1);
    }

    private static boolean stampProceduralTreeInSection(
            int[] secArr,
            int secMinY,
            int secMaxY,
            ProceduralTree tree,
            CanonicalPalette blockPalette) {
        TreeCanopyStyle style = tree.style();
        int leafId = blockPalette.getOrRegister(style.leafBlock());
        int logId = blockPalette.getOrRegister(style.logBlock());
        int snowId = style.snowyTop() ? blockPalette.getOrRegister("minecraft:snow_block") : leafId;
        int bId = tree.biomeId();

        int totalH = Math.max(4, tree.topY() - tree.baseY());
        int canopyStart = tree.baseY() + Math.max(2, totalH / 3);
        int trunkEnd = Math.max(canopyStart, tree.topY() - 2);
        boolean wrote = false;

        int yStart = Math.max(secMinY, tree.baseY() + 1);
        int yEnd = Math.min(secMaxY, tree.topY());
        int packedLog = VoxelSection.pack(logId, bId, 13, 0, false, false, true);

        for (int wy = yStart; wy <= yEnd; wy++) {
            int ly = wy & 15;
            if (wy <= trunkEnd) {
                secArr[VoxelSection.index(tree.lx(), ly, tree.lz())] = packedLog;
                wrote = true;
            }
            if (wy < canopyStart) {
                continue;
            }

            int distFromTop = tree.topY() - wy;
            int radius;
            boolean trimCorners;
            if (style.conical()) {
                if (distFromTop == 0) {
                    radius = 0;
                    trimCorners = false;
                } else if (distFromTop <= 2) {
                    radius = 1;
                    trimCorners = (distFromTop == 1);
                } else {
                    radius = style.radius();
                    trimCorners = true;
                }
            } else {
                if (distFromTop == 0) {
                    radius = 1;
                    trimCorners = true;
                } else if (distFromTop == 1) {
                    radius = style.radius();
                    trimCorners = true;
                } else {
                    radius = style.radius();
                    trimCorners = (wy == canopyStart);
                }
            }

            boolean topCrown = (distFromTop == 0);
            int blk = (topCrown && style.snowyTop()) ? snowId : leafId;
            int packedLeaf = VoxelSection.pack(blk, bId, topCrown ? 15 : 14, 0, false, topCrown, true);

            for (int dz = -radius; dz <= radius; dz++) {
                int z = tree.lz() + dz;
                if (z < 0 || z > 15) {
                    continue;
                }
                for (int dx = -radius; dx <= radius; dx++) {
                    int x = tree.lx() + dx;
                    if (x < 0 || x > 15) {
                        continue;
                    }
                    if (trimCorners && radius > 0 && Math.abs(dx) == radius && Math.abs(dz) == radius) {
                        continue;
                    }
                    if (dx == 0 && dz == 0 && wy <= trunkEnd) {
                        continue;
                    }
                    secArr[VoxelSection.index(x, ly, z)] = packedLeaf;
                    wrote = true;
                }
            }
        }
        return wrote;
    }

    private static int hash2d(int x, int z) {
        int h = x * 0x27D4EB2D ^ z * 0x165667B1;
        h ^= (h >>> 15);
        h *= 0x85EBCA6B;
        h ^= (h >>> 13);
        return h;
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static void fillColumnVoxel(int[] secArr, int ly, int lx0, int lz0, int fillStep, int packed) {
        int yOff = ly << 8;
        for (int dz = 0; dz < fillStep; dz++) {
            int zRow = yOff | ((lz0 + dz) << 4);
            Arrays.fill(secArr, zRow + lx0, zRow + lx0 + fillStep, packed);
        }
    }

    private static int clampY(int y, int minY, int maxInclusive) {
        return Math.max(minY, Math.min(maxInclusive, y));
    }

    private static boolean isSolidTerrain(BlockState state) {
        return state != null
                && !state.isAir()
                && !state.getFluidState().is(FluidTags.WATER)
                && state.getFluidState().isEmpty()
                && !state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
    }

    private static final class MutablePointContext implements DensityFunction.FunctionContext {
        private int x;
        private int y;
        private int z;

        void set(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override
        public int blockX() {
            return x;
        }

        @Override
        public int blockY() {
            return y;
        }

        @Override
        public int blockZ() {
            return z;
        }
    }
}
