package com.disareus.vovklod.core.model;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;

/**
 * Thread-safe bidirectional palette mapping canonical ResourceLocation strings to compact integer IDs.
 * Enforces {@link #MAX_ENTRIES} (65,535) and returns deterministic fallback ID 0 on overflow.
 */
public final class CanonicalPalette {
    public static final int MAX_ENTRIES = 65_535;
    public static final int FALLBACK_ID = 0;

    private final String fallbackKey;
    private final Consumer<String> overflowLogger;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Map<String, Integer> keyToId = new HashMap<>();
    private final List<String> idToKey = new ArrayList<>();
    private final AtomicBoolean overflowLogged = new AtomicBoolean(false);

    public CanonicalPalette(String fallbackKey) {
        this(fallbackKey, null);
    }

    public CanonicalPalette(String fallbackKey, Consumer<String> overflowLogger) {
        this.fallbackKey = Objects.requireNonNull(fallbackKey, "fallbackKey");
        if (fallbackKey.isEmpty()) {
            throw new IllegalArgumentException("fallbackKey must not be empty");
        }
        this.overflowLogger = overflowLogger;
        this.keyToId.put(fallbackKey, FALLBACK_ID);
        this.idToKey.add(fallbackKey);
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

        lock.writeLock().lock();
        try {
            Integer existing = keyToId.get(key);
            if (existing != null) {
                return existing;
            }
            if (idToKey.size() >= MAX_ENTRIES) {
                if (overflowLogged.compareAndSet(false, true) && overflowLogger != null) {
                    overflowLogger.accept("CanonicalPalette exceeded " + MAX_ENTRIES + " entries; mapping overflow key '"
                            + key + "' to fallback '" + fallbackKey + "'");
                }
                return FALLBACK_ID;
            }
            int id = idToKey.size();
            idToKey.add(key);
            keyToId.put(key, id);
            return id;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Returns the canonical string for {@code id}, or the fallback key if out of range.
     */
    public String getKey(int id) {
        lock.readLock().lock();
        try {
            if (id < 0 || id >= idToKey.size()) {
                return fallbackKey;
            }
            return idToKey.get(id);
        } finally {
            lock.readLock().unlock();
        }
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
        lock.readLock().lock();
        try {
            return idToKey.size();
        } finally {
            lock.readLock().unlock();
        }
    }

    public boolean hasOverflowed() {
        return overflowLogged.get();
    }

    public String getFallbackKey() {
        return fallbackKey;
    }

    public List<String> snapshotKeys() {
        lock.readLock().lock();
        try {
            return List.copyOf(idToKey);
        } finally {
            lock.readLock().unlock();
        }
    }
}
