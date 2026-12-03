package com.disareus.vovklod.core.model;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

/**
 * Thread-safe bidirectional palette mapping canonical ResourceLocation strings to compact integer IDs.
 * Enforces {@link #maxEntries()} (up to {@link #MAX_ENTRIES} = 65,535; {@link #MAX_BLOCK_ENTRIES} = 4,096 for blocks;
 * {@link #MAX_BIOME_ENTRIES} = 256 for biomes) and returns deterministic fallback ID 0 on overflow.
 */
public final class CanonicalPalette {
    public static final int MAX_ENTRIES = 65_535;
    public static final int MAX_BLOCK_ENTRIES = VoxelSection.BLOCK_ID_MASK + 1; // 4,096 (0..4095)
    public static final int MAX_BIOME_ENTRIES = VoxelSection.BIOME_MASK + 1;    // 256 (0..255)
    public static final int FALLBACK_ID = 0;

    private final String fallbackKey;
    private final int maxEntries;
    private final Consumer<String> overflowLogger;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Map<String, Integer> keyToId = new HashMap<>();
    private final List<String> idToKey = new ArrayList<>();
    private final AtomicBoolean overflowLogged = new AtomicBoolean(false);
    // Lock-free snapshot backing array for O(1) wait-free getKey(id) and size()
    private volatile String[] fastKeys;
    private volatile int fastSize;

    public CanonicalPalette(String fallbackKey) {
        this(fallbackKey, MAX_ENTRIES, null);
    }

    public CanonicalPalette(String fallbackKey, Consumer<String> overflowLogger) {
        this(fallbackKey, MAX_ENTRIES, overflowLogger);
    }

    public CanonicalPalette(String fallbackKey, int maxEntries, Consumer<String> overflowLogger) {
        this.fallbackKey = Objects.requireNonNull(fallbackKey, "fallbackKey");
        if (fallbackKey.isEmpty()) {
            throw new IllegalArgumentException("fallbackKey must not be empty");
        }
        if (maxEntries < 1 || maxEntries > MAX_ENTRIES) {
            throw new IllegalArgumentException("maxEntries must be in [1, " + MAX_ENTRIES + "]: " + maxEntries);
        }
        this.maxEntries = maxEntries;
        this.overflowLogger = overflowLogger;
        this.keyToId.put(fallbackKey, FALLBACK_ID);
        this.idToKey.add(fallbackKey);
        String[] initial = new String[Math.min(maxEntries, 32)];
        initial[0] = fallbackKey;
        this.fastKeys = initial;
        this.fastSize = 1;
    }

    public static CanonicalPalette forBlocks(String fallbackKey) {
        return new CanonicalPalette(fallbackKey, MAX_BLOCK_ENTRIES, null);
    }

    public static CanonicalPalette forBlocks(String fallbackKey, Consumer<String> overflowLogger) {
        return new CanonicalPalette(fallbackKey, MAX_BLOCK_ENTRIES, overflowLogger);
    }

    public static CanonicalPalette forBiomes(String fallbackKey) {
        return new CanonicalPalette(fallbackKey, MAX_BIOME_ENTRIES, null);
    }

    public static CanonicalPalette forBiomes(String fallbackKey, Consumer<String> overflowLogger) {
        return new CanonicalPalette(fallbackKey, MAX_BIOME_ENTRIES, overflowLogger);
    }

    public int maxEntries() {
        return maxEntries;
    }

    /**
     * Resolves an existing ID or registers a new key, returning {@link #FALLBACK_ID} if capacity is full.
     */
    public int getOrRegister(String key) {
        Objects.requireNonNull(key, "key");
        lock.readLock().lock();
        try {
            Integer existing = keyToId.get(key);
            if (existing != null) {
                return existing;
            }
        } finally {
            lock.readLock().unlock();
        }

        boolean shouldLogOverflow = false;
        lock.writeLock().lock();
        try {
            Integer existing = keyToId.get(key);
            if (existing != null) {
                return existing;
            }
            if (idToKey.size() >= maxEntries) {
                shouldLogOverflow = overflowLogged.compareAndSet(false, true) && overflowLogger != null;
            } else {
                int id = idToKey.size();
                idToKey.add(key);
                keyToId.put(key, id);
                String[] arr = this.fastKeys;
                if (id >= arr.length) {
                    arr = Arrays.copyOf(arr, Math.min(maxEntries, Math.max(arr.length * 2, id + 1)));
                    arr[id] = key;
                    this.fastKeys = arr;
                } else {
                    arr[id] = key;
                }
                this.fastSize = id + 1;
                return id;
            }
        } finally {
            lock.writeLock().unlock();
        }
        // Invoke external logger outside writeLock to prevent I/O stalls or lock-order deadlocks
        if (shouldLogOverflow) {
            overflowLogger.accept("CanonicalPalette exceeded " + maxEntries + " entries; mapping overflow key '"
                    + key + "' to fallback '" + fallbackKey + "'");
        }
        return FALLBACK_ID;
    }

    /**
     * Returns the canonical string for {@code id}, or the fallback key if out of range (lock-free).
     */
    public String getKey(int id) {
        int n = this.fastSize;
        if (id < 0 || id >= n) {
            return fallbackKey;
        }
        String[] arr = this.fastKeys;
        if (id >= arr.length) {
            return fallbackKey;
        }
        String k = arr[id];
        return k != null ? k : fallbackKey;
    }

    /**
     * Returns the assigned ID for {@code key}, or {@code -1} if absent.
     */
    public int getId(String key) {
        Objects.requireNonNull(key, "key");
        lock.readLock().lock();
        try {
            Integer existing = keyToId.get(key);
            return existing != null ? existing : -1;
        } finally {
            lock.readLock().unlock();
        }
    }

    public int size() {
        return this.fastSize;
    }

    public boolean hasOverflowed() {
        return overflowLogged.get();
    }

    public String getFallbackKey() {
        return fallbackKey;
    }

    public String[] snapshotKeysArray() {
        int n = this.fastSize;
        String[] arr = this.fastKeys;
        if (n <= arr.length) {
            return Arrays.copyOf(arr, n);
        }
        lock.readLock().lock();
        try {
            return idToKey.toArray(String[]::new);
        } finally {
            lock.readLock().unlock();
        }
    }

    public List<String> snapshotKeys() {
        return List.of(snapshotKeysArray());
    }
}
