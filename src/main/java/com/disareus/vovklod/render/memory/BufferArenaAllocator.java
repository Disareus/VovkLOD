package com.disareus.vovklod.render.memory;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java coalescing free-list sub-allocator for GPU VBO/IBO arenas (operates in element units: vertices or indices).
 */
public final class BufferArenaAllocator {
    private static final class Span {
        int offset;
        int length;

        Span(int offset, int length) {
            this.offset = offset;
            this.length = length;
        }
    }

    private final int capacity;
    private final List<Span> freeSpans = new ArrayList<>(32);
    private int used;

    public BufferArenaAllocator(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be > 0");
        }
        this.capacity = capacity;
        this.freeSpans.add(new Span(0, capacity));
    }

    /**
     * Allocates a contiguous slice of {@code count} elements using first-fit, returning base offset or {@code -1} if full.
     */
    public int allocate(int count) {
        if (count <= 0) {
            return 0;
        }
        if (count > capacity - used) {
            return -1;
        }
        for (int i = 0, n = freeSpans.size(); i < n; i++) {
            Span span = freeSpans.get(i);
            if (span.length >= count) {
                int base = span.offset;
                if (span.length == count) {
                    freeSpans.remove(i);
                } else {
                    span.offset += count;
                    span.length -= count;
                }
                used += count;
                return base;
            }
        }
        return -1;
    }

    /**
     * Returns a previously allocated slice {@code [offset, offset + count)} and coalesces with adjacent free spans.
     */
    public void free(int offset, int count) {
        if (count <= 0) {
            return;
        }
        if (offset < 0 || offset + count > capacity) {
            throw new IllegalArgumentException("Invalid free slice: offset=" + offset + ", count=" + count);
        }
        used = Math.max(0, used - count);

        // Binary search insertion point by offset (freeSpans stays strictly sorted by offset)
        int lo = 0;
        int hi = freeSpans.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (freeSpans.get(mid).offset < offset) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }

        int insertIdx = lo;
        boolean mergedPrev = false;
        if (insertIdx > 0) {
            Span prev = freeSpans.get(insertIdx - 1);
            if (prev.offset + prev.length == offset) {
                prev.length += count;
                mergedPrev = true;
            }
        }

        if (insertIdx < freeSpans.size()) {
            Span next = freeSpans.get(insertIdx);
            if (offset + count == next.offset) {
                if (mergedPrev) {
                    freeSpans.get(insertIdx - 1).length += next.length;
                    freeSpans.remove(insertIdx);
                } else {
                    next.offset = offset;
                    next.length += count;
                }
                return;
            }
        }

        if (!mergedPrev) {
            freeSpans.add(insertIdx, new Span(offset, count));
        }
    }

    public int capacity() {
        return capacity;
    }

    public int used() {
        return used;
    }

    public int freeSpanCount() {
        return freeSpans.size();
    }

    public boolean isEmpty() {
        return used == 0;
    }
}
