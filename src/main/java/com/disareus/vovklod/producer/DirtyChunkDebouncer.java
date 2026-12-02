package com.disareus.vovklod.producer;

import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

/**
 * Coalesces rapid client block updates into bounded per-tick recapture requests with pre-teardown synchronous drain.
 */
public final class DirtyChunkDebouncer {
    public static final long DEFAULT_DEBOUNCE_MS = 1000L;
    public static final int DEFAULT_MAX_FLUSHES_PER_TICK = 16;

    @FunctionalInterface
    public interface ChunkCoordConsumer {
        void accept(int chunkX, int chunkZ);
    }

    private final LongSupplier clockMs;
    private final long debounceMs;
    private final int maxFlushesPerTick;
    private final Map<Long, Long> dirtyDeadlineByChunk = new LinkedHashMap<>();

    public DirtyChunkDebouncer() {
        this(System::currentTimeMillis, DEFAULT_DEBOUNCE_MS, DEFAULT_MAX_FLUSHES_PER_TICK);
    }

    public DirtyChunkDebouncer(LongSupplier clockMs, long debounceMs, int maxFlushesPerTick) {
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.debounceMs = Math.max(0L, debounceMs);
        this.maxFlushesPerTick = Math.max(1, maxFlushesPerTick);
    }

    public synchronized void markDirty(int chunkX, int chunkZ) {
        long key = ChunkPos.asLong(chunkX, chunkZ);
        dirtyDeadlineByChunk.put(key, clockMs.getAsLong() + debounceMs);
    }

    /**
     * Flushes at most {@link #maxFlushesPerTick} chunks whose coalesce window has expired.
     */
    public int tickFlush(ChunkCoordConsumer recaptureConsumer, ChunkCoordConsumer tileDirtyConsumer) {
        Objects.requireNonNull(recaptureConsumer, "recaptureConsumer");
        long now = clockMs.getAsLong();
        List<Long> readyKeys = new ArrayList<>(maxFlushesPerTick);

        synchronized (this) {
            Iterator<Map.Entry<Long, Long>> it = dirtyDeadlineByChunk.entrySet().iterator();
            while (it.hasNext() && readyKeys.size() < maxFlushesPerTick) {
                Map.Entry<Long, Long> entry = it.next();
                if (now >= entry.getValue()) {
                    readyKeys.add(entry.getKey());
                    it.remove();
                }
            }
        }

        for (long key : readyKeys) {
            int cx = ChunkPos.getX(key);
            int cz = ChunkPos.getZ(key);
            recaptureConsumer.accept(cx, cz);
            if (tileDirtyConsumer != null) {
                tileDirtyConsumer.accept(cx, cz);
            }
        }
        return readyKeys.size();
    }

    /**
     * Immediately flushes a chunk being unloaded so player edits are not lost inside the debounce window.
     */
    public boolean onChunkUnloaded(int chunkX, int chunkZ, ChunkCoordConsumer recaptureConsumer) {
        long key = ChunkPos.asLong(chunkX, chunkZ);
        boolean wasDirty;
        synchronized (this) {
            wasDirty = dirtyDeadlineByChunk.remove(key) != null;
        }
        if (wasDirty && recaptureConsumer != null) {
            recaptureConsumer.accept(chunkX, chunkZ);
        }
        return wasDirty;
    }

    /**
     * Synchronously drains all pending debounced chunks prior to {@code ClientLevel} teardown.
     */
    public int flushAllSync(BiConsumer<Integer, Integer> recaptureConsumer) {
        Objects.requireNonNull(recaptureConsumer, "recaptureConsumer");
        List<Long> allKeys;
        synchronized (this) {
            if (dirtyDeadlineByChunk.isEmpty()) {
                return 0;
            }
            allKeys = new ArrayList<>(dirtyDeadlineByChunk.keySet());
            dirtyDeadlineByChunk.clear();
        }
        for (long key : allKeys) {
            recaptureConsumer.accept(ChunkPos.getX(key), ChunkPos.getZ(key));
        }
        return allKeys.size();
    }

    public synchronized int pendingCount() {
        return dirtyDeadlineByChunk.size();
    }
}
