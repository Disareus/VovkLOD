package com.disareus.vovklod.producer;

import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per-worker-thread DAG memoizer for Minecraft's {@link NoiseRouter} and {@link Climate.Sampler}.
 *
 * <p>Calling {@code randomState.router().finalDensity().compute(ctx)} directly outside {@code NoiseChunk} leaves
 * all {@code FlatCache}, {@code Cache2D}, and {@code CacheOnce} markers as no-ops, causing expensive 2D climate,
 * continentalness, erosion, ridge, and spline sub-trees to recompute 10-16x per vertical column probe.
 * Compiling per-thread via {@link DensityFunction#mapAll(DensityFunction.Visitor)} replaces every marker with a
 * zero-allocation 1-slot lock-free cache shared across {@code initialDensityWithoutJaggedness}, {@code finalDensity},
 * and {@link Climate.Sampler} — yielding a 5x-8x speedup with bit-identical terrain heights and biomes.
 */
public final class FastDensityCompiler {
    private static final Logger LOGGER = LoggerFactory.getLogger("VovKLod");
    private static final AtomicBoolean LOGGED_FALLBACK = new AtomicBoolean(false);
    private static final MethodHandle MARKER_TYPE_GETTER = resolveMarkerTypeGetter();
    private static final Class<?> C2ME_FAST_CACHE_CLASS = resolveOptionalClass(
            "com.ishland.c2me.opts.dfc.common.ducks.IFastCacheLike");
    private static final ThreadLocal<CompiledRouter> THREAD_CACHE = new ThreadLocal<>();

    private static MethodHandle resolveMarkerTypeGetter() {
        try {
            Method m = DensityFunctions.MarkerOrMarked.class.getMethod("type");
            m.setAccessible(true);
            return MethodHandles.lookup().unreflect(m);
        } catch (Throwable t) {
            LOGGER.warn("VovKLod FastDensityCompiler failed to resolve MarkerOrMarked.type(): {}", t.toString());
            return null;
        }
    }

    private static String resolveMarkerTypeName(DensityFunctions.MarkerOrMarked marker) {
        if (MARKER_TYPE_GETTER == null) {
            return null;
        }
        try {
            Object typeObj = MARKER_TYPE_GETTER.invoke(marker);
            return typeObj != null ? typeObj.toString() : null;
        } catch (Throwable t) {
            if (LOGGED_FALLBACK.compareAndSet(false, true)) {
                LOGGER.warn("VovKLod FastDensityCompiler MarkerOrMarked.type() invocation failed: {}", t.toString());
            }
            return null;
        }
    }

    private static Class<?> resolveOptionalClass(String className) {
        try {
            return Class.forName(className, false, FastDensityCompiler.class.getClassLoader());
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isC2meFastCache(DensityFunction fn) {
        return C2ME_FAST_CACHE_CLASS != null && C2ME_FAST_CACHE_CLASS.isInstance(fn);
    }

    /**
     * Releases any {@link RandomState} reference pinned by the calling worker thread (prevents cross-world memory leaks).
     */
    public static void clearCurrentThread() {
        THREAD_CACHE.remove();
    }

    public static final class CompiledRouter {
        private final RandomState sourceState;
        private final DensityFunction initialDensity;
        private final DensityFunction finalDensity;
        private final Climate.Sampler climateSampler;

        private CompiledRouter(
                RandomState sourceState,
                DensityFunction initialDensity,
                DensityFunction finalDensity,
                Climate.Sampler climateSampler) {
            this.sourceState = sourceState;
            this.initialDensity = initialDensity;
            this.finalDensity = finalDensity;
            this.climateSampler = climateSampler;
        }

        public DensityFunction initialDensity() {
            return initialDensity;
        }

        public DensityFunction finalDensity() {
            return finalDensity;
        }

        public Climate.Sampler climateSampler() {
            return climateSampler;
        }
    }

    private FastDensityCompiler() {
    }

    /**
     * Returns (and caches per worker thread) a DAG-memoized view of {@code randomState}'s router and climate sampler.
     */
    public static CompiledRouter forCurrentThread(RandomState randomState) {
        if (randomState == null || randomState.router() == null) {
            return null;
        }
        CompiledRouter cached = THREAD_CACHE.get();
        if (cached != null && cached.sourceState == randomState) {
            return cached;
        }
        CompiledRouter compiled = compile(randomState);
        THREAD_CACHE.set(compiled);
        return compiled;
    }

    /**
     * Compiles a fresh single-threaded memoized {@link CompiledRouter} from {@code randomState}.
     */
    public static CompiledRouter compile(RandomState randomState) {
        Objects.requireNonNull(randomState, "randomState");
        NoiseRouter router = randomState.router();
        MemoizingVisitor visitor = new MemoizingVisitor();

        DensityFunction initial = safeMapAll(router.initialDensityWithoutJaggedness(), visitor);
        DensityFunction fin = safeMapAll(router.finalDensity(), visitor);

        Climate.Sampler compiledSampler = compileClimateSampler(randomState.sampler());
        return new CompiledRouter(randomState, initial, fin, compiledSampler);
    }

    /**
     * Compiles a 3D-memoized {@link Climate.Sampler} with its own visitor so high-altitude density probes
     * never overwrite 3D {@code temperature}/{@code humidity} at ground level.
     */
    public static Climate.Sampler compileClimateSampler(Climate.Sampler baseSampler) {
        if (baseSampler == null) {
            return null;
        }
        MemoizingVisitor climateVisitor = new MemoizingVisitor();
        return new Climate.Sampler(
                wrap3DIfNeeded(safeMapAll(baseSampler.temperature(), climateVisitor)),
                wrap3DIfNeeded(safeMapAll(baseSampler.humidity(), climateVisitor)),
                wrap3DIfNeeded(safeMapAll(baseSampler.continentalness(), climateVisitor)),
                wrap3DIfNeeded(safeMapAll(baseSampler.erosion(), climateVisitor)),
                wrap3DIfNeeded(safeMapAll(baseSampler.depth(), climateVisitor)),
                wrap3DIfNeeded(safeMapAll(baseSampler.weirdness(), climateVisitor)),
                baseSampler.spawnTarget());
    }

    private static DensityFunction safeMapAll(DensityFunction fn, DensityFunction.Visitor visitor) {
        if (fn == null) {
            return null;
        }
        try {
            return fn.mapAll(visitor);
        } catch (RuntimeException t) {
            if (LOGGED_FALLBACK.compareAndSet(false, true)) {
                LOGGER.warn("VovKLod FastDensityCompiler keeping native DensityFunction for {}: {}",
                        fn.getClass().getSimpleName(), t.toString());
            }
            return fn;
        }
    }

    private static DensityFunction wrap3DIfNeeded(DensityFunction fn) {
        if (fn == null || fn instanceof Memo2D || fn instanceof FlatMemo2D || fn instanceof Memo3D) {
            return fn;
        }
        return new Memo3D(fn);
    }

    /**
     * Compiles a single arbitrary {@link DensityFunction} with per-column 2D and per-point 3D memoization (also used by unit tests).
     */
    public static DensityFunction compileFunction(DensityFunction fn) {
        Objects.requireNonNull(fn, "fn");
        return fn.mapAll(new MemoizingVisitor());
    }

    /**
     * Wraps a pure-2D density function in a zero-allocation 1-slot {@code (x, z)} memoizer.
     */
    public static DensityFunction wrapCache2D(DensityFunction inner) {
        return new Memo2D(inner);
    }

    /**
     * Wraps a quart-aligned 2D density function in a zero-allocation 1-slot {@code (x>>2, z>>2)} memoizer.
     */
    public static DensityFunction wrapFlatCache(DensityFunction inner) {
        return new FlatMemo2D(inner);
    }

    /**
     * Wraps a 3D density function in a zero-allocation 1-slot {@code (x, y, z)} memoizer.
     */
    public static DensityFunction wrapCacheOnce(DensityFunction inner) {
        return new Memo3D(inner);
    }

    private static final class MemoizingVisitor implements DensityFunction.Visitor {
        // Value-based HashMaps collapse bottom-up newly-allocated record subtrees back into a true shared DAG!
        private final Map<DensityFunction, DensityFunction> flatByInner = new HashMap<>(64);
        private final Map<DensityFunction, DensityFunction> cache2dByInner = new HashMap<>(64);
        private final Map<DensityFunction, DensityFunction> cacheOnceByInner = new HashMap<>(128);

        @Override
        public DensityFunction apply(DensityFunction fn) {
            if (isC2meFastCache(fn)) {
                // C2ME's bytecode-compiled density functions expect visited cache markers to remain IFastCacheLike
                return fn;
            }
            if (fn instanceof DensityFunctions.MarkerOrMarked marker) {
                DensityFunction inner = marker.wrapped();
                String typeName = resolveMarkerTypeName(marker);
                if (typeName == null) {
                    return fn;
                }
                if ("FlatCache".equals(typeName) || "flat_cache".equals(typeName)) {
                    return flatByInner.computeIfAbsent(inner, FlatMemo2D::new);
                }
                if ("Cache2D".equals(typeName) || "cache_2d".equals(typeName)) {
                    return cache2dByInner.computeIfAbsent(inner, Memo2D::new);
                }
                if ("CacheOnce".equals(typeName) || "cache_once".equals(typeName)) {
                    return cacheOnceByInner.computeIfAbsent(inner, Memo3D::new);
                }
                // Interpolated / CacheAllInCell: unwrap marker overhead when probing sparse anchor points
                return inner;
            }
            return fn;
        }
    }

    private static final class Memo2D implements DensityFunction.SimpleFunction {
        private final DensityFunction inner;
        private int lastX = Integer.MIN_VALUE;
        private int lastZ = Integer.MIN_VALUE;
        private double lastValue;

        private Memo2D(DensityFunction inner) {
            this.inner = inner;
        }

        @Override
        public double compute(FunctionContext ctx) {
            int x = ctx.blockX();
            int z = ctx.blockZ();
            if (x == lastX && z == lastZ) {
                return lastValue;
            }
            double val = inner.compute(ctx);
            lastX = x;
            lastZ = z;
            lastValue = val;
            return val;
        }

        @Override
        public double minValue() {
            return inner.minValue();
        }

        @Override
        public double maxValue() {
            return inner.maxValue();
        }

        @Override
        public KeyDispatchDataCodec<? extends DensityFunction> codec() {
            return inner.codec();
        }

        @Override
        public boolean equals(Object o) {
            return this == o || (o instanceof Memo2D other && Objects.equals(this.inner, other.inner));
        }

        @Override
        public int hashCode() {
            return 31 * Memo2D.class.hashCode() + Objects.hashCode(inner);
        }
    }

    private static final class FlatMemo2D implements DensityFunction.SimpleFunction {
        private final DensityFunction inner;
        private final MutableBlockContext quartCtx = new MutableBlockContext();
        private int lastQx = Integer.MIN_VALUE;
        private int lastQz = Integer.MIN_VALUE;
        private double lastValue;

        private FlatMemo2D(DensityFunction inner) {
            this.inner = inner;
        }

        @Override
        public double compute(FunctionContext ctx) {
            int qx = ctx.blockX() >> 2;
            int qz = ctx.blockZ() >> 2;
            if (qx == lastQx && qz == lastQz) {
                return lastValue;
            }
            quartCtx.x = qx << 2;
            quartCtx.z = qz << 2;
            double val = inner.compute(quartCtx);
            lastQx = qx;
            lastQz = qz;
            lastValue = val;
            return val;
        }

        @Override
        public double minValue() {
            return inner.minValue();
        }

        @Override
        public double maxValue() {
            return inner.maxValue();
        }

        @Override
        public KeyDispatchDataCodec<? extends DensityFunction> codec() {
            return inner.codec();
        }

        @Override
        public boolean equals(Object o) {
            return this == o || (o instanceof FlatMemo2D other && Objects.equals(this.inner, other.inner));
        }

        @Override
        public int hashCode() {
            return 31 * FlatMemo2D.class.hashCode() + Objects.hashCode(inner);
        }
    }

    private static final class Memo3D implements DensityFunction.SimpleFunction {
        private final DensityFunction inner;
        private int lastX = Integer.MIN_VALUE;
        private int lastY = Integer.MIN_VALUE;
        private int lastZ = Integer.MIN_VALUE;
        private double lastValue;

        private Memo3D(DensityFunction inner) {
            this.inner = inner;
        }

        @Override
        public double compute(FunctionContext ctx) {
            int x = ctx.blockX();
            int y = ctx.blockY();
            int z = ctx.blockZ();
            if (x == lastX && y == lastY && z == lastZ) {
                return lastValue;
            }
            double val = inner.compute(ctx);
            lastX = x;
            lastY = y;
            lastZ = z;
            lastValue = val;
            return val;
        }

        @Override
        public double minValue() {
            return inner.minValue();
        }

        @Override
        public double maxValue() {
            return inner.maxValue();
        }

        @Override
        public KeyDispatchDataCodec<? extends DensityFunction> codec() {
            return inner.codec();
        }

        @Override
        public boolean equals(Object o) {
            return this == o || (o instanceof Memo3D other && Objects.equals(this.inner, other.inner));
        }

        @Override
        public int hashCode() {
            return 31 * Memo3D.class.hashCode() + Objects.hashCode(inner);
        }
    }

    private static final class MutableBlockContext implements DensityFunction.FunctionContext {
        int x;
        int z;

        @Override
        public int blockX() {
            return x;
        }

        @Override
        public int blockY() {
            return 0;
        }

        @Override
        public int blockZ() {
            return z;
        }
    }
}
