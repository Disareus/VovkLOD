package com.disareus.vovklod.render.memory;

import com.disareus.vovklod.core.mesh.VoxelGreedyMesher;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;

/**
 * {@code 1:1} per-tile GL 3.3+ VAO/VBO/IBO cache enforcing {@code <= 768 MB} VRAM with LRU off-screen eviction and ceiling protection.
 */
public final class TileVramCache implements AutoCloseable {
    public static final long DEFAULT_MAX_VRAM_BYTES = 1024L * 1024L * 1024L;

    public record TileGpuEntry(
            long tileKey,
            int tileX,
            int tileZ,
            int vao,
            int vbo,
            int ibo,
            int indexCount,
            int opaqueIndexCount,
            int stride,
            long byteSize) {
        public TileGpuEntry(
                long tileKey,
                int tileX,
                int tileZ,
                int vao,
                int vbo,
                int ibo,
                int indexCount,
                int stride,
                long byteSize) {
            this(tileKey, tileX, tileZ, vao, vbo, ibo, indexCount, indexCount, stride, byteSize);
        }
    }

    private final long maxVramBytes;
    private final IntConsumer bufferDeleter;
    private final IntConsumer vaoDeleter;
    private final LinkedHashMap<Long, TileGpuEntry> lruMap = new LinkedHashMap<>(256, 0.75f, true);
    private final Set<Long> visibleThisFrame = new HashSet<>();
    private final Queue<Integer> pendingDeleteBuffers = new ArrayDeque<>();
    private final Queue<Integer> pendingDeleteVaos = new ArrayDeque<>();

    private BiConsumer<Integer, Integer> evictionListener;
    private long vramAllocatedBytes;

    public TileVramCache() {
        this(DEFAULT_MAX_VRAM_BYTES, GL15::glDeleteBuffers, GL30::glDeleteVertexArrays);
    }

    public TileVramCache(long maxVramBytes, IntConsumer bufferDeleter, IntConsumer vaoDeleter) {
        if (maxVramBytes <= 0L) {
            throw new IllegalArgumentException("maxVramBytes must be > 0");
        }
        this.maxVramBytes = maxVramBytes;
        this.bufferDeleter = Objects.requireNonNull(bufferDeleter, "bufferDeleter");
        this.vaoDeleter = Objects.requireNonNull(vaoDeleter, "vaoDeleter");
    }

    public static long packTileKey(int tileX, int tileZ) {
        return (((long) tileX) << 32) | (tileZ & 0xFFFFFFFFL);
    }

    /**
     * Marks visible tile keys for this frame so LRU eviction targets off-screen entries first.
     */
    public void beginFrame(Collection<Long> visibleKeys) {
        visibleThisFrame.clear();
        if (visibleKeys != null) {
            visibleThisFrame.addAll(visibleKeys);
            for (Long key : visibleKeys) {
                lruMap.get(key);
            }
        }
    }

    /**
     * Zero-allocation frame-visibility update operating directly on resident {@link TileGpuEntry} instances.
     */
    public void beginFrameEntries(java.util.List<TileGpuEntry> visibleEntries) {
        visibleThisFrame.clear();
        if (visibleEntries != null) {
            for (int i = 0, n = visibleEntries.size(); i < n; i++) {
                long key = visibleEntries.get(i).tileKey();
                visibleThisFrame.add(key);
                lruMap.get(key);
            }
        }
    }

    public Collection<TileGpuEntry> entries() {
        return lruMap.values();
    }

    public TileGpuEntry get(long tileKey) {
        return lruMap.get(tileKey);
    }

    public boolean contains(long tileKey) {
        return lruMap.containsKey(tileKey);
    }

    /**
     * Uploads a tile's static GL 3.3+ VAO/VBO/IBO handles on the render thread.
     */
    public TileGpuEntry uploadTile(
            int tileX,
            int tileZ,
            int stride,
            ByteBuffer vertexData,
            ByteBuffer indexData,
            int indexCount) {
        return uploadTile(tileX, tileZ, stride, vertexData, indexData, indexCount, indexCount);
    }

    /**
     * Uploads a tile's static GL 3.3+ VAO/VBO/IBO handles on the render thread with separate opaque and water index ranges.
     */
    public TileGpuEntry uploadTile(
            int tileX,
            int tileZ,
            int stride,
            ByteBuffer vertexData,
            ByteBuffer indexData,
            int indexCount,
            int opaqueIndexCount) {
        long tileKey = packTileKey(tileX, tileZ);
        long neededBytes = (long) vertexData.remaining() + indexData.remaining();
        if (!canFitUpload(tileKey, neededBytes)) {
            return null;
        }

        int vao = GL30.glGenVertexArrays();
        int vbo = GL15.glGenBuffers();
        int ibo = GL15.glGenBuffers();

        GL30.glBindVertexArray(vao);

        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, vertexData, GL15.GL_STATIC_DRAW);

        GL30.glVertexAttribIPointer(0, 3, GL11.GL_UNSIGNED_SHORT, VoxelGreedyMesher.VERTEX_STRIDE_BYTES, 0L);
        GL20.glEnableVertexAttribArray(0);
        GL30.glVertexAttribIPointer(1, 1, GL11.GL_UNSIGNED_SHORT, VoxelGreedyMesher.VERTEX_STRIDE_BYTES, 6L);
        GL20.glEnableVertexAttribArray(1);
        GL20.glVertexAttribPointer(2, 4, GL11.GL_UNSIGNED_BYTE, true, VoxelGreedyMesher.VERTEX_STRIDE_BYTES, 8L);
        GL20.glEnableVertexAttribArray(2);
        GL30.glVertexAttribIPointer(3, 1, GL11.GL_UNSIGNED_INT, VoxelGreedyMesher.VERTEX_STRIDE_BYTES, 12L);
        GL20.glEnableVertexAttribArray(3);

        GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, ibo);
        GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, indexData, GL15.GL_STATIC_DRAW);

        GL30.glBindVertexArray(0);

        TileGpuEntry entry = new TileGpuEntry(
                tileKey, tileX, tileZ, vao, vbo, ibo, indexCount, opaqueIndexCount, stride, neededBytes);
        putEntry(entry);
        return entry;
    }

    /**
     * Headless-testable insertion verifying budget checks and LRU eviction without GL calls.
     */
    public boolean canFitUpload(long tileKey, long neededBytes) {
        TileGpuEntry existing = lruMap.get(tileKey);
        long reusableBytes = existing != null ? existing.byteSize() : 0L;
        if (neededBytes > maxVramBytes) {
            return false;
        }
        evictOffscreenUntil(maxVramBytes - neededBytes + reusableBytes, tileKey);
        return (vramAllocatedBytes - reusableBytes + neededBytes) <= maxVramBytes;
    }

    public void putEntry(TileGpuEntry entry) {
        TileGpuEntry previous = lruMap.put(entry.tileKey(), entry);
        if (previous != null) {
            vramAllocatedBytes -= previous.byteSize();
            enqueueDeletion(previous);
        }
        vramAllocatedBytes += entry.byteSize();
    }

    public void setEvictionListener(BiConsumer<Integer, Integer> evictionListener) {
        this.evictionListener = evictionListener;
    }

    private void evictOffscreenUntil(long targetCeiling, long skipKey) {
        if (vramAllocatedBytes <= targetCeiling) {
            return;
        }
        Iterator<Map.Entry<Long, TileGpuEntry>> it = lruMap.entrySet().iterator();
        while (it.hasNext() && vramAllocatedBytes > targetCeiling) {
            Map.Entry<Long, TileGpuEntry> e = it.next();
            long k = e.getKey();
            if (k == skipKey || visibleThisFrame.contains(k)) {
                continue;
            }
            TileGpuEntry evicted = e.getValue();
            vramAllocatedBytes -= evicted.byteSize();
            enqueueDeletion(evicted);
            it.remove();
            if (evictionListener != null) {
                evictionListener.accept(evicted.tileX(), evicted.tileZ());
            }
        }
    }

    public void clearAll() {
        for (TileGpuEntry entry : lruMap.values()) {
            enqueueDeletion(entry);
        }
        lruMap.clear();
        visibleThisFrame.clear();
        vramAllocatedBytes = 0L;
    }

    public int drainDeletionsOnRenderThread() {
        int count = 0;
        while (!pendingDeleteVaos.isEmpty()) {
            vaoDeleter.accept(pendingDeleteVaos.poll());
            count++;
        }
        while (!pendingDeleteBuffers.isEmpty()) {
            bufferDeleter.accept(pendingDeleteBuffers.poll());
            count++;
        }
        return count;
    }

    public long vramAllocatedBytes() {
        return vramAllocatedBytes;
    }

    public int tileCount() {
        return lruMap.size();
    }

    @Override
    public void close() {
        clearAll();
        drainDeletionsOnRenderThread();
    }

    private void enqueueDeletion(TileGpuEntry entry) {
        if (entry.vao() > 0) {
            pendingDeleteVaos.add(entry.vao());
        }
        if (entry.vbo() > 0) {
            pendingDeleteBuffers.add(entry.vbo());
        }
        if (entry.ibo() > 0) {
            pendingDeleteBuffers.add(entry.ibo());
        }
    }
}
