package com.disareus.vovklod.render.memory;

import com.disareus.vovklod.core.mesh.VoxelGreedyMesher;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * Mega-buffer GPU arena cache storing packed 16-byte {@code uvec4} quad descriptors (4 bytes/vertex — 3x smaller than
 * 12B vertices with ZERO index buffer!) for programmable quad pulling via GL 4.3+ SSBO or GL 3.3 {@code GL_TEXTURE_BUFFER}.
 * Each 24 MB arena holds {@code 1,572,864} quads ({@code 6.29M} vertices), tripling tiles per arena and cutting GPU
 * vertex-fetch bandwidth by {@code 4.5x}.
 */
public final class TileArenaCache implements AutoCloseable {
    public static final long DEFAULT_MAX_VRAM_BYTES = 1024L * 1024L * 1024L;
    public static final int ARENA_QUAD_CAPACITY = 1_572_864; // 24 MB buffer (1.5M quads * 16 B = 6.29M vertices!)
    public static final long ARENA_BYTE_SIZE =
            (long) ARENA_QUAD_CAPACITY * VoxelGreedyMesher.QUAD_STRIDE_BYTES;

    public static long packTileKey(int tileX, int tileZ) {
        return (((long) tileX) << 32) | (tileZ & 0xFFFFFFFFL);
    }

    /**
     * Backend abstraction for GPU arena allocation and copy-buffer uploads (OpenGL in production, mockable in unit tests).
     */
    public interface ArenaBackend {
        int createQuadBuffer(long byteSize);

        int createQuadTexBuffer(int quadBuffer);

        void copyQuads(int dstQuadBuffer, long dstByteOffset, ByteBuffer quadData, int byteCount);

        void deleteArena(int quadBuffer, int quadTexBuffer);

        int createEmptyVao();

        void deleteEmptyVao(int vaoId);

        default void beginUploadBatch() {
        }

        default void endUploadBatch() {
        }

        default void disposeStaging() {
        }
    }

    public static final class ArenaBucket {
        final int id;
        final int quadBuffer;
        final int quadTexBuffer;
        final BufferArenaAllocator quadAlloc;
        final List<TileArenaEntry> visiblePass = new ArrayList<>(512);
        final List<TileArenaEntry> cutoutPass = new ArrayList<>(256);
        final List<TileArenaEntry> waterPass = new ArrayList<>(256);

        private ArenaBucket(int id, int quadBuffer, int quadTexBuffer, int quadCapacity) {
            this.id = id;
            this.quadBuffer = quadBuffer;
            this.quadTexBuffer = quadTexBuffer;
            this.quadAlloc = new BufferArenaAllocator(quadCapacity);
        }

        public int quadBuffer() {
            return quadBuffer;
        }

        public int quadTexBuffer() {
            return quadTexBuffer;
        }

        public List<TileArenaEntry> visiblePass() {
            return visiblePass;
        }

        public List<TileArenaEntry> cutoutPass() {
            return cutoutPass;
        }

        public List<TileArenaEntry> waterPass() {
            return waterPass;
        }

        public boolean isEmpty() {
            return quadAlloc.isEmpty();
        }
    }

    public static final class TileArenaEntry {
        public final long tileKey;
        public final int tileX;
        public final int tileZ;
        public final ArenaBucket arena;
        public final int baseQuad;
        public final int quadCount;
        public final int opaqueQuadCount;
        public final int cutoutQuadCount;
        public final int indexCount;
        public final int opaqueIndexCount;
        public final int cutoutIndexCount;
        public final int stride;
        public final long byteSize;
        public final int minWorldY;
        public final int maxWorldY;
        public final int solidHorizonY;
        public final int[] opaqueDirQuads;
        public final int[] waterDirQuads;

        int listIndex;
        long lastSeenFrame;
        public float sortDistSq;
        public boolean mayBeMasked;

        TileArenaEntry(
                long tileKey,
                int tileX,
                int tileZ,
                ArenaBucket arena,
                int baseQuad,
                int quadCount,
                int opaqueQuadCount,
                int cutoutQuadCount,
                int indexCount,
                int opaqueIndexCount,
                int cutoutIndexCount,
                int stride,
                long byteSize,
                int minWorldY,
                int maxWorldY,
                int solidHorizonY,
                int[] opaqueDirQuads,
                int[] waterDirQuads,
                int listIndex,
                long lastSeenFrame) {
            this.tileKey = tileKey;
            this.tileX = tileX;
            this.tileZ = tileZ;
            this.arena = arena;
            this.baseQuad = baseQuad;
            this.quadCount = quadCount;
            this.opaqueQuadCount = opaqueQuadCount;
            this.cutoutQuadCount = cutoutQuadCount;
            this.indexCount = indexCount;
            this.opaqueIndexCount = opaqueIndexCount;
            this.cutoutIndexCount = cutoutIndexCount;
            this.stride = stride;
            this.byteSize = byteSize;
            this.minWorldY = minWorldY;
            this.maxWorldY = maxWorldY;
            this.solidHorizonY = solidHorizonY;
            this.opaqueDirQuads = opaqueDirQuads;
            this.waterDirQuads = waterDirQuads;
            this.listIndex = listIndex;
            this.lastSeenFrame = lastSeenFrame;
        }

        public long tileKey() {
            return tileKey;
        }

        public int tileX() {
            return tileX;
        }

        public int tileZ() {
            return tileZ;
        }

        public ArenaBucket arena() {
            return arena;
        }

        public int baseQuad() {
            return baseQuad;
        }

        public int quadCount() {
            return quadCount;
        }

        public int opaqueQuadCount() {
            return opaqueQuadCount;
        }

        public int indexCount() {
            return indexCount;
        }

        public int opaqueIndexCount() {
            return opaqueIndexCount;
        }

        public int cutoutIndexCount() {
            return cutoutIndexCount;
        }

        public int stride() {
            return stride;
        }

        public long byteSize() {
            return byteSize;
        }

        public int minWorldY() {
            return minWorldY;
        }

        public int maxWorldY() {
            return maxWorldY;
        }

        public int solidHorizonY() {
            return solidHorizonY;
        }
    }

    private static final Comparator<TileArenaEntry> OLDEST_FIRST =
            Comparator.comparingLong(e -> e.lastSeenFrame);

    private final long maxVramBytes;
    private final int arenaQuadCapacity;
    private final long arenaByteSize;
    private final ArenaBackend backend;
    private final List<ArenaBucket> arenas = new ArrayList<>(8);
    private final Long2ObjectOpenHashMap<TileArenaEntry> entryMap = new Long2ObjectOpenHashMap<>(1024);
    private final ArrayList<TileArenaEntry> entryList = new ArrayList<>(1024);
    private final ArrayList<TileArenaEntry> evictionScratch = new ArrayList<>(256);

    private BiConsumer<Integer, Integer> evictionListener;
    private int emptyVaoId;
    private int nextArenaId = 1;
    private long arenaAllocatedBytes;
    private long usedTileBytes;
    private long frameCounter = 1L;

    public TileArenaCache() {
        this(DEFAULT_MAX_VRAM_BYTES);
    }

    public TileArenaCache(long maxVramBytes) {
        this(maxVramBytes, ARENA_QUAD_CAPACITY, new OpenGlArenaBackend());
    }

    public TileArenaCache(long maxVramBytes, int arenaQuadCapacity, ArenaBackend backend) {
        if (arenaQuadCapacity <= 0) {
            throw new IllegalArgumentException("arenaQuadCapacity must be > 0");
        }
        long bytesPerArena = (long) arenaQuadCapacity * VoxelGreedyMesher.QUAD_STRIDE_BYTES;
        if (maxVramBytes < bytesPerArena) {
            throw new IllegalArgumentException("maxVramBytes must fit at least one arena");
        }
        this.maxVramBytes = maxVramBytes;
        this.arenaQuadCapacity = arenaQuadCapacity;
        this.arenaByteSize = bytesPerArena;
        this.backend = java.util.Objects.requireNonNull(backend, "backend");
    }

    public void beginUploadBatch() {
        backend.beginUploadBatch();
    }

    public void endUploadBatch() {
        backend.endUploadBatch();
    }

    public void setEvictionListener(BiConsumer<Integer, Integer> evictionListener) {
        this.evictionListener = evictionListener;
    }

    public int emptyVao() {
        if (emptyVaoId == 0) {
            emptyVaoId = backend.createEmptyVao();
        }
        return emptyVaoId;
    }

    public List<ArenaBucket> arenas() {
        return arenas;
    }

    /**
     * Dense array-backed list of all resident tiles for zero-allocation linear iteration during frustum culling.
     */
    public List<TileArenaEntry> entries() {
        return entryList;
    }

    public int tileCount() {
        return entryList.size();
    }

    public long vramAllocatedBytes() {
        return arenaAllocatedBytes;
    }

    public long usedTileBytes() {
        return usedTileBytes;
    }

    /**
     * Advances and returns the per-frame LRU timestamp for zero-allocation inline stamping during frustum culling.
     */
    public long advanceFrameStamp() {
        return ++frameCounter;
    }

    public static void markSeen(TileArenaEntry entry, long stamp) {
        entry.lastSeenFrame = stamp;
    }

    /**
     * Marks visible entries with the current frame stamp in O(V) with zero boxing, zero hash lookups, and zero allocations.
     */
    public void beginFrameEntries(List<TileArenaEntry> visibleEntries) {
        long stamp = ++frameCounter;
        if (visibleEntries != null) {
            for (int i = 0, n = visibleEntries.size(); i < n; i++) {
                visibleEntries.get(i).lastSeenFrame = stamp;
            }
        }
    }

    public TileArenaEntry uploadTile(
            int tileX,
            int tileZ,
            int stride,
            ByteBuffer quadData,
            ByteBuffer indexData,
            int indexCount,
            int opaqueIndexCount,
            int minWorldY,
            int maxWorldY,
            int[] opaqueDirQuads,
            int[] waterDirQuads) {
        return uploadTile(
                tileX, tileZ, stride, quadData, indexData, indexCount, opaqueIndexCount, 0,
                minWorldY, maxWorldY, Integer.MIN_VALUE, opaqueDirQuads, waterDirQuads);
    }

    public TileArenaEntry uploadTile(
            int tileX,
            int tileZ,
            int stride,
            ByteBuffer quadData,
            ByteBuffer indexData,
            int indexCount,
            int opaqueIndexCount,
            int minWorldY,
            int maxWorldY,
            int solidHorizonY,
            int[] opaqueDirQuads,
            int[] waterDirQuads) {
        return uploadTile(
                tileX, tileZ, stride, quadData, indexData, indexCount, opaqueIndexCount, 0,
                minWorldY, maxWorldY, solidHorizonY, opaqueDirQuads, waterDirQuads);
    }

    /**
     * Sub-allocates and uploads 16-byte {@code uvec4} quad descriptors into a shared GPU arena via orphaned
     * {@code GL_COPY_READ_BUFFER -> glCopyBufferSubData}. Zero index buffer upload and zero VAO attributes!
     */
    public TileArenaEntry uploadTile(
            int tileX,
            int tileZ,
            int stride,
            ByteBuffer quadData,
            ByteBuffer indexData,
            int indexCount,
            int opaqueIndexCount,
            int cutoutIndexCount,
            int minWorldY,
            int maxWorldY,
            int solidHorizonY,
            int[] opaqueDirQuads,
            int[] waterDirQuads) {
        int quadBytes = quadData.remaining();
        int quadCount = quadBytes / VoxelGreedyMesher.QUAD_STRIDE_BYTES;
        if (quadCount <= 0 || indexCount <= 0 || quadCount > arenaQuadCapacity) {
            return null;
        }
        int opaqueQuads = opaqueIndexCount / 6;
        int cutoutQuads = Math.max(0, cutoutIndexCount / 6);

        long tileKey = packTileKey(tileX, tileZ);
        TileArenaEntry existing = entryMap.get(tileKey);

        // Try allocating new slice BEFORE destroying existing tile so a full/fragmented VRAM cap never leaves a hole
        ArenaSlice slice = tryAllocateSlice(quadCount);
        if (slice == null && arenaAllocatedBytes + arenaByteSize <= maxVramBytes) {
            ArenaBucket created = createArenaOnRenderThread();
            int bq = created.quadAlloc.allocate(quadCount);
            if (bq >= 0) {
                slice = new ArenaSlice(created, bq);
            }
        }
        if (slice == null) {
            evictOffscreenFor(quadCount, tileKey);
            slice = tryAllocateSlice(quadCount);
            if (slice == null && arenaAllocatedBytes + arenaByteSize <= maxVramBytes) {
                ArenaBucket created = createArenaOnRenderThread();
                int bq = created.quadAlloc.allocate(quadCount);
                if (bq >= 0) {
                    slice = new ArenaSlice(created, bq);
                }
            }
        }
        boolean replacedExistingEarly = false;
        if (slice == null && existing != null && existing.quadCount >= quadCount) {
            // Guaranteed to fit back into existing's own freed slice without risking a hole
            removeEntryByKey(tileKey);
            freeEntrySlice(existing, false);
            replacedExistingEarly = true;
            int bq = existing.arena.quadAlloc.allocate(quadCount);
            if (bq >= 0) {
                slice = new ArenaSlice(existing.arena, bq);
            }
        }
        if (slice == null) {
            return null;
        }

        ArenaBucket bucket = slice.arena;
        backend.copyQuads(
                bucket.quadBuffer,
                (long) slice.baseQuad * VoxelGreedyMesher.QUAD_STRIDE_BYTES,
                quadData,
                quadBytes);

        // Now that the replacement slice is uploaded safely, retire the previous entry for this tileKey
        if (!replacedExistingEarly && existing != null) {
            TileArenaEntry old = removeEntryByKey(tileKey);
            if (old != null) {
                freeEntrySlice(old, true);
            }
        }

        int[] validOpaqueDirs = (opaqueDirQuads != null && opaqueDirQuads.length == VoxelGreedyMesher.DIR_BUCKET_COUNT)
                ? opaqueDirQuads : null;
        int[] validWaterDirs = (waterDirQuads != null && waterDirQuads.length == VoxelGreedyMesher.WATER_BUCKET_COUNT)
                ? waterDirQuads : null;
        int listIdx = entryList.size();
        TileArenaEntry entry = new TileArenaEntry(
                tileKey, tileX, tileZ, bucket,
                slice.baseQuad, quadCount, opaqueQuads, cutoutQuads,
                indexCount, opaqueIndexCount, cutoutIndexCount,
                stride, quadBytes, minWorldY, maxWorldY, solidHorizonY,
                validOpaqueDirs, validWaterDirs, listIdx, frameCounter);
        entryMap.put(tileKey, entry);
        entryList.add(entry);
        usedTileBytes += quadBytes;
        return entry;
    }

    private TileArenaEntry removeEntryByKey(long tileKey) {
        TileArenaEntry removed = entryMap.remove(tileKey);
        if (removed == null) {
            return null;
        }
        int idx = removed.listIndex;
        int lastIdx = entryList.size() - 1;
        if (idx != lastIdx) {
            TileArenaEntry last = entryList.get(lastIdx);
            entryList.set(idx, last);
            last.listIndex = idx;
        }
        entryList.remove(lastIdx);
        removed.listIndex = -1;
        return removed;
    }

    private ArenaSlice tryAllocateSlice(int quadCount) {
        for (int i = 0, n = arenas.size(); i < n; i++) {
            ArenaBucket arena = arenas.get(i);
            int bq = arena.quadAlloc.allocate(quadCount);
            if (bq >= 0) {
                return new ArenaSlice(arena, bq);
            }
        }
        return null;
    }

    private void evictOffscreenFor(int neededQuads, long skipKey) {
        evictionScratch.clear();
        long activeStamp = frameCounter;
        for (int i = 0, n = entryList.size(); i < n; i++) {
            TileArenaEntry e = entryList.get(i);
            if (e.tileKey != skipKey && e.lastSeenFrame < activeStamp) {
                evictionScratch.add(e);
            }
        }
        if (evictionScratch.isEmpty()) {
            return;
        }
        evictionScratch.sort(OLDEST_FIRST);

        int maxEvict = Math.min(64, evictionScratch.size());
        for (int i = 0; i < maxEvict; i++) {
            TileArenaEntry entry = evictionScratch.get(i);
            if (removeEntryByKey(entry.tileKey) == null) {
                continue;
            }
            ArenaBucket b = entry.arena;
            freeEntrySlice(entry, true);
            if (evictionListener != null) {
                evictionListener.accept(entry.tileX, entry.tileZ);
            }
            // Only stop evicting when a CONTIGUOUS span exists (or an empty arena freed VRAM budget for a new arena)
            if (arenaAllocatedBytes + arenaByteSize <= maxVramBytes || b.quadAlloc.hasContiguousSpan(neededQuads)) {
                break;
            }
        }
        evictionScratch.clear();
    }

    private void freeEntrySlice(TileArenaEntry entry, boolean reclaimEmptyArena) {
        ArenaBucket arena = entry.arena;
        arena.quadAlloc.free(entry.baseQuad, entry.quadCount);
        usedTileBytes = Math.max(0L, usedTileBytes - entry.byteSize);
        if (reclaimEmptyArena && arena.isEmpty() && arenas.size() > 1) {
            if (arenas.remove(arena)) {
                backend.deleteArena(arena.quadBuffer, arena.quadTexBuffer);
                arenaAllocatedBytes = Math.max(0L, arenaAllocatedBytes - arenaByteSize);
            }
        }
    }

    private ArenaBucket createArenaOnRenderThread() {
        int quadBuffer = backend.createQuadBuffer(arenaByteSize);
        int quadTexBuffer = backend.createQuadTexBuffer(quadBuffer);

        ArenaBucket bucket = new ArenaBucket(nextArenaId++, quadBuffer, quadTexBuffer, arenaQuadCapacity);
        arenas.add(bucket);
        arenaAllocatedBytes += arenaByteSize;
        return bucket;
    }

    public void clearAll() {
        entryMap.clear();
        entryList.clear();
        evictionScratch.clear();
        usedTileBytes = 0L;
        for (ArenaBucket arena : arenas) {
            backend.deleteArena(arena.quadBuffer, arena.quadTexBuffer);
        }
        arenas.clear();
        backend.disposeStaging();
        if (emptyVaoId != 0) {
            backend.deleteEmptyVao(emptyVaoId);
            emptyVaoId = 0;
        }
        arenaAllocatedBytes = 0L;
    }

    @Override
    public void close() {
        clearAll();
    }

    private record ArenaSlice(ArenaBucket arena, int baseQuad) {
    }

    /**
     * Production OpenGL backend with per-frame copy-buffer state batching (at most 1 {@code glGetInteger} pair per frame
     * instead of 2 per uploaded tile).
     */
    private static final class OpenGlArenaBackend implements ArenaBackend {
        private int copyStagingBufferId;
        private int batchDepth;
        private boolean batchStateCaptured;
        private int savedCopyRead;
        private int savedCopyWrite;

        @Override
        public int createQuadBuffer(long byteSize) {
            int prevBufBinding = GL11.glGetInteger(GL31.GL_TEXTURE_BUFFER);
            int quadBuffer = GL15.glGenBuffers();
            try {
                GL15.glBindBuffer(GL31.GL_TEXTURE_BUFFER, quadBuffer);
                GL15.glBufferData(GL31.GL_TEXTURE_BUFFER, byteSize, GL15.GL_STATIC_DRAW);
            } finally {
                GL15.glBindBuffer(GL31.GL_TEXTURE_BUFFER, prevBufBinding);
            }
            return quadBuffer;
        }

        @Override
        public int createQuadTexBuffer(int quadBuffer) {
            int prevTexBufBinding = GL11.glGetInteger(GL31.GL_TEXTURE_BINDING_BUFFER);
            int quadTexBuffer = GL11.glGenTextures();
            try {
                // Zero-cost GL_RGBA32UI texture-buffer view over the exact same quadBuffer for GL 3.3 fallback!
                GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, quadTexBuffer);
                GL31.glTexBuffer(GL31.GL_TEXTURE_BUFFER, GL30.GL_RGBA32UI, quadBuffer);
            } finally {
                GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, prevTexBufBinding);
            }
            return quadTexBuffer;
        }

        @Override
        public void beginUploadBatch() {
            batchDepth++;
        }

        @Override
        public void endUploadBatch() {
            if (batchDepth > 0) {
                batchDepth--;
                if (batchDepth == 0 && batchStateCaptured) {
                    batchStateCaptured = false;
                    GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, savedCopyRead);
                    GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, savedCopyWrite);
                }
            }
        }

        @Override
        public void copyQuads(int dstQuadBuffer, long dstByteOffset, ByteBuffer quadData, int byteCount) {
            if (copyStagingBufferId == 0) {
                copyStagingBufferId = GL15.glGenBuffers();
            }
            if (batchDepth > 0) {
                if (!batchStateCaptured) {
                    savedCopyRead = GL11.glGetInteger(GL31.GL_COPY_READ_BUFFER);
                    savedCopyWrite = GL11.glGetInteger(GL31.GL_COPY_WRITE_BUFFER);
                    batchStateCaptured = true;
                }
                GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, copyStagingBufferId);
                GL15.glBufferData(GL31.GL_COPY_READ_BUFFER, quadData, GL15.GL_STREAM_DRAW);
                GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, dstQuadBuffer);
                GL31.glCopyBufferSubData(
                        GL31.GL_COPY_READ_BUFFER,
                        GL31.GL_COPY_WRITE_BUFFER,
                        0L,
                        dstByteOffset,
                        byteCount);
                return;
            }
            int prevCopyRead = GL11.glGetInteger(GL31.GL_COPY_READ_BUFFER);
            int prevCopyWrite = GL11.glGetInteger(GL31.GL_COPY_WRITE_BUFFER);
            try {
                GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, copyStagingBufferId);
                GL15.glBufferData(GL31.GL_COPY_READ_BUFFER, quadData, GL15.GL_STREAM_DRAW);
                GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, dstQuadBuffer);
                GL31.glCopyBufferSubData(
                        GL31.GL_COPY_READ_BUFFER,
                        GL31.GL_COPY_WRITE_BUFFER,
                        0L,
                        dstByteOffset,
                        byteCount);
            } finally {
                GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, prevCopyRead);
                GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, prevCopyWrite);
            }
        }

        @Override
        public void deleteArena(int quadBuffer, int quadTexBuffer) {
            GL11.glDeleteTextures(quadTexBuffer);
            GL15.glDeleteBuffers(quadBuffer);
        }

        @Override
        public int createEmptyVao() {
            return GL30.glGenVertexArrays();
        }

        @Override
        public void deleteEmptyVao(int vaoId) {
            GL30.glDeleteVertexArrays(vaoId);
        }

        @Override
        public void disposeStaging() {
            if (copyStagingBufferId != 0) {
                GL15.glDeleteBuffers(copyStagingBufferId);
                copyStagingBufferId = 0;
            }
            batchDepth = 0;
            batchStateCaptured = false;
        }
    }
}
