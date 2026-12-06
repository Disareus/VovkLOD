package com.disareus.vovklod.producer;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.Noises;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.placement.CaveSurface;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lock-free, off-server AST evaluator for Minecraft 1.21.1's real {@link SurfaceRules.RuleSource} tree
 * (including vanilla, Terralith, Tectonic, Biomes O' Plenty, and custom datapack surface rules).
 *
 * <p>Compiles {@link NoiseGeneratorSettings#surfaceRule()} once per {@link RandomState} into a compact,
 * zero-allocation evaluator supporting all standard rule &amp; condition types (sequences, biome filters,
 * badlands clay bands via {@link SurfaceSystem}, vertical gradients, noise thresholds, stone depth, water
 * depth, Y anchors, steepness, holes, temperature, and preliminary surface).
 */
public final class RealSurfaceRuleEvaluator {
    private static final Logger LOGGER = LoggerFactory.getLogger("VovKLod");
    private static final int MAX_CACHED_EVALUATORS = 8;

    private static final String[] FALLBACK_CLAY_BANDS = buildFallbackClayBands();

    private static final MethodHandle SURFACE_DEPTH_MH = resolveSurfaceMethod("getSurfaceDepth", int.class, int.class);
    private static final MethodHandle SURFACE_SECONDARY_MH = resolveSurfaceMethod("getSurfaceSecondary", int.class, int.class);
    private static final MethodHandle SURFACE_BAND_MH = resolveSurfaceMethod("getBand", int.class, int.class, int.class);
    private static final AtomicBoolean LOGGED_REFLECTION_WARN = new AtomicBoolean(false);

    private static final Object CACHE_LOCK = new Object();
    private static final Map<RandomState, RealSurfaceRuleEvaluator> CACHE = new WeakHashMap<>(4);

    private final SurfaceSystem surfaceSystem;
    private final NormalNoise fallbackSurfaceNoise;
    private final NormalNoise fallbackSecondaryNoise;
    private final CompiledRule rootRule;
    private final String defaultBlockKey;
    private final ConcurrentHashMap<BlockState, String> blockKeyCache = new ConcurrentHashMap<>(64);

    @FunctionalInterface
    private interface CompiledRule {
        String tryApply(EvalContext ctx);
    }

    @FunctionalInterface
    private interface CompiledCondition {
        boolean test(EvalContext ctx);
    }

    /**
     * Reusable per-thread mutable evaluation context (zero allocations per column/voxel).
     */
    public static final class EvalContext {
        final BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
        int wx;
        int wy;
        int wz;
        int groundY;
        int minSurfaceLevel;
        int waterHeight;
        int stoneDepthAbove;
        int stoneDepthBelow;
        int surfaceDepth;
        double surfaceSecondary;
        boolean secondaryComputed;
        boolean steep;
        String biomeKey;
        Biome biomeObj;
        RealSurfaceRuleEvaluator owner;

        void beginColumn(
                RealSurfaceRuleEvaluator owner,
                int wx,
                int wz,
                int groundY,
                int minNeighborGroundY,
                int waterHeight,
                boolean steep,
                String biomeKey,
                Biome biomeObj) {
            this.owner = owner;
            this.wx = wx;
            this.wz = wz;
            this.groundY = groundY;
            this.waterHeight = waterHeight;
            this.steep = steep;
            this.biomeKey = (biomeKey != null) ? biomeKey : "minecraft:plains";
            this.biomeObj = biomeObj;
            this.surfaceDepth = owner.sampleSurfaceDepth(wx, wz);
            this.secondaryComputed = false;
            this.surfaceSecondary = 0.0;
            // Outer terrain & exposed cliff faces (down to minNeighborGroundY) sit above preliminary surface level
            this.minSurfaceLevel = Math.min(groundY, minNeighborGroundY) + this.surfaceDepth - 8;
        }

        void setY(int wy, int stoneDepthAbove, int stoneDepthBelow) {
            this.wy = wy;
            this.stoneDepthAbove = stoneDepthAbove;
            this.stoneDepthBelow = stoneDepthBelow;
        }

        double surfaceSecondary() {
            if (!secondaryComputed) {
                surfaceSecondary = owner.sampleSurfaceSecondary(wx, wz);
                secondaryComputed = true;
            }
            return surfaceSecondary;
        }
    }

    private RealSurfaceRuleEvaluator(
            SurfaceSystem surfaceSystem,
            NormalNoise fallbackSurfaceNoise,
            NormalNoise fallbackSecondaryNoise,
            CompiledRule rootRule,
            String defaultBlockKey) {
        this.surfaceSystem = surfaceSystem;
        this.fallbackSurfaceNoise = fallbackSurfaceNoise;
        this.fallbackSecondaryNoise = fallbackSecondaryNoise;
        this.rootRule = rootRule;
        this.defaultBlockKey = defaultBlockKey;
    }

    /**
     * Returns a cached {@link RealSurfaceRuleEvaluator} for the given noise generator and random state,
     * or {@code null} if the generator is not a {@link NoiseBasedChunkGenerator} or lacks surface rules.
     */
    public static RealSurfaceRuleEvaluator forGenerator(
            ChunkGenerator generator, RandomState randomState, LevelHeightAccessor heightAccessor) {
        if (!(generator instanceof NoiseBasedChunkGenerator nbg) || randomState == null || heightAccessor == null) {
            return null;
        }
        synchronized (CACHE_LOCK) {
            RealSurfaceRuleEvaluator cached = CACHE.get(randomState);
            if (cached != null) {
                return cached;
            }
        }
        try {
            Holder<NoiseGeneratorSettings> settingsHolder = nbg.generatorSettings();
            if (settingsHolder == null || !settingsHolder.isBound()) {
                return null;
            }
            NoiseGeneratorSettings settings = settingsHolder.value();
            SurfaceRules.RuleSource ruleSource = settings.surfaceRule();
            if (ruleSource == null) {
                return null;
            }
            WorldGenerationContext wgCtx = new WorldGenerationContext(generator, heightAccessor);
            SurfaceSystem surfaceSystem = randomState.surfaceSystem();
            NormalNoise surfNoise = randomState.getOrCreateNoise(Noises.SURFACE);
            NormalNoise secNoise = randomState.getOrCreateNoise(Noises.SURFACE_SECONDARY);
            String defaultBlock = blockStateToKey(settings.defaultBlock());
            if (defaultBlock == null || defaultBlock.isEmpty()) {
                defaultBlock = "minecraft:stone";
            }

            CompilerState compiler = new CompilerState(randomState, wgCtx);
            CompiledRule compiled = compiler.compileRule(ruleSource);
            if (compiled == null) {
                return null;
            }

            RealSurfaceRuleEvaluator eval = new RealSurfaceRuleEvaluator(
                    surfaceSystem, surfNoise, secNoise, compiled, defaultBlock);
            synchronized (CACHE_LOCK) {
                if (CACHE.size() >= MAX_CACHED_EVALUATORS) {
                    CACHE.clear();
                }
                CACHE.put(randomState, eval);
            }
            return eval;
        } catch (RuntimeException ex) {
            if (LOGGED_REFLECTION_WARN.compareAndSet(false, true)) {
                LOGGER.warn("VovKLod RealSurfaceRuleEvaluator unavailable, falling back to heuristic surface classifier: {}",
                        ex.toString());
            }
            return null;
        }
    }

    /**
     * Clears cached compiled evaluators (e.g. on world unload).
     */
    public static void clearCache() {
        synchronized (CACHE_LOCK) {
            CACHE.clear();
        }
    }

    /**
     * Prepares {@code ctx} for evaluating one vertical column at world {@code (wx, wz)}.
     */
    public void beginColumn(
            EvalContext ctx,
            int wx,
            int wz,
            int groundY,
            int minNeighborGroundY,
            int seaLevel,
            boolean underwater,
            boolean steep,
            String biomeKey,
            Biome biomeObj) {
        int waterHeight = underwater ? seaLevel : Integer.MIN_VALUE;
        ctx.beginColumn(this, wx, wz, groundY, minNeighborGroundY, waterHeight, steep, biomeKey, biomeObj);
    }

    /**
     * Evaluates the world's real {@link SurfaceRules} at height {@code wy} inside the column prepared by
     * {@link #beginColumn}, returning a canonical block ID (never {@code null}).
     */
    public String evaluateAt(EvalContext ctx, int wy, int stoneDepthAbove, int stoneDepthBelow) {
        ctx.setY(wy, stoneDepthAbove, stoneDepthBelow);
        String result = rootRule.tryApply(ctx);
        if (result != null) {
            return result;
        }
        return (wy < 0 && "minecraft:stone".equals(defaultBlockKey)) ? "minecraft:deepslate" : defaultBlockKey;
    }

    public String defaultBlockKey() {
        return defaultBlockKey;
    }

    /**
     * Pure-Java 64-layer vanilla-style Badlands terracotta band lookup (used by fallback surface synthesis &amp; tests).
     */
    public static String fallbackClayBand(int worldY) {
        return FALLBACK_CLAY_BANDS[Math.floorMod(worldY, FALLBACK_CLAY_BANDS.length)];
    }

    int sampleSurfaceDepth(int wx, int wz) {
        if (surfaceSystem != null && SURFACE_DEPTH_MH != null) {
            try {
                return (int) SURFACE_DEPTH_MH.invoke(surfaceSystem, wx, wz);
            } catch (Throwable ignored) {
                // Fall through to noise fallback
            }
        }
        double d = (fallbackSurfaceNoise != null) ? fallbackSurfaceNoise.getValue(wx, 0.0, wz) : 0.0;
        return (int) (d * 2.75 + 3.0 + (hashFrac(wx, wz) * 0.25));
    }

    double sampleSurfaceSecondary(int wx, int wz) {
        if (surfaceSystem != null && SURFACE_SECONDARY_MH != null) {
            try {
                return (double) SURFACE_SECONDARY_MH.invoke(surfaceSystem, wx, wz);
            } catch (Throwable ignored) {
                // Fall through to noise fallback
            }
        }
        return (fallbackSecondaryNoise != null) ? fallbackSecondaryNoise.getValue(wx, 0.0, wz) : 0.0;
    }

    String sampleClayBand(int wx, int wy, int wz) {
        if (surfaceSystem != null && SURFACE_BAND_MH != null) {
            try {
                BlockState state = (BlockState) SURFACE_BAND_MH.invoke(surfaceSystem, wx, wy, wz);
                if (state != null) {
                    return cachedBlockKey(state);
                }
            } catch (Throwable ignored) {
                // Fall through to deterministic 64-band terracotta LUT
            }
        }
        int offset = (fallbackSurfaceNoise != null)
                ? (int) Math.round(fallbackSurfaceNoise.getValue(wx * 0.25, 0.0, wz * 0.25) * 4.0)
                : 0;
        return FALLBACK_CLAY_BANDS[Math.floorMod(wy + offset, FALLBACK_CLAY_BANDS.length)];
    }

    private String cachedBlockKey(BlockState state) {
        String cached = blockKeyCache.get(state);
        if (cached != null) {
            return cached;
        }
        String key = blockStateToKey(state);
        if (key == null || key.isEmpty()) {
            key = defaultBlockKey;
        }
        if (blockKeyCache.size() < 2048) {
            blockKeyCache.putIfAbsent(state, key);
        }
        return key;
    }

    private static float gradientHashFloat(long seed, int x, int y, int z) {
        long h = seed ^ (x * 0x9E3779B97F4A7C15L) ^ (y * 0xBF58476D1CE4E5B9L) ^ (z * 0x94D049BB133111EBL);
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        h ^= (h >>> 31);
        return (h >>> 40) * (1.0f / 16777216.0f);
    }

    private static String blockStateToKey(BlockState state) {
        if (state == null) {
            return null;
        }
        return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
    }

    private static final class CompilerState {
        private static final SurfaceRules.RuleSource BANDLANDS_SINGLETON = SurfaceRules.bandlands();
        private static final SurfaceRules.ConditionSource STEEP_SINGLETON = SurfaceRules.steep();
        private static final SurfaceRules.ConditionSource HOLE_SINGLETON = SurfaceRules.hole();
        private static final SurfaceRules.ConditionSource ABOVE_PRELIM_SINGLETON = SurfaceRules.abovePreliminarySurface();
        private static final SurfaceRules.ConditionSource TEMPERATURE_SINGLETON = SurfaceRules.temperature();

        private final RandomState randomState;
        private final WorldGenerationContext wgCtx;

        CompilerState(RandomState randomState, WorldGenerationContext wgCtx) {
            this.randomState = randomState;
            this.wgCtx = wgCtx;
        }

        CompiledRule compileRule(SurfaceRules.RuleSource source) {
            if (source == null) {
                return null;
            }
            if (source == BANDLANDS_SINGLETON || source.getClass().getSimpleName().contains("Bandlands")) {
                return ctx -> ctx.owner.sampleClayBand(ctx.wx, ctx.wy, ctx.wz);
            }

            RecordComponent[] comps = source.getClass().getRecordComponents();
            if (comps == null || comps.length == 0) {
                return null;
            }

            // 1. BlockRuleSource: record(BlockState resultState, ...)
            for (RecordComponent rc : comps) {
                if (BlockState.class.isAssignableFrom(rc.getType())) {
                    BlockState state = (BlockState) readRecordField(source, rc);
                    String key = blockStateToKey(state);
                    if (key == null || key.isEmpty()) {
                        return null;
                    }
                    final String resolved = key;
                    return ctx -> resolved;
                }
            }

            // 2. SequenceRuleSource: record(List<RuleSource> sequence)
            if (comps.length == 1 && List.class.isAssignableFrom(comps[0].getType())) {
                Object raw = readRecordField(source, comps[0]);
                if (raw instanceof List<?> list) {
                    List<CompiledRule> compiled = new ArrayList<>(list.size());
                    for (Object elem : list) {
                        if (elem instanceof SurfaceRules.RuleSource child) {
                            CompiledRule cr = compileRule(child);
                            if (cr != null) {
                                compiled.add(cr);
                            }
                        }
                    }
                    if (compiled.isEmpty()) {
                        return null;
                    }
                    if (compiled.size() == 1) {
                        return compiled.get(0);
                    }
                    CompiledRule[] arr = compiled.toArray(CompiledRule[]::new);
                    return ctx -> {
                        for (int i = 0; i < arr.length; i++) {
                            String res = arr[i].tryApply(ctx);
                            if (res != null) {
                                return res;
                            }
                        }
                        return null;
                    };
                }
            }

            // 3. TestRuleSource: record(ConditionSource ifTrue, RuleSource thenRun)
            SurfaceRules.ConditionSource condSrc = null;
            SurfaceRules.RuleSource thenSrc = null;
            for (RecordComponent rc : comps) {
                if (SurfaceRules.ConditionSource.class.isAssignableFrom(rc.getType())) {
                    condSrc = (SurfaceRules.ConditionSource) readRecordField(source, rc);
                } else if (SurfaceRules.RuleSource.class.isAssignableFrom(rc.getType())) {
                    thenSrc = (SurfaceRules.RuleSource) readRecordField(source, rc);
                }
            }
            if (condSrc != null && thenSrc != null) {
                CompiledRule thenRule = compileRule(thenSrc);
                if (thenRule == null) {
                    return null;
                }
                CompiledCondition cond = compileCondition(condSrc);
                if (cond == null) {
                    return null;
                }
                return ctx -> cond.test(ctx) ? thenRule.tryApply(ctx) : null;
            }

            return null;
        }

        CompiledCondition compileCondition(SurfaceRules.ConditionSource cond) {
            if (cond == null) {
                return null;
            }
            if (cond == STEEP_SINGLETON) {
                return ctx -> ctx.steep;
            }
            if (cond == HOLE_SINGLETON) {
                return ctx -> ctx.surfaceDepth <= 0;
            }
            if (cond == ABOVE_PRELIM_SINGLETON) {
                return ctx -> ctx.wy >= ctx.minSurfaceLevel;
            }
            if (cond == TEMPERATURE_SINGLETON) {
                return ctx -> ctx.biomeObj != null
                        && ctx.biomeObj.coldEnoughToSnow(ctx.mutablePos.set(ctx.wx, ctx.wy, ctx.wz));
            }

            String simpleName = cond.getClass().getSimpleName();
            if (simpleName.contains("Steep")) {
                return ctx -> ctx.steep;
            }
            if (simpleName.contains("Hole")) {
                return ctx -> ctx.surfaceDepth <= 0;
            }
            if (simpleName.contains("AbovePreliminary")) {
                return ctx -> ctx.wy >= ctx.minSurfaceLevel;
            }
            if (simpleName.contains("Temperature")) {
                return ctx -> ctx.biomeObj != null
                        && ctx.biomeObj.coldEnoughToSnow(ctx.mutablePos.set(ctx.wx, ctx.wy, ctx.wz));
            }

            // Handle BiomeConditionSource (regular class, not a record in MC 1.21.1!)
            if (simpleName.contains("BiomeCondition")) {
                return compileBiomeCondition(cond);
            }

            RecordComponent[] comps = cond.getClass().getRecordComponents();
            if (comps == null || comps.length == 0) {
                return null;
            }

            // 1. NotConditionSource: record(ConditionSource target)
            if (comps.length == 1 && SurfaceRules.ConditionSource.class.isAssignableFrom(comps[0].getType())) {
                SurfaceRules.ConditionSource inner = (SurfaceRules.ConditionSource) readRecordField(cond, comps[0]);
                CompiledCondition innerCond = compileCondition(inner);
                return (innerCond != null) ? (ctx -> !innerCond.test(ctx)) : null;
            }

            // 2. StoneDepthCheck: record(int offset, boolean addSurfaceDepth, int secondaryDepthRange, CaveSurface surfaceType)
            boolean hasCaveSurface = false;
            for (RecordComponent rc : comps) {
                if (CaveSurface.class.isAssignableFrom(rc.getType())) {
                    hasCaveSurface = true;
                    break;
                }
            }
            if (hasCaveSurface) {
                int offset = 0;
                boolean addSurfaceDepth = false;
                int secondaryDepthRange = 0;
                CaveSurface surfaceType = CaveSurface.FLOOR;
                int intSeen = 0;
                for (RecordComponent rc : comps) {
                    Class<?> t = rc.getType();
                    if (t == int.class) {
                        int val = (int) readRecordField(cond, rc);
                        if (intSeen == 0) {
                            offset = val;
                        } else {
                            secondaryDepthRange = val;
                        }
                        intSeen++;
                    } else if (t == boolean.class) {
                        addSurfaceDepth = (boolean) readRecordField(cond, rc);
                    } else if (CaveSurface.class.isAssignableFrom(t)) {
                        surfaceType = (CaveSurface) readRecordField(cond, rc);
                    }
                }
                final int fOffset = offset;
                final boolean fAddSurf = addSurfaceDepth;
                final int fSecRange = secondaryDepthRange;
                final boolean isCeiling = (surfaceType == CaveSurface.CEILING);
                return ctx -> {
                    int stoneDepth = isCeiling ? ctx.stoneDepthBelow : ctx.stoneDepthAbove;
                    int depthAdd = fAddSurf ? ctx.surfaceDepth : 0;
                    int secAdd = (fSecRange == 0)
                            ? 0
                            : (int) Mth.map(ctx.surfaceSecondary(), -1.0, 1.0, 0.0, (double) fSecRange);
                    return stoneDepth <= 1 + fOffset + depthAdd + secAdd;
                };
            }

            // 3. NoiseThresholdConditionSource: record(ResourceKey<NormalNoise.NoiseParameters> noise, double min, double max)
            ResourceKey<?> noiseKey = null;
            double minThresh = 0.0;
            double maxThresh = 0.0;
            int doubleSeen = 0;
            for (RecordComponent rc : comps) {
                Class<?> t = rc.getType();
                if (ResourceKey.class.isAssignableFrom(t)) {
                    noiseKey = (ResourceKey<?>) readRecordField(cond, rc);
                } else if (t == double.class) {
                    double v = (double) readRecordField(cond, rc);
                    if (doubleSeen == 0) {
                        minThresh = v;
                    } else {
                        maxThresh = v;
                    }
                    doubleSeen++;
                }
            }
            if (noiseKey != null && doubleSeen == 2) {
                NormalNoise noise = resolveNoise(randomState, noiseKey);
                if (noise == null) {
                    return null;
                }
                final double fMin = minThresh;
                final double fMax = maxThresh;
                return ctx -> {
                    double v = noise.getValue(ctx.wx, 0.0, ctx.wz);
                    return v >= fMin && v <= fMax;
                };
            }

            // 4. VerticalGradientConditionSource: record(ResourceLocation randomName, VerticalAnchor trueAtAndBelow, VerticalAnchor falseAtAndAbove)
            ResourceLocation randName = null;
            VerticalAnchor anchorA = null;
            VerticalAnchor anchorB = null;
            for (RecordComponent rc : comps) {
                Class<?> t = rc.getType();
                if (ResourceLocation.class.isAssignableFrom(t)) {
                    randName = (ResourceLocation) readRecordField(cond, rc);
                } else if (VerticalAnchor.class.isAssignableFrom(t)) {
                    VerticalAnchor a = (VerticalAnchor) readRecordField(cond, rc);
                    if (anchorA == null) {
                        anchorA = a;
                    } else {
                        anchorB = a;
                    }
                }
            }
            if (randName != null && anchorA != null && anchorB != null) {
                final int yLo = anchorA.resolveY(wgCtx);
                final int yHi = anchorB.resolveY(wgCtx);
                final PositionalRandomFactory rng = randomState.getOrCreateRandomFactory(randName);
                // Derive a world+rule-specific 64-bit seed once at compile time to avoid allocating a RandomSource per voxel
                final long gradSeed = (rng != null)
                        ? rng.at(0, 0, 0).nextLong()
                        : ((long) randName.hashCode() * 0x9E3779B97F4A7C15L);
                final double invSpan = (yHi > yLo) ? (1.0 / (double) (yHi - yLo)) : 0.0;
                return ctx -> {
                    int y = ctx.wy;
                    if (y <= yLo) {
                        return true;
                    }
                    if (y >= yHi) {
                        return false;
                    }
                    double prob = (double) (yHi - y) * invSpan;
                    return gradientHashFloat(gradSeed, ctx.wx, y, ctx.wz) < prob;
                };
            }

            // 5. YConditionSource: record(VerticalAnchor anchor, int surfaceDepthMultiplier, boolean addStoneDepth)
            if (anchorA != null && anchorB == null) {
                int surfMult = 0;
                boolean addStoneDepth = false;
                for (RecordComponent rc : comps) {
                    if (rc.getType() == int.class) {
                        surfMult = (int) readRecordField(cond, rc);
                    } else if (rc.getType() == boolean.class) {
                        addStoneDepth = (boolean) readRecordField(cond, rc);
                    }
                }
                final int resolvedY = anchorA.resolveY(wgCtx);
                final int fSurfMult = surfMult;
                final boolean fAddStone = addStoneDepth;
                return ctx -> (ctx.wy + (fAddStone ? ctx.stoneDepthAbove : 0)) >= resolvedY + ctx.surfaceDepth * fSurfMult;
            }

            // 6. WaterConditionSource: record(int offset, int surfaceDepthMultiplier, boolean addStoneDepth)
            if (comps.length == 3 && comps[0].getType() == int.class && comps[1].getType() == int.class
                    && comps[2].getType() == boolean.class) {
                final int offset = (int) readRecordField(cond, comps[0]);
                final int surfMult = (int) readRecordField(cond, comps[1]);
                final boolean addStoneDepth = (boolean) readRecordField(cond, comps[2]);
                return ctx -> ctx.waterHeight == Integer.MIN_VALUE
                        || (ctx.wy + (addStoneDepth ? ctx.stoneDepthAbove : 0))
                                >= ctx.waterHeight + offset + ctx.surfaceDepth * surfMult;
            }

            return null;
        }

        private static CompiledCondition compileBiomeCondition(SurfaceRules.ConditionSource cond) {
            try {
                List<?> rawList = null;
                for (java.lang.reflect.Field f : cond.getClass().getDeclaredFields()) {
                    if (List.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        rawList = (List<?>) f.get(cond);
                        break;
                    }
                }
                if (rawList == null || rawList.isEmpty()) {
                    return ctx -> false;
                }
                Set<String> keys = new HashSet<>(rawList.size() * 2);
                for (Object item : rawList) {
                    if (item instanceof ResourceKey<?> rk) {
                        keys.add(rk.location().toString());
                    }
                }
                if (keys.isEmpty()) {
                    return ctx -> false;
                }
                if (keys.size() == 1) {
                    String single = keys.iterator().next();
                    return ctx -> single.equals(ctx.biomeKey);
                }
                return ctx -> keys.contains(ctx.biomeKey);
            } catch (Exception ex) {
                return null;
            }
        }

        @SuppressWarnings("unchecked")
        private static NormalNoise resolveNoise(RandomState randomState, ResourceKey<?> key) {
            if (key == null || !key.isFor(Registries.NOISE)) {
                return null;
            }
            return randomState.getOrCreateNoise((ResourceKey<NormalNoise.NoiseParameters>) key);
        }

        private static Object readRecordField(Object target, RecordComponent rc) {
            try {
                Method accessor = rc.getAccessor();
                accessor.setAccessible(true);
                return accessor.invoke(target);
            } catch (Exception ex) {
                throw new RuntimeException("Failed reading SurfaceRules record component " + rc.getName(), ex);
            }
        }
    }

    private static MethodHandle resolveSurfaceMethod(String name, Class<?>... params) {
        try {
            Method m = SurfaceSystem.class.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return MethodHandles.lookup().unreflect(m);
        } catch (Throwable t) {
            return null;
        }
    }

    private static double hashFrac(int x, int z) {
        int h = x * 0x27D4EB2D ^ z * 0x165667B1;
        h ^= (h >>> 15);
        h *= 0x85EBCA6B;
        return ((h >>> 8) & 0xFFFF) / 65536.0;
    }

    /**
     * Vanilla-authentic 64-entry Badlands terracotta strata LUT used as fallback when {@link SurfaceSystem#getBand}
     * cannot be invoked directly.
     */
    private static String[] buildFallbackClayBands() {
        String[] bands = new String[64];
        java.util.Arrays.fill(bands, "minecraft:terracotta");
        // Authentic multi-layer terracotta rhythm (orange, yellow, brown, red, white, light_gray stripes)
        int[] orange = {1, 2, 11, 12, 13, 24, 25, 36, 37, 48, 49, 50, 60, 61};
        int[] yellow = {6, 7, 19, 20, 32, 33, 44, 45, 56};
        int[] brown = {15, 16, 28, 29, 41, 42, 53, 54};
        int[] red = {9, 22, 35, 47, 58};
        int[] white = {4, 17, 30, 43, 55};
        int[] lightGray = {5, 18, 31, 44};
        for (int i : orange) bands[i] = "minecraft:orange_terracotta";
        for (int i : yellow) bands[i] = "minecraft:yellow_terracotta";
        for (int i : brown) bands[i] = "minecraft:brown_terracotta";
        for (int i : red) bands[i] = "minecraft:red_terracotta";
        for (int i : white) bands[i] = "minecraft:white_terracotta";
        for (int i : lightGray) bands[i] = "minecraft:light_gray_terracotta";
        return bands;
    }
}
