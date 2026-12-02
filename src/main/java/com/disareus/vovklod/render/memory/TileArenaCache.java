package com.disareus.vovklod.render.memory;

import com.disareus.vovklod.core.mesh.VoxelGreedyMesher;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * Mega-buffer GPU arena cache sub-allocating tile vertex geometry into large shared {@code VAO/VBO} arenas backed by
 * ONE single static shared Quad IBO across all arenas. Eliminates per-arena 12 MB IBOs, cuts GPU tile uploads in half,
 * keeps the index buffer hot in GPU L2 cache, and avoids per-frame boxing allocations.
 */
public final class TileArenaCache implements AutoCloseable {
    public static final long DEFAULT_MAX_VRAM_BYTES = 1024L * 1024L * 1024L;
    public static final int ARENA_VERTEX_CAPACITY = 2 * 1024 * 1024; // 24 MB VBO (2M * 12 B)
    public static final long ARENA_BYTE_SIZE =
            (long) ARENA_VERTEX_CAPACITY * VoxelGreedyMesher.VERTEX_STRIDE_BYTES;
    private static final int INITIAL_SHARED_QUAD_CAPACITY = 65_536; // 1.5 MB shared IBO (covers up to 4 MB vertices/tile)

    public static final class ArenaBucket {
        final int id;
        final int vao;
        final int vbo;
        final BufferArenaAllocator vertexAlloc;
        final List<TileArenaEntry> visiblePass = new ArrayList<>(512);
        final List<TileArenaEntry> waterPass = new ArrayList<>(256);

        private ArenaBucket(int id, int vao, int vbo) {
            this.id = id;
            this.vao = vao;
            this.vbo = vbo;
            this.vertexAlloc = new BufferArenaAllocator(ARENA_VERTEX_CAPACITY);
        }

        public int vao() {
            return vao;
        }

        public List<TileArenaEntry> visiblePass() {
            return visiblePass;
        }

        public List<TileArenaEntry> waterPass() {
            return waterPass;
        }

        public boolean isEmpty() {
            return vertexAlloc.isEmpty();
        }
    }

    public static final class TileArenaEntry {
        public final long tileKey;
        public final int tileX;
        public final int tileZ;
        public final ArenaBucket arena;
        public final int baseVertex;
        public final int vertexCount;
        public final int opaqueVertexCount;
        public final int indexCount;
        public final int opaqueIndexCount;
        public final int stride;
        public final long byteSize;
        public final int minWorldY;
        public final int maxWorldY;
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
                int baseVertex,
                int vertexCount,
                int opaqueVertexCount,
                int indexCount,
                int opaqueIndexCount,
                int stride,
                long byteSize,
                int minWorldY,
                int maxWorldY,
                int[] opaqueDirQuads,
                int[] waterDirQuads,
                int listIndex,
                long lastSeenFrame) {
            this.tileKey = tileKey;
            this.tileX = tileX;
            this.tileZ = tileZ;
            this.arena = arena;
            this.baseVertex = baseVertex;
            this.vertexCount = vertexCount;
            this.opaqueVertexCount = opaqueVertexCount;
            this.indexCount = indexCount;
            this.opaqueIndexCount = opaqueIndexCount;
            this.stride = stride;
            this.byteSize = byteSize;
            this.minWorldY = minWorldY;
            this.maxWorldY = maxWorldY;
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

        public int baseVertex() {
            return baseVertex;
        }

        public int vertexCount() {
            return vertexCount;
        }

        public int opaqueVertexCount() {
            return opaqueVertexCount;
        }

        public int firstIndex() {
            return 0;
        }

        public int indexCount() {
            return indexCount;
        }

        public int opaqueIndexCount() {
            return opaqueIndexCount;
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
    }

    private static final Comparator<TileArenaEntry> OLDEST_FIRST =
            Comparator.comparingLong(e -> e.lastSeenFrame);

    private final long maxVramBytes;
    private final List<ArenaBucket> arenas = new ArrayList<>(8);
    private final Long2ObjectOpenHashMap<TileArenaEntry> entryMap = new Long2ObjectOpenHashMap<>(1024);
    private final ArrayList<TileArenaEntry> entryList = new ArrayList<>(1024);
    private final ArrayList<TileArenaEntry> evictionScratch = new ArrayList<>(256);

    private BiConsumer<Integer, Integer> evictionListener;
    private int copyStagingBufferId;
    private int sharedQuadIboId;
    private int sharedQuadCapacity;
    private int nextArenaId = 1;
    private long arenaAllocatedBytes;
    private long usedTileBytes;
    private long frameCounter = 1L;

    public TileArenaCache() {
        this(DEFAULT_MAX_VRAM_BYTES);
    }

    public TileArenaCache(long maxVramBytes) {
        if (maxVramBytes < ARENA_BYTE_SIZE) {
            throw new IllegalArgumentException("maxVramBytes must fit at least one arena");
        }
        this.maxVramBytes = maxVramBytes;
    }

    public void setEvictionListener(BiConsumer<Integer, Integer> evictionListener) {
        this.evictionListener = evictionListener;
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
        return arenaAllocatedBytes + ((long) sharedQuadCapacity * 6L * Integer.BYTES);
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
            ByteBuffer vertexData,
            ByteBuffer indexData,
            int indexCount,
            int opaqueIndexCount) {
        return uploadTile(tileX, tileZ, stride, vertexData, indexData, indexCount, opaqueIndexCount, -64, 320);
    }

    public TileArenaEntry uploadTile(
            int tileX,
            int tileZ,
            int stride,
            ByteBuffer vertexData,
            ByteBuffer indexData,
            int indexCount,
            int opaqueIndexCount,
            int minWorldY,
            int maxWorldY) {
        return uploadTile(
                tileX, tileZ, stride, vertexData, indexData, indexCount, opaqueIndexCount,
                minWorldY, maxWorldY, null, null);
    }

    /**
     * Sub-allocates and uploads tile vertex data into a shared GPU arena via orphaned {@code GL_COPY_READ_BUFFER -> glCopyBufferSubData}.
     * Uses the shared static Quad IBO so zero per-tile index upload is needed!
     */
    public TileArenaEntry uploadTile(
            int tileX,
            int tileZ,
            int stride,
            ByteBuffer vertexData,
            ByteBuffer indexData,
            int indexCount,
            int opaqueIndexCount,
            int minWorldY,
            int maxWorldY,
            int[] opaqueDirQuads,
            int[] waterDirQuads) {
        int vertexBytes = vertexData.remaining();
        int vertexCount = vertexBytes / VoxelGreedyMesher.VERTEX_STRIDE_BYTES;
        if (vertexCount <= 0 || indexCount <= 0 || vertexCount > ARENA_VERTEX_CAPACITY) {
            return null;
        }
        int opaqueQuads = opaqueIndexCount / 6;
        int waterQuads = (indexCount - opaqueIndexCount) / 6;
        int maxPassQuads = Math.max(opaqueQuads, waterQuads);
        ensureSharedQuadIbo(maxPassQuads);

        long tileKey = TileVramCache.packTileKey(tileX, tileZ);

        // Free previous slice for this exact tile first so replacing a tile reuses its space cleanly
        TileArenaEntry existing = removeEntryByKey(tileKey);
        if (existing != null) {
            freeEntrySlice(existing);
        }

        ArenaSlice slice = tryAllocateSlice(vertexCount);
        if (slice == null) {
            // Try creating a new arena if under VRAM cap
            if (arenaAllocatedBytes + ARENA_BYTE_SIZE <= maxVramBytes) {
                ArenaBucket created = createArenaOnRenderThread();
                int bv = created.vertexAlloc.allocate(vertexCount);
                if (bv >= 0) {
                    slice = new ArenaSlice(created, bv);
                }
            }
        }
        if (slice == null) {
            // Evict off-screen LRU tiles until space opens in any existing arena
            evictOffscreenFor(vertexCount, tileKey);
            slice = tryAllocateSlice(vertexCount);
        }
        if (slice == null) {
            return null;
        }

        ArenaBucket bucket = slice.arena;
        // Single orphaned GL_COPY_READ_BUFFER -> glCopyBufferSubData upload (zero IBO upload!)
        if (copyStagingBufferId == 0) {
            copyStagingBufferId = GL15.glGenBuffers();
        }
        GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, copyStagingBufferId);
        GL15.glBufferData(GL31.GL_COPY_READ_BUFFER, vertexData, GL15.GL_STREAM_DRAW);
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, bucket.vbo);
        GL31.glCopyBufferSubData(
                GL31.GL_COPY_READ_BUFFER,
                GL31.GL_COPY_WRITE_BUFFER,
                0L,
                (long) slice.baseVertex * VoxelGreedyMesher.VERTEX_STRIDE_BYTES,
                vertexBytes);

        GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, 0);
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, 0);

        int opaqueVertexCount = opaqueQuads * 4;
        int[] validOpaqueDirs = (opaqueDirQuads != null && opaqueDirQuads.length == VoxelGreedyMesher.DIR_BUCKET_COUNT)
                ? opaqueDirQuads : null;
        int[] validWaterDirs = (waterDirQuads != null && waterDirQuads.length == VoxelGreedyMesher.WATER_BUCKET_COUNT)
                ? waterDirQuads : null;
        int listIdx = entryList.size();
        TileArenaEntry entry = new TileArenaEntry(
                tileKey, tileX, tileZ, bucket,
                slice.baseVertex, vertexCount, opaqueVertexCount,
                indexCount, opaqueIndexCount,
                stride, vertexBytes, minWorldY, maxWorldY, validOpaqueDirs, validWaterDirs, listIdx, frameCounter);
        entryMap.put(tileKey, entry);
        entryList.add(entry);
        usedTileBytes += vertexBytes;
        return entry;
    }

    private void ensureSharedQuadIbo(int neededQuads) {
        if (sharedQuadIboId != 0 && neededQuads <= sharedQuadCapacity) {
            return;
        }
        int newQuadCap = Math.max(INITIAL_SHARED_QUAD_CAPACITY, Integer.highestOneBit(Math.max(1, neededQuads)) << 1);
        int indexCount = newQuadCap * 6;
        int byteCount = indexCount * Integer.BYTES;

        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        GL30.glBindVertexArray(0);
        if (sharedQuadIboId == 0) {
            sharedQuadIboId = GL15.glGenBuffers();
        }
        ByteBuffer buf = MemoryUtil.memAlloc(byteCount).order(ByteOrder.nativeOrder());
        try {
            long ptr = MemoryUtil.memAddress(buf);
            for (int q = 0; q < newQuadCap; q++) {
                int base = q << 2;
                MemoryUtil.memPutInt(ptr, base);
                MemoryUtil.memPutInt(ptr + 4L, base + 1);
                MemoryUtil.memPutInt(ptr + 8L, base + 2);
                MemoryUtil.memPutInt(ptr + 12L, base);
                MemoryUtil.memPutInt(ptr + 16L, base + 2);
                MemoryUtil.memPutInt(ptr + 20L, base + 3);
                ptr += 24L;
            }
            buf.position(0).limit(byteCount);
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, sharedQuadIboId);
            GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, buf, GL15.GL_STATIC_DRAW);
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
            sharedQuadCapacity = newQuadCap;
        } finally {
            MemoryUtil.memFree(buf);
            GL30.glBindVertexArray(prevVao);
        }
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

    private ArenaSlice tryAllocateSlice(int vertexCount) {
        for (int i = 0, n = arenas.size(); i < n; i++) {
            ArenaBucket arena = arenas.get(i);
            int bv = arena.vertexAlloc.allocate(vertexCount);
            if (bv >= 0) {
                return new ArenaSlice(arena, bv);
            }
        }
        return null;
    }

    private void evictOffscreenFor(int neededVertices, long skipKey) {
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
            freeEntrySlice(entry);
            if (evictionListener != null) {
                evictionListener.accept(entry.tileX, entry.tileZ);
            }
            ArenaBucket b = entry.arena;
            if (b.vertexAlloc.capacity() - b.vertexAlloc.used() >= neededVertices) {
                break;
            }
        }
        evictionScratch.clear();
    }

    private void freeEntrySlice(TileArenaEntry entry) {
        entry.arena.vertexAlloc.free(entry.baseVertex, entry.vertexCount);
        usedTileBytes = Math.max(0L, usedTileBytes - entry.byteSize);
    }

    private ArenaBucket createArenaOnRenderThread() {
        ensureSharedQuadIbo(INITIAL_SHARED_QUAD_CAPACITY);
        int vao = GL30.glGenVertexArrays();
        int vbo = GL15.glGenBuffers();

        GL30.glBindVertexArray(vao);

        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferData(
                GL15.GL_ARRAY_BUFFER,
                (long) ARENA_VERTEX_CAPACITY * VoxelGreedyMesher.VERTEX_STRIDE_BYTES,
                GL15.GL_STATIC_DRAW);

        // 12-byte packed vertex layout (25% less VRAM & GPU vertex fetch bandwidth than 16-byte layout):
        //   loc 0 (offset 0, 4B): uint a_PosAttr  (x[0..6] | z[7..13] | shiftedY[14..23] | lcx[24..25] | lcz[26..27] | normal[28..30] | grassSide[31])
        //   loc 1 (offset 4, 4B): ubyte4 norm a_ColorAo (R, G, B, AO)
        //   loc 2 (offset 8, 4B): uint a_Flags    (texLayer[0..10] | secIdx[11..15] | extra5[16..20] | sky[21..24] | block[25..28] | isWater[29] | grassSide[30])
        GL30.glVertexAttribIPointer(0, 1, GL11.GL_UNSIGNED_INT, VoxelGreedyMesher.VERTEX_STRIDE_BYTES, 0L);
        GL20.glEnableVertexAttribArray(0);
        GL20.glVertexAttribPointer(1, 4, GL11.GL_UNSIGNED_BYTE, true, VoxelGreedyMesher.VERTEX_STRIDE_BYTES, 4L);
        GL20.glEnableVertexAttribArray(1);
        GL30.glVertexAttribIPointer(2, 1, GL11.GL_UNSIGNED_INT, VoxelGreedyMesher.VERTEX_STRIDE_BYTES, 8L);
        GL20.glEnableVertexAttribArray(2);

        // Bind the single shared static Quad IBO into this VAO (zero per-arena IBO VRAM!)
        GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, sharedQuadIboId);

        GL30.glBindVertexArray(0);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);

        ArenaBucket bucket = new ArenaBucket(nextArenaId++, vao, vbo);
        arenas.add(bucket);
        arenaAllocatedBytes += ARENA_BYTE_SIZE;
        return bucket;
    }

    public void clearAll() {
        entryMap.clear();
        entryList.clear();
        evictionScratch.clear();
        usedTileBytes = 0L;
        for (ArenaBucket arena : arenas) {
            GL30.glDeleteVertexArrays(arena.vao);
            GL15.glDeleteBuffers(arena.vbo);
        }
        arenas.clear();
        if (copyStagingBufferId != 0) {
            GL15.glDeleteBuffers(copyStagingBufferId);
            copyStagingBufferId = 0;
        }
        if (sharedQuadIboId != 0) {
            GL15.glDeleteBuffers(sharedQuadIboId);
            sharedQuadIboId = 0;
            sharedQuadCapacity = 0;
        }
        arenaAllocatedBytes = 0L;
    }

    @Override
    public void close() {
        clearAll();
    }

    private record ArenaSlice(ArenaBucket arena, int baseVertex) {
    }
}
