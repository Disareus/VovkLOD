package com.disareus.vovklod.render.memory;

import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pool of fixed reusable off-heap LWJGL staging pairs ({@code 4 MB} vertex + {@code 1.5 MB} index) capped {@code <= 64 MB}.
 */
public final class DirectStagingPool implements AutoCloseable {
    public static final int DEFAULT_VERTEX_SLOT_BYTES = 4 * 1024 * 1024;
    public static final int DEFAULT_INDEX_SLOT_BYTES = 1536 * 1024; // 1.5 MB
    public static final long MAX_STAGING_CAP_BYTES = 64L * 1024L * 1024L;

    public static final class StagingSlot {
        private final ByteBuffer vertexBuffer;
        private final ByteBuffer indexBuffer;
        private final AtomicBoolean checkedOut = new AtomicBoolean(false);
        private final AtomicBoolean freed = new AtomicBoolean(false);

        private StagingSlot(int vertexBytes, int indexBytes) {
            this.vertexBuffer = MemoryUtil.memAlloc(vertexBytes).order(ByteOrder.nativeOrder());
            this.indexBuffer = MemoryUtil.memAlloc(indexBytes).order(ByteOrder.nativeOrder());
        }

        public ByteBuffer vertexBuffer() {
            return vertexBuffer;
        }

        public ByteBuffer indexBuffer() {
            return indexBuffer;
        }

        public void resetForWrite() {
            vertexBuffer.clear();
            indexBuffer.clear();
        }

        private void freeOnce() {
            if (freed.compareAndSet(false, true)) {
                MemoryUtil.memFree(vertexBuffer);
                MemoryUtil.memFree(indexBuffer);
            }
        }
    }

    private final BlockingQueue<StagingSlot> availableSlots;
    private final StagingSlot[] allSlots;
    private final AtomicLong totalAllocatedBytes = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public DirectStagingPool(int slotCount) {
        this(slotCount, DEFAULT_VERTEX_SLOT_BYTES, DEFAULT_INDEX_SLOT_BYTES);
    }

    public DirectStagingPool(int slotCount, int vertexSlotBytes, int indexSlotBytes) {
        if (slotCount < 1) {
            throw new IllegalArgumentException("slotCount must be >= 1");
        }
        long bytesPerSlot = (long) vertexSlotBytes + indexSlotBytes;
        int cappedCount = (int) Math.max(1L, Math.min(slotCount, MAX_STAGING_CAP_BYTES / bytesPerSlot));

        this.availableSlots = new ArrayBlockingQueue<>(cappedCount);
        this.allSlots = new StagingSlot[cappedCount];
        try {
            for (int i = 0; i < cappedCount; i++) {
                StagingSlot slot = new StagingSlot(vertexSlotBytes, indexSlotBytes);
                this.allSlots[i] = slot;
                this.availableSlots.add(slot);
            }
        } catch (Throwable t) {
            for (StagingSlot slot : this.allSlots) {
                if (slot != null) {
                    slot.freeOnce();
                }
            }
            throw t;
        }
        this.totalAllocatedBytes.set((long) cappedCount * bytesPerSlot);
    }

    public Optional<StagingSlot> tryAcquire() {
        if (closed.get()) {
            return Optional.empty();
        }
        StagingSlot slot = availableSlots.poll();
        if (slot == null) {
            return Optional.empty();
        }
        slot.checkedOut.set(true);
        if (closed.get()) {
            slot.checkedOut.set(false);
            slot.freeOnce();
            return Optional.empty();
        }
        slot.resetForWrite();
        return Optional.of(slot);
    }

    public void release(StagingSlot slot) {
        if (slot == null || !slot.checkedOut.compareAndSet(true, false)) {
            return;
        }
        if (closed.get()) {
            // Defer native free until in-flight worker finishes so off-heap Use-After-Free is impossible
            slot.freeOnce();
            return;
        }
        if (!availableSlots.offer(slot) && closed.get()) {
            slot.freeOnce();
        }
    }

    public long stagingOffheapBytes() {
        return totalAllocatedBytes.get();
    }

    public int capacity() {
        return allSlots.length;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            availableSlots.clear();
            for (StagingSlot slot : allSlots) {
                if (!slot.checkedOut.get()) {
                    slot.freeOnce();
                }
            }
            totalAllocatedBytes.set(0L);
        }
    }
}
