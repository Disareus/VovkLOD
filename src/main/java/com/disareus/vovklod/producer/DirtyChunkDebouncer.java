package com.disareus.vovklod.producer;

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.world.level.ChunkPos;

import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

/**
 * Coalesces rapid client block updates into bounded per-tick recapture requests with pre-teardown synchronous drain.
 */
public final class DirtyChunkDebouncer {
    public static final long DEFAULT_DEBOUNCE_MS = 1000L;
    public static final int DEFAULT_MAX_FLUSHES_PER_TICK = 16;
    private static final int MAX_PENDING_CHUNKS = 4096;

    @FunctionalInterface
    public interface ChunkCoordConsumer {
        void accept(int chunkX, int chunkZ);
    }

    private final LongSupplier clockMs;
    private final long debounceMs;
    private final int maxFlushesPerTick;
    private final Long2LongLinkedOpenHashMap dirtyDeadlineByChunk = new Long2LongLinkedOpenHashMap(64);

    public DirtyChunkDebouncer() {
        this(() -> System.nanoTime() / 1_000_000L, DEFAULT_DEBOUNCE_MS, DEFAULT_MAX_FLUSHES_PER_TICK);
    }

    public DirtyChunkDebouncer(LongSupplier clockMs, long debounceMs, int maxFlushesPerTick) {
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.debounceMs = Math.max(0L, debounceMs);
        this.maxFlushesPerTick = Math.max(1, maxFlushesPerTick);
        this.dirtyDeadlineByChunk.defaultReturnValue(Long.MIN_VALUE);
    }

    public synchronized void markDirty(int chunkX, int chunkZ) {
        long key = ChunkPos.asLong(chunkX, chunkZ);
        long deadline = clockMs.getAsLong() + debounceMs;
        // Move updated chunk to the tail so entries remain strictly monotonic by deadline (O(ready) tickFlush!)
        dirtyDeadlineByChunk.putAndMoveToLast(key, deadline);
        while (dirtyDeadlineByChunk.size() > MAX_PENDING_CHUNKS) {
            dirtyDeadlineByChunk.removeFirstLong();
        }
    }

    /**
     * Flushes at most {@link #maxFlushesPerTick} chunks whose coalesce window has expired.
     */
    public int tickFlush(ChunkCoordConsumer recaptureConsumer, ChunkCoordConsumer tileDirtyConsumer) {
        Objects.requireNonNull(recaptureConsumer, "recaptureConsumer");
        long now = clockMs.getAsLong();
        long[] readyKeys = new long[maxFlushesPerTick];
        int readyCount = 0;

        synchronized (this) {
            ObjectIterator<Long2LongMap.Entry> it = dirtyDeadlineByChunk.long2LongEntrySet().fastIterator();
            while (it.hasNext() && readyCount < maxFlushesPerTick) {
                Long2LongMap.Entry entry = it.next();
                if (now >= entry.getLongValue()) {
                    readyKeys[readyCount++] = entry.getLongKey();
                    it.remove();
                } else {
                    // Entries are strictly ordered by non-decreasing deadline via putAndMoveToLast
                    break;
                }
            }
        }

        for (int i = 0; i < readyCount; i++) {
            long key = readyKeys[i];
            int cx = ChunkPos.getX(key);
            int cz = ChunkPos.getZ(key);
            recaptureConsumer.accept(cx, cz);
            if (tileDirtyConsumer != null) {
                tileDirtyConsumer.accept(cx, cz);
            }
        }
        return readyCount;
    }

    /**
     * Immediately flushes a chunk being unloaded so player edits are not lost inside the debounce window.
     */
    public boolean onChunkUnloaded(int chunkX, int chunkZ, ChunkCoordConsumer recaptureConsumer) {
        long key = ChunkPos.asLong(chunkX, chunkZ);
        boolean wasDirty;
        synchronized (this) {
            wasDirty = dirtyDeadlineByChunk.remove(key) != Long.MIN_VALUE;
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
        long[] allKeys;
        synchronized (this) {
            if (dirtyDeadlineByChunk.isEmpty()) {
                return 0;
            }
            allKeys = dirtyDeadlineByChunk.keySet().toLongArray();
            dirtyDeadlineByChunk.clear();
        }
        for (long key : allKeys) {
            recaptureConsumer.accept(ChunkPos.getX(key), ChunkPos.getZ(key));
        }
        return allKeys.length;
    }

    public synchronized void clear() {
        dirtyDeadlineByChunk.clear();
    }

    public synchronized int pendingCount() {
        return dirtyDeadlineByChunk.size();
    }
}
