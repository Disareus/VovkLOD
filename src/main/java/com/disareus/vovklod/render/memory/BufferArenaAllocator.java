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
        Span prev = (insertIdx > 0) ? freeSpans.get(insertIdx - 1) : null;
        Span next = (insertIdx < freeSpans.size()) ? freeSpans.get(insertIdx) : null;

        // Validate BOTH neighbors BEFORE mutating state so double-free/overlap leaves allocator intact
        if (prev != null && prev.offset + prev.length > offset) {
            throw new IllegalStateException(
                    "Double-free or overlapping free slice: prev=[" + prev.offset + "," + (prev.offset + prev.length)
                            + "), free=[" + offset + "," + (offset + count) + ")");
        }
        if (next != null && offset + count > next.offset) {
            throw new IllegalStateException(
                    "Double-free or overlapping free slice: free=[" + offset + "," + (offset + count)
                            + "), next=[" + next.offset + "," + (next.offset + next.length) + ")");
        }

        used = Math.max(0, used - count);

        boolean mergedPrev = false;
        if (prev != null && prev.offset + prev.length == offset) {
            prev.length += count;
            mergedPrev = true;
        }

        if (next != null && offset + count == next.offset) {
            if (mergedPrev) {
                prev.length += next.length;
                freeSpans.remove(insertIdx);
            } else {
                next.offset = offset;
                next.length += count;
            }
            return;
        }

        if (!mergedPrev) {
            freeSpans.add(insertIdx, new Span(offset, count));
        }
    }

    /**
     * Returns {@code true} iff at least one contiguous free span has length {@code >= count}.
     */
    public boolean hasContiguousSpan(int count) {
        if (count <= 0) {
            return true;
        }
        if (count > capacity - used) {
            return false;
        }
        for (int i = 0, n = freeSpans.size(); i < n; i++) {
            if (freeSpans.get(i).length >= count) {
                return true;
            }
        }
        return false;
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
