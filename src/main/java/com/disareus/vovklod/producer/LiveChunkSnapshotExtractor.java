package com.disareus.vovklod.producer;

import com.disareus.vovklod.core.model.CanonicalPalette;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.core.model.VoxelSection;
import it.unimi.dsi.fastutil.longs.LongArrays;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.lighting.LevelLightEngine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Demand-driven client-thread chunk snapshot extractor building 3D {@link VoxelChunkSnapshot}s on worker threads.
 */
public final class LiveChunkSnapshotExtractor {
    public static final long DEFAULT_TICK_BUDGET_NANOS = 4_000_000L; // 4.0 ms/tick for fast Elytra flights
    private static final int MAX_CAPTURED_CHUNKS = 16384;
    // Shared immutable zero DataLayer distinguishing pitch-black sections (light=0) from missing light engine (null)
    private static final DataLayer ZERO_LAYER = new DataLayer(0);
    private static final ConcurrentHashMap<BlockState, CachedBlockInfo> GLOBAL_BLOCK_CACHE = new ConcurrentHashMap<>(1024);
    private static final ThreadLocal<ExtractScratch> EXTRACT_SCRATCH = ThreadLocal.withInitial(ExtractScratch::new);

    private record CachedBlockInfo(
            BlockCategory category,
            String blockKey,
            int lightEmission,
            boolean surfaceHint,
            boolean canopyHint) {
    }

    private static CachedBlockInfo lookupBlockInfo(BlockState state) {
        CachedBlockInfo info = GLOBAL_BLOCK_CACHE.get(state);
        if (info != null) {
            return info;
        }
        BlockCategory cat = classifyBlock(state);
        if (cat == BlockCategory.IGNORED_NON_SOLID) {
            int emission = state.getLightEmission(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            info = new CachedBlockInfo(cat, "", emission, false, false);
        } else {
            String key = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
            int emission = state.getLightEmission(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            boolean isFlora = (cat == BlockCategory.OPAQUE_FLORA);
            info = new CachedBlockInfo(
                    cat, key, emission, isFlora || isSurfaceOrFoliageBlock(key), isFlora || isCanopyBlock(key));
        }
        if (GLOBAL_BLOCK_CACHE.size() < 32768) {
            GLOBAL_BLOCK_CACHE.putIfAbsent(state, info);
        }
        return info;
    }

    public static void clearThreadScratch() {
        EXTRACT_SCRATCH.remove();
    }

    public enum BlockCategory {
        OPAQUE_WATER,
        OPAQUE_TERRAIN,
        OPAQUE_FLORA,
        IGNORED_NON_SOLID
    }

    /**
     * Lightweight abstraction over one 16x16x16 section copy so extraction logic runs both in-game and in unit tests.
     */
    public interface SectionSource {
        int sectionY();

        String blockKey(int lx, int ly, int lz);

        BlockCategory classify(int lx, int ly, int lz);

        String biomeKeyQuart(int qx, int qy, int qz);

        /**
         * Returns sky light {@code 0..15} directly above {@code (lx, ly, lz)}, or {@code -1} if unavailable.
         */
        default int topSkyLight(int lx, int ly, int lz) {
            return -1;
        }

        /**
         * Returns sky light {@code 0..15} directly inside an air/non-solid block at {@code (lx, ly, lz)}, or {@code -1} if unavailable.
         */
        default int airSkyLight(int lx, int ly, int lz) {
            return -1;
        }

        /**
         * Returns effective block light {@code 0..15} at/above {@code (lx, ly, lz)} including self-emission.
         */
        default int topBlockLight(int lx, int ly, int lz) {
            return 0;
        }
    }

    private final ExecutorService workerPool;
    private final Consumer<VoxelChunkSnapshot> onSnapshotReady;
    private final LongSupplier nanoClock;
    private final LongOpenHashSet pendingUncaptured = new LongOpenHashSet();
    private final LongLinkedOpenHashSet capturedChunks = new LongLinkedOpenHashSet(4096);
    private final AtomicLong burstUnloadDrops = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public LiveChunkSnapshotExtractor(ExecutorService workerPool, Consumer<VoxelChunkSnapshot> onSnapshotReady) {
        this(workerPool, onSnapshotReady, System::nanoTime);
    }

    public LiveChunkSnapshotExtractor(
            ExecutorService workerPool,
            Consumer<VoxelChunkSnapshot> onSnapshotReady,
            LongSupplier nanoClock) {
        this.workerPool = Objects.requireNonNull(workerPool, "workerPool");
        this.onSnapshotReady = Objects.requireNonNull(onSnapshotReady, "onSnapshotReady");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    public synchronized void onChunkLoaded(int cx, int cz) {
        if (closed.get()) {
            return;
        }
        long key = ChunkPos.asLong(cx, cz);
        if (!capturedChunks.contains(key)) {
            pendingUncaptured.add(key);
        }
    }

    public synchronized void markNeedsRecapture(int cx, int cz) {
        if (closed.get()) {
            return;
        }
        long key = ChunkPos.asLong(cx, cz);
        capturedChunks.remove(key);
        pendingUncaptured.add(key);
    }

    public synchronized void onChunkUnloaded(int cx, int cz) {
        long key = ChunkPos.asLong(cx, cz);
        if (pendingUncaptured.remove(key)) {
            burstUnloadDrops.incrementAndGet();
        }
    }

    /**
     * Copies an uncaptured chunk asynchronously right before it unloads from {@code ClientLevel} so fast Elytra /
     * Creative flights never drop visited villages, structures, or terrain before {@link #drainOnClientTick} reaches them.
     */
    public void captureIfPendingBeforeUnloadAsync(ClientLevel level, LevelChunk chunk) {
        if (closed.get() || level == null || chunk == null) {
            return;
        }
        ChunkPos pos = chunk.getPos();
        int cx = pos.x;
        int cz = pos.z;
        long key = ChunkPos.asLong(cx, cz);
        synchronized (this) {
            if (!pendingUncaptured.remove(key)) {
                return;
            }
            capturedChunks.addAndMoveToLast(key);
            if (capturedChunks.size() > MAX_CAPTURED_CHUNKS) {
                capturedChunks.removeFirstLong();
            }
        }
        submitChunkCopy(level, cx, cz, chunk);
    }

    public synchronized void resetTracking() {
        pendingUncaptured.clear();
        capturedChunks.clear();
    }

    public void close() {
        closed.set(true);
        synchronized (this) {
            pendingUncaptured.clear();
        }
    }

    public long burstUnloadDrops() {
        return burstUnloadDrops.get();
    }

    public synchronized int pendingCount() {
        return pendingUncaptured.size();
    }

    /**
     * Drains farthest-first pending chunks within {@code budgetNanos} on the client thread.
     */
    public int drainOnClientTick(ClientLevel level, int camChunkX, int camChunkZ, long budgetNanos) {
        if (closed.get() || level == null) {
            return 0;
        }
        long startNs = nanoClock.getAsLong();
        long[] ordered = drainOrderedSnapshot(camChunkX, camChunkZ);
        if (ordered.length == 0) {
            return 0;
        }

        int processed = 0;
        for (int i = 0; i < ordered.length; i++) {
            if (i > 0 && (nanoClock.getAsLong() - startNs) >= budgetNanos) {
                requeueRemaining(ordered, i);
                break;
            }
            long key = ordered[i];
            int cx = ChunkPos.getX(key);
            int cz = ChunkPos.getZ(key);
            LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null) {
                burstUnloadDrops.incrementAndGet();
                continue;
            }
            submitChunkCopy(level, cx, cz, chunk);
            synchronized (this) {
                capturedChunks.addAndMoveToLast(key);
                if (capturedChunks.size() > MAX_CAPTURED_CHUNKS) {
                    capturedChunks.removeFirstLong();
                }
            }
            processed++;
        }
        return processed;
    }

    /**
     * Synchronously captures a single live chunk on the calling thread (used on dirty chunk unload &amp; session shutdown
     * so player edits inside the debounce window are guaranteed persisted before {@code ClientLevel} unloads).
     */
    public void captureChunkNowSync(ClientLevel level, LevelChunk chunk) {
        if (closed.get() || level == null || chunk == null) {
            return;
        }
        ChunkPos pos = chunk.getPos();
        int cx = pos.x;
        int cz = pos.z;
        long key = ChunkPos.asLong(cx, cz);
        synchronized (this) {
            pendingUncaptured.remove(key);
        }
        List<SectionCopy> copies = copyClientSections(level, cx, cz, chunk);
        boolean hasSkyLight = level.dimensionType().hasSkyLight();
        boolean sealCaves = hasSkyLight && !level.dimensionType().hasCeiling();
        VoxelChunkSnapshot snapshot = extractSnapshot(
                cx, cz, chunk.getMinSection(), chunk.getSections().length, copies, sealCaves, hasSkyLight);
        if (!closed.get()) {
            onSnapshotReady.accept(snapshot);
        }
        synchronized (this) {
            capturedChunks.addAndMoveToLast(key);
            if (capturedChunks.size() > MAX_CAPTURED_CHUNKS) {
                capturedChunks.removeFirstLong();
            }
        }
    }

    /**
     * Synchronously captures all pending chunks on the calling thread prior to {@code ClientLevel} teardown.
     */
    public int drainPendingSync(ClientLevel level) {
        if (closed.get() || level == null) {
            return 0;
        }
        long[] keys;
        synchronized (this) {
            if (pendingUncaptured.isEmpty()) {
                return 0;
            }
            keys = pendingUncaptured.toLongArray();
            pendingUncaptured.clear();
        }
        int processed = 0;
        for (long key : keys) {
            int cx = ChunkPos.getX(key);
            int cz = ChunkPos.getZ(key);
            LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
            if (chunk != null) {
                captureChunkNowSync(level, chunk);
                processed++;
            }
        }
        return processed;
    }

    synchronized long[] drainOrderedSnapshot(int camChunkX, int camChunkZ) {
        if (pendingUncaptured.isEmpty()) {
            return new long[0];
        }
        long[] coords = pendingUncaptured.toLongArray();
        pendingUncaptured.clear();
        sortFarthestFirst(coords, camChunkX, camChunkZ);
        return coords;
    }

    synchronized void requeueRemaining(long[] coords, int startIdx) {
        for (int i = startIdx; i < coords.length; i++) {
            pendingUncaptured.add(coords[i]);
        }
    }

    static void sortFarthestFirst(long[] coords, int camChunkX, int camChunkZ) {
        if (coords.length <= 1) {
            return;
        }
        LongArrays.quickSort(coords, (a, b) -> {
            int da = chebyshev(ChunkPos.getX(a), ChunkPos.getZ(a), camChunkX, camChunkZ);
            int db = chebyshev(ChunkPos.getX(b), ChunkPos.getZ(b), camChunkX, camChunkZ);
            return Integer.compare(db, da);
        });
    }

    /**
     * Copies non-empty sections from a server-generated {@link ChunkAccess} ({@code ProtoChunk} or {@code LevelChunk})
     * on the calling server thread and builds a {@link VoxelChunkSnapshot} asynchronously on {@code workerPool}.
     */
    public void extractFromServerChunkAsync(ChunkAccess chunk, Consumer<VoxelChunkSnapshot> callback) {
        extractFromServerChunkAsync(chunk, true, true, callback);
    }

    public void extractFromServerChunkAsync(
            ChunkAccess chunk, boolean sealCaves, boolean hasSkyLight, Consumer<VoxelChunkSnapshot> callback) {
        if (closed.get() || chunk == null || callback == null) {
            return;
        }
        ChunkPos pos = chunk.getPos();
        int cx = pos.x;
        int cz = pos.z;
        LevelChunkSection[] chunkSections = chunk.getSections();
        int minSectionY = chunk.getMinSection();
        int sectionCount = chunkSections.length;
        List<SectionCopy> nonEmptyCopies = new ArrayList<>();
        SectionLookupCache lookupCache = new SectionLookupCache();

        for (int i = 0; i < sectionCount; i++) {
            LevelChunkSection section = chunkSections[i];
            if (section != null && !section.hasOnlyAir()) {
                int secY = minSectionY + i;
                nonEmptyCopies.add(new SectionCopy(
                        secY,
                        section.getStates().copy(),
                        section.getBiomes().recreate(),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        lookupCache));
            }
        }

        try {
            workerPool.execute(() -> {
                if (closed.get()) {
                    return;
                }
                VoxelChunkSnapshot snapshot = extractSnapshot(
                        cx, cz, minSectionY, sectionCount, nonEmptyCopies, sealCaves, hasSkyLight);
                if (!closed.get()) {
                    callback.accept(snapshot);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Worker pool shutting down
        }
    }

    private static List<SectionCopy> copyClientSections(ClientLevel level, int cx, int cz, LevelChunk chunk) {
        LevelChunkSection[] chunkSections = chunk.getSections();
        int minSectionY = chunk.getMinSection();
        int sectionCount = chunkSections.length;
        LevelLightEngine lightEngine = level.getLightEngine();
        List<SectionCopy> nonEmptyCopies = new ArrayList<>();
        SectionLookupCache lookupCache = new SectionLookupCache();

        // Deduplicate DataLayer copies across adjacent sections (cuts 3x redundant 2KB copies + SectionPos allocs to 1x!)
        DataLayer[] skyCache = lightEngine != null ? new DataLayer[sectionCount + 2] : null;
        boolean[] skyFetched = lightEngine != null ? new boolean[sectionCount + 2] : null;
        DataLayer[] blockCache = lightEngine != null ? new DataLayer[sectionCount + 2] : null;
        boolean[] blockFetched = lightEngine != null ? new boolean[sectionCount + 2] : null;

        for (int i = 0; i < sectionCount; i++) {
            LevelChunkSection section = chunkSections[i];
            if (section != null && !section.hasOnlyAir()) {
                int secY = minSectionY + i;
                DataLayer skyLayer = getCachedDataLayer(lightEngine, LightLayer.SKY, cx, secY, cz, i + 1, skyCache, skyFetched);
                DataLayer skyLayerAbove = getCachedDataLayer(lightEngine, LightLayer.SKY, cx, secY + 1, cz, i + 2, skyCache, skyFetched);
                DataLayer skyLayerBelow = getCachedDataLayer(lightEngine, LightLayer.SKY, cx, secY - 1, cz, i, skyCache, skyFetched);
                DataLayer blockLayer = getCachedDataLayer(lightEngine, LightLayer.BLOCK, cx, secY, cz, i + 1, blockCache, blockFetched);
                DataLayer blockLayerAbove = getCachedDataLayer(lightEngine, LightLayer.BLOCK, cx, secY + 1, cz, i + 2, blockCache, blockFetched);
                DataLayer blockLayerBelow = getCachedDataLayer(lightEngine, LightLayer.BLOCK, cx, secY - 1, cz, i, blockCache, blockFetched);
                nonEmptyCopies.add(new SectionCopy(
                        secY,
                        section.getStates().copy(),
                        section.getBiomes().recreate(),
                        skyLayer,
                        skyLayerAbove,
                        skyLayerBelow,
                        blockLayer,
                        blockLayerAbove,
                        blockLayerBelow,
                        lookupCache));
            }
        }
        return nonEmptyCopies;
    }

    private void submitChunkCopy(ClientLevel level, int cx, int cz, LevelChunk chunk) {
        int minSectionY = chunk.getMinSection();
        int sectionCount = chunk.getSections().length;
        boolean hasSkyLight = level.dimensionType().hasSkyLight();
        boolean sealCaves = hasSkyLight && !level.dimensionType().hasCeiling();
        List<SectionCopy> nonEmptyCopies = copyClientSections(level, cx, cz, chunk);

        try {
            workerPool.execute(() -> {
                if (closed.get()) {
                    return;
                }
                VoxelChunkSnapshot snapshot = extractSnapshot(
                        cx, cz, minSectionY, sectionCount, nonEmptyCopies, sealCaves, hasSkyLight);
                if (!closed.get()) {
                    onSnapshotReady.accept(snapshot);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Worker pool shutting down
        }
    }

    private static DataLayer getCachedDataLayer(
            LevelLightEngine lightEngine,
            LightLayer layer,
            int cx,
            int secY,
            int cz,
            int cacheIdx,
            DataLayer[] cache,
            boolean[] fetched) {
        if (lightEngine == null) {
            return null;
        }
        if (!fetched[cacheIdx]) {
            fetched[cacheIdx] = true;
            cache[cacheIdx] = copyDataLayer(lightEngine, layer, cx, secY, cz);
        }
        return cache[cacheIdx];
    }

    private static DataLayer copyDataLayer(
            LevelLightEngine lightEngine, LightLayer layer, int cx, int secY, int cz) {
        if (lightEngine == null) {
            return null;
        }
        DataLayer dl = lightEngine.getLayerListener(layer).getDataLayerData(SectionPos.of(cx, secY, cz));
        // Empty/null DataLayer on a live light engine means uniformly light level 0 (pitch-black cave), NOT "no light engine"!
        return (dl != null && !dl.isEmpty()) ? dl.copy() : ZERO_LAYER;
    }

    /**
     * Strict precedence block classification: (1) Water fluid -> OPAQUE_WATER, (2) Full solid blocks, leaves, lava,
     * snow, slabs/stairs, and substantial terrain/structure blocks -> OPAQUE_TERRAIN, (3) Flowers, grass, ferns, crops,
     * bushes, petals, saplings -> OPAQUE_FLORA (light-transmitting low-profile foliage), (4) Tiny non-full props -> IGNORED_NON_SOLID.
     */
    public static BlockCategory classifyBlock(BlockState state) {
        if (state.isAir()) {
            return BlockCategory.IGNORED_NON_SOLID;
        }
        if (state.getFluidState().is(FluidTags.WATER)) {
            return BlockCategory.OPAQUE_WATER;
        }
        if (state.getFluidState().is(FluidTags.LAVA)
                || state.is(Blocks.SNOW)
                || state.is(Blocks.POWDER_SNOW)
                || state.is(Blocks.ICE)
                || state.is(Blocks.PACKED_ICE)
                || state.is(Blocks.BLUE_ICE)
                || state.is(Blocks.FROSTED_ICE)
                || state.is(Blocks.GLASS)
                || state.is(Blocks.TINTED_GLASS)
                || state.is(BlockTags.LEAVES)
                || state.is(BlockTags.SLABS)
                || state.is(BlockTags.STAIRS)
                || state.is(BlockTags.WALLS)
                || state.is(BlockTags.FENCES)
                || state.is(BlockTags.FENCE_GATES)
                || state.is(BlockTags.DOORS)
                || state.is(BlockTags.TRAPDOORS)
                || state.is(BlockTags.CAMPFIRES)
                || state.is(Blocks.DIRT_PATH)
                || state.is(Blocks.FARMLAND)
                || state.is(Blocks.SOUL_SAND)
                || state.is(Blocks.MUD)
                || state.is(Blocks.CACTUS)
                || state.is(Blocks.HONEY_BLOCK)
                || state.is(Blocks.AZALEA)
                || state.is(Blocks.FLOWERING_AZALEA)
                || state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
            return BlockCategory.OPAQUE_TERRAIN;
        }
        if (state.is(BlockTags.FLOWERS)
                || state.is(BlockTags.SMALL_FLOWERS)
                || state.is(BlockTags.TALL_FLOWERS)
                || state.is(BlockTags.CROPS)
                || state.is(BlockTags.SAPLINGS)
                || state.is(Blocks.SHORT_GRASS)
                || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.FERN)
                || state.is(Blocks.LARGE_FERN)
                || state.is(Blocks.DEAD_BUSH)
                || state.is(Blocks.PINK_PETALS)
                || state.is(Blocks.SWEET_BERRY_BUSH)
                || state.is(Blocks.SUGAR_CANE)
                || state.is(Blocks.BAMBOO)
                || state.is(Blocks.LILY_PAD)
                || state.is(Blocks.MOSS_CARPET)
                || state.is(Blocks.RED_MUSHROOM)
                || state.is(Blocks.BROWN_MUSHROOM)
                || state.getBlock() instanceof BushBlock) {
            return BlockCategory.OPAQUE_FLORA;
        }
        return BlockCategory.IGNORED_NON_SOLID;
    }

    public static VoxelChunkSnapshot extractSnapshot(int chunkX, int chunkZ, List<? extends SectionSource> sections) {
        if (sections == null || sections.isEmpty()) {
            return VoxelChunkSnapshot.empty(chunkX, chunkZ, -4, 24);
        }
        int minSec = Integer.MAX_VALUE;
        int maxSec = Integer.MIN_VALUE;
        for (SectionSource src : sections) {
            if (src.sectionY() < minSec) {
                minSec = src.sectionY();
            }
            if (src.sectionY() > maxSec) {
                maxSec = src.sectionY();
            }
        }
        return extractSnapshot(chunkX, chunkZ, minSec, (maxSec - minSec) + 1, sections);
    }

    public static VoxelChunkSnapshot extractSnapshot(
            int chunkX,
            int chunkZ,
            int minSectionY,
            int sectionCount,
            List<? extends SectionSource> sections) {
        return extractSnapshot(chunkX, chunkZ, minSectionY, sectionCount, sections, true, true);
    }

    public static VoxelChunkSnapshot extractSnapshot(
            int chunkX,
            int chunkZ,
            int minSectionY,
            int sectionCount,
            List<? extends SectionSource> sections,
            boolean sealCaves,
            boolean hasSkyLight) {
        CanonicalPalette blockPalette = CanonicalPalette.forBlocks("minecraft:air");
        CanonicalPalette biomePalette = CanonicalPalette.forBiomes("minecraft:plains");
        if (sections == null || sections.isEmpty()) {
            return VoxelChunkSnapshot.empty(chunkX, chunkZ, minSectionY, sectionCount);
        }

        Map<Integer, SectionSource> bySecY = new HashMap<>(sections.size() * 2);
        for (SectionSource src : sections) {
            bySecY.put(src.sectionY(), src);
        }

        ExtractScratch scratch = EXTRACT_SCRATCH.get();
        boolean[] surfaceHints = scratch.surfaceHints;
        boolean[] canopyHints = scratch.canopyHints;
        Object2IntOpenHashMap<String> localBlockIds = scratch.localBlockIds;
        Object2IntOpenHashMap<String> localBiomeIds = scratch.localBiomeIds;
        int[] sectionVoxels = scratch.sectionVoxels;
        int[] quartBiomeIds = scratch.quartBiomeIds;
        boolean[] skyOpen = scratch.skyOpen;
        int[] solidGroundTopY = scratch.solidGroundTopY;

        localBlockIds.clear();
        localBiomeIds.clear();
        Arrays.fill(skyOpen, true);
        Arrays.fill(solidGroundTopY, Integer.MIN_VALUE);

        VoxelSection[] finalSections = new VoxelSection[sectionCount];
        Arrays.fill(finalSections, VoxelSection.EMPTY);

        int stoneSealId = blockPalette.getOrRegister("minecraft:stone");
        int deepslateSealId = blockPalette.getOrRegister("minecraft:deepslate");
        localBlockIds.put("minecraft:stone", stoneSealId);
        localBlockIds.put("minecraft:deepslate", deepslateSealId);
        surfaceHints[stoneSealId] = false;
        canopyHints[stoneSealId] = false;
        surfaceHints[deepslateSealId] = false;
        canopyHints[deepslateSealId] = false;

        // Traverse top-to-bottom across sections so SKY_EXPOSED and cave-sealing propagate accurately per (lx, lz) column
        for (int si = sectionCount - 1; si >= 0; si--) {
            int secY = minSectionY + si;
            int secBaseWorldY = secY << 4;
            SectionSource src = bySecY.get(secY);
            if (src == null) {
                // Seal completely hollow deep cave sections underneath already-established solid terrain directly as uniform (0 B!)
                if (sealCaves && secBaseWorldY + 15 < 48 && allColumnsSealedAbove(solidGroundTopY, secBaseWorldY + 27)) {
                    int sealBlk = (secBaseWorldY + 15 < 0) ? deepslateSealId : stoneSealId;
                    finalSections[si] = VoxelSection.ofUniform(VoxelSection.pack(sealBlk, 0, 4, 0, false, false, false));
                }
                continue;
            }
            SectionSource aboveSec = bySecY.get(secY + 1);
            SectionSource belowSec = bySecY.get(secY - 1);

            // Pre-resolve the 64 (4x4x4) biome quart IDs once per section instead of 4096 lookups/section!
            for (int qy = 0; qy < 4; qy++) {
                int qyBase = qy << 4;
                for (int qz = 0; qz < 4; qz++) {
                    int qzBase = qyBase | (qz << 2);
                    for (int qx = 0; qx < 4; qx++) {
                        String biomeKey = src.biomeKeyQuart(qx, qy, qz);
                        int bioId = localBiomeIds.getInt(biomeKey);
                        if (bioId < 0) {
                            bioId = biomePalette.getOrRegister(biomeKey);
                            localBiomeIds.put(biomeKey, bioId);
                        }
                        quartBiomeIds[qzBase | qx] = bioId;
                    }
                }
            }

            boolean anyNonAir = false;
            SectionCopy directCopy = (src instanceof SectionCopy sc) ? sc : null;
            PalettedContainer<BlockState> directStates = directCopy != null ? directCopy.states() : null;

            // Sequential stride-1 loop order: ly (15..0) -> lz (0..15) -> lx (0..15) matches VoxelSection & DataLayer layout!
            for (int ly = 15; ly >= 0; ly--) {
                int worldY = secBaseWorldY + ly;
                int yOff = ly << 8;
                int qyBase = (ly >> 2) << 4;
                for (int lz = 0; lz < 16; lz++) {
                    int colRow = lz << 4;
                    int yzOff = yOff | colRow;
                    int qyzBase = qyBase | ((lz >> 2) << 2);
                    for (int lx = 0; lx < 16; lx++) {
                        int colIdx = colRow | lx;
                        BlockCategory cat;
                        String blockKey;
                        int selfEmission;
                        boolean isSurfaceHint;
                        boolean isCanopyHint;

                        if (directStates != null) {
                            // Single PalettedContainer.get() per voxel (replaces 3-9x redundant bit-unpacking!)
                            CachedBlockInfo info = lookupBlockInfo(directStates.get(lx, ly, lz));
                            cat = info.category();
                            if (cat == BlockCategory.IGNORED_NON_SOLID) {
                                int colGroundTop = solidGroundTopY[colIdx];
                                if (sealCaves && colGroundTop != Integer.MIN_VALUE
                                        && shouldSealCaveAir(src, lx, ly, lz, worldY, colGroundTop)) {
                                    int sealBlk = (worldY < 0) ? deepslateSealId : stoneSealId;
                                    sectionVoxels[yzOff | lx] = VoxelSection.pack(
                                            sealBlk, 0, 4, 0, false, false, false);
                                    anyNonAir = true;
                                }
                                continue;
                            }
                            blockKey = info.blockKey();
                            selfEmission = info.lightEmission();
                            isSurfaceHint = info.surfaceHint();
                            isCanopyHint = info.canopyHint();
                        } else {
                            cat = src.classify(lx, ly, lz);
                            if (cat == BlockCategory.IGNORED_NON_SOLID) {
                                int colGroundTop = solidGroundTopY[colIdx];
                                if (sealCaves && colGroundTop != Integer.MIN_VALUE
                                        && shouldSealCaveAir(src, lx, ly, lz, worldY, colGroundTop)) {
                                    int sealBlk = (worldY < 0) ? deepslateSealId : stoneSealId;
                                    sectionVoxels[yzOff | lx] = VoxelSection.pack(
                                            sealBlk, 0, 4, 0, false, false, false);
                                    anyNonAir = true;
                                }
                                continue;
                            }
                            blockKey = src.blockKey(lx, ly, lz);
                            selfEmission = -1;
                            isSurfaceHint = false;
                            isCanopyHint = false;
                        }

                        int blkId = localBlockIds.getInt(blockKey);
                        if (blkId < 0) {
                            blkId = blockPalette.getOrRegister(blockKey);
                            localBlockIds.put(blockKey, blkId);
                            if (blkId > 0 && blkId <= VoxelSection.BLOCK_ID_MASK) {
                                surfaceHints[blkId] = directStates != null ? isSurfaceHint : isSurfaceOrFoliageBlock(blockKey);
                                canopyHints[blkId] = directStates != null ? isCanopyHint : isCanopyBlock(blockKey);
                            }
                        }
                        if (blkId <= 0 || blkId > VoxelSection.BLOCK_ID_MASK) {
                            continue;
                        }

                        int bioId = quartBiomeIds[qyzBase | (lx >> 2)];
                        boolean isWater = (cat == BlockCategory.OPAQUE_WATER);
                        boolean isFlora = (cat == BlockCategory.OPAQUE_FLORA);
                        boolean skyExposed = skyOpen[colIdx];
                        if (!isWater && !isFlora) {
                            skyOpen[colIdx] = false;
                            if (solidGroundTopY[colIdx] == Integer.MIN_VALUE && !canopyHints[blkId]) {
                                solidGroundTopY[colIdx] = worldY;
                            }
                        }

                        int skyLight;
                        if (!hasSkyLight) {
                            // Nether & End lack sky light channels: use uniform ambient sky channel so caverns & End islands stay readable
                            skyLight = 12;
                        } else {
                            int rawSky = src.topSkyLight(lx, ly, lz);
                            if (rawSky >= 0) {
                                skyLight = rawSky;
                            } else if (skyExposed) {
                                skyLight = 15;
                            } else if (isFlora || hasAdjacentNonSolid(src, aboveSec, belowSec, lx, ly, lz)) {
                                skyLight = 13;
                            } else {
                                skyLight = 4;
                            }
                        }
                        int blockLight = (directCopy != null)
                                ? directCopy.topBlockLightWithEmission(lx, ly, lz, selfEmission)
                                : src.topBlockLight(lx, ly, lz);

                        sectionVoxels[yzOff | lx] = VoxelSection.pack(
                                blkId, bioId, skyLight, blockLight, isWater, skyExposed, isFlora || surfaceHints[blkId]);
                        anyNonAir = true;
                    }
                }
            }

            if (anyNonAir) {
                finalSections[si] = VoxelSection.of(sectionVoxels);
                Arrays.fill(sectionVoxels, 0);
            }
        }

        return new VoxelChunkSnapshot(
                chunkX, chunkZ, minSectionY, sectionCount, blockPalette, biomePalette, finalSections);
    }

    private static boolean isLightTransmitting(BlockCategory cat) {
        return cat == BlockCategory.IGNORED_NON_SOLID || cat == BlockCategory.OPAQUE_FLORA;
    }

    private static boolean hasAdjacentNonSolid(
            SectionSource src, SectionSource aboveSec, SectionSource belowSec, int lx, int ly, int lz) {
        if (ly < 15) {
            if (isLightTransmitting(src.classify(lx, ly + 1, lz))) {
                return true;
            }
        } else if (aboveSec == null || isLightTransmitting(aboveSec.classify(lx, 0, lz))) {
            return true;
        }
        if (ly > 0) {
            if (isLightTransmitting(src.classify(lx, ly - 1, lz))) {
                return true;
            }
        } else if (belowSec == null || isLightTransmitting(belowSec.classify(lx, 15, lz))) {
            return true;
        }
        return (lx > 0 && isLightTransmitting(src.classify(lx - 1, ly, lz)))
                || (lx < 15 && isLightTransmitting(src.classify(lx + 1, ly, lz)))
                || (lz > 0 && isLightTransmitting(src.classify(lx, ly, lz - 1)))
                || (lz < 15 && isLightTransmitting(src.classify(lx, ly, lz + 1)));
    }

    private static boolean shouldSealCaveAir(
            SectionSource src, int lx, int ly, int lz, int worldY, int groundTopY) {
        int airSky = src.airSkyLight(lx, ly, lz);
        if (airSky >= 0) {
            return airSky == 0 && worldY <= groundTopY - 6;
        }
        // Server ProtoChunks without light engine: seal only deep underground caves below y=54 (preserving sky islands)
        return worldY < 54 && worldY <= groundTopY - 12;
    }

    private static boolean allColumnsSealedAbove(int[] solidGroundTopY, int minGroundY) {
        for (int topY : solidGroundTopY) {
            if (topY == Integer.MIN_VALUE || topY < minGroundY) {
                return false;
            }
        }
        return true;
    }

    private static boolean isCanopyBlock(String key) {
        return key.contains("leaves") || key.contains("log") || key.contains("wood") || key.contains("vine");
    }

    private static boolean isSurfaceOrFoliageBlock(String key) {
        return key.contains("leaves")
                || key.contains("snow")
                || key.contains("grass")
                || key.contains("moss")
                || key.contains("ice")
                || key.contains("log")
                || key.contains("wood")
                || key.contains("planks")
                || key.contains("azalea")
                || key.contains("cactus")
                || key.contains("path")
                || key.contains("farmland");
    }

    private static int chebyshev(int x1, int z1, int x2, int z2) {
        return Math.max(Math.abs(x1 - x2), Math.abs(z1 - z2));
    }

    private static final class SectionLookupCache {
        final IdentityHashMap<BlockState, BlockCategory> categoryByState = new IdentityHashMap<>(32);
        final IdentityHashMap<BlockState, String> keyByState = new IdentityHashMap<>(32);
        final IdentityHashMap<Biome, String> keyByBiome = new IdentityHashMap<>(8);

        BlockCategory classify(BlockState state) {
            BlockCategory cached = categoryByState.get(state);
            if (cached == null) {
                cached = classifyBlock(state);
                categoryByState.put(state, cached);
            }
            return cached;
        }

        String blockKey(BlockState state) {
            String cached = keyByState.get(state);
            if (cached == null) {
                cached = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                keyByState.put(state, cached);
            }
            return cached;
        }

        String biomeKey(Holder<Biome> holder) {
            Biome biome = holder.value();
            String cached = keyByBiome.get(biome);
            if (cached == null) {
                cached = holder.unwrapKey().map(k -> k.location().toString()).orElse("minecraft:plains");
                keyByBiome.put(biome, cached);
            }
            return cached;
        }
    }

    private record SectionCopy(
            int sectionY,
            PalettedContainer<BlockState> states,
            PalettedContainerRO<Holder<Biome>> biomes,
            DataLayer skyLayer,
            DataLayer skyLayerAbove,
            DataLayer skyLayerBelow,
            DataLayer blockLayer,
            DataLayer blockLayerAbove,
            DataLayer blockLayerBelow,
            SectionLookupCache cache) implements SectionSource {

        @Override
        public String blockKey(int lx, int ly, int lz) {
            return cache.blockKey(states.get(lx, ly, lz));
        }

        @Override
        public BlockCategory classify(int lx, int ly, int lz) {
            return cache.classify(states.get(lx, ly, lz));
        }

        @Override
        public String biomeKeyQuart(int qx, int qy, int qz) {
            return cache.biomeKey(biomes.get(qx, qy, qz));
        }

        @Override
        public int airSkyLight(int lx, int ly, int lz) {
            if (skyLayer == null) {
                return -1;
            }
            return skyLayer == ZERO_LAYER ? 0 : skyLayer.get(lx, ly, lz);
        }

        @Override
        public int topSkyLight(int lx, int ly, int lz) {
            int maxSky = -1;
            if (skyLayer == ZERO_LAYER) {
                maxSky = 0;
            } else if (skyLayer != null) {
                if (ly < 15) {
                    maxSky = Math.max(maxSky, skyLayer.get(lx, ly + 1, lz));
                }
                if (ly > 0) {
                    maxSky = Math.max(maxSky, skyLayer.get(lx, ly - 1, lz));
                }
                if (lx > 0) {
                    maxSky = Math.max(maxSky, skyLayer.get(lx - 1, ly, lz));
                }
                if (lx < 15) {
                    maxSky = Math.max(maxSky, skyLayer.get(lx + 1, ly, lz));
                }
                if (lz > 0) {
                    maxSky = Math.max(maxSky, skyLayer.get(lx, ly, lz - 1));
                }
                if (lz < 15) {
                    maxSky = Math.max(maxSky, skyLayer.get(lx, ly, lz + 1));
                }
            }
            if (ly == 15 && skyLayerAbove != null) {
                maxSky = Math.max(maxSky, skyLayerAbove == ZERO_LAYER ? 0 : skyLayerAbove.get(lx, 0, lz));
            }
            if (ly == 0 && skyLayerBelow != null) {
                maxSky = Math.max(maxSky, skyLayerBelow == ZERO_LAYER ? 0 : skyLayerBelow.get(lx, 15, lz));
            }
            return maxSky;
        }

        int topBlockLightWithEmission(int lx, int ly, int lz, int selfEmission) {
            int maxBlock = selfEmission;
            if (blockLayer != null && blockLayer != ZERO_LAYER) {
                if (ly < 15) {
                    maxBlock = Math.max(maxBlock, blockLayer.get(lx, ly + 1, lz));
                }
                if (ly > 0) {
                    maxBlock = Math.max(maxBlock, blockLayer.get(lx, ly - 1, lz));
                }
                if (lx > 0) {
                    maxBlock = Math.max(maxBlock, blockLayer.get(lx - 1, ly, lz));
                }
                if (lx < 15) {
                    maxBlock = Math.max(maxBlock, blockLayer.get(lx + 1, ly, lz));
                }
                if (lz > 0) {
                    maxBlock = Math.max(maxBlock, blockLayer.get(lx, ly, lz - 1));
                }
                if (lz < 15) {
                    maxBlock = Math.max(maxBlock, blockLayer.get(lx, ly, lz + 1));
                }
            }
            if (ly == 15 && blockLayerAbove != null && blockLayerAbove != ZERO_LAYER) {
                maxBlock = Math.max(maxBlock, blockLayerAbove.get(lx, 0, lz));
            }
            if (ly == 0 && blockLayerBelow != null && blockLayerBelow != ZERO_LAYER) {
                maxBlock = Math.max(maxBlock, blockLayerBelow.get(lx, 15, lz));
            }
            return maxBlock;
        }

        @Override
        public int topBlockLight(int lx, int ly, int lz) {
            return topBlockLightWithEmission(lx, ly, lz, lookupBlockInfo(states.get(lx, ly, lz)).lightEmission());
        }
    }

    private static final class ExtractScratch {
        final boolean[] surfaceHints = new boolean[4096];
        final boolean[] canopyHints = new boolean[4096];
        final Object2IntOpenHashMap<String> localBlockIds = new Object2IntOpenHashMap<>(64);
        final Object2IntOpenHashMap<String> localBiomeIds = new Object2IntOpenHashMap<>(16);
        final int[] sectionVoxels = new int[VoxelSection.VOLUME];
        final int[] quartBiomeIds = new int[64];
        final boolean[] skyOpen = new boolean[256];
        final int[] solidGroundTopY = new int[256];

        ExtractScratch() {
            localBlockIds.defaultReturnValue(-1);
            localBiomeIds.defaultReturnValue(-1);
        }
    }
}
