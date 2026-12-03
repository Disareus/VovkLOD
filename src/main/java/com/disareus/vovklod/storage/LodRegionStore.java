package com.disareus.vovklod.storage;

import com.disareus.vovklod.core.model.VoxelChunkSnapshot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Pure-Java {@link AutoCloseable} coordinator managing async region reads, dirty write-back flushes, and quota pruning.
 */
public final class LodRegionStore implements AutoCloseable {
    private static final int LOCK_STRIPES = 64;
    private static final int PERIODIC_FLUSH_SECONDS = 20;
    private static final int PERIODIC_FLUSH_MAX_REGIONS = 4;
    private static final int DIRTY_REGION_THRESHOLD = 8;
    private static final int DIRTY_CHUNK_THRESHOLD = 1024;
    private static final int MAX_OCCUPIED_CACHE_REGIONS = 2048;
    private static final int MAX_CACHED_HEADERS = 128;
    private static final long PRIOR_CLOSE_TIMEOUT_SECONDS = 10L;
    private static final Pattern REGION_FILE_PATTERN = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.vlod$");
    private static final CompletableFuture<Optional<VoxelChunkSnapshot>> EMPTY_FUTURE =
            CompletableFuture.completedFuture(Optional.empty());

    private final Path cacheRoot;
    private volatile long maxCacheSizeBytes;
    private final Consumer<String> warningLogger;
    private volatile Consumer<String> softCapNoticeCallback;

    private final ReentrantReadWriteLock[] stripeLocks = new ReentrantReadWriteLock[LOCK_STRIPES];
    private final ConcurrentHashMap<Long, VoxelChunkSnapshot> dirtyChunks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Set<Long>> dirtyChunksByRegion = new ConcurrentHashMap<>();
    private final Set<Long> dirtyRegions = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Long, AtomicLongArray> regionOccupiedCache = new ConcurrentHashMap<>();
    private final Map<Long, VlodRegionFile.ParsedRegionHeader> headerCache = new LinkedHashMap<>(160, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, VlodRegionFile.ParsedRegionHeader> eldest) {
            return size() > MAX_CACHED_HEADERS;
        }
    };

    private final ExecutorService readPool;
    private final ExecutorService writePool;
    private final ScheduledExecutorService maintenanceScheduler;
    private final CompletableFuture<Void> closeFuture = new CompletableFuture<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final AtomicBoolean softCapWarned = new AtomicBoolean(false);

    private volatile int activeCamChunkX;
    private volatile int activeCamChunkZ;
    private volatile int activeLodRadiusChunks = 256;

    public LodRegionStore(Path cacheRoot, int maxCacheSizeMb) {
        this(cacheRoot, maxCacheSizeMb, null, null, null);
    }

    public LodRegionStore(
            Path cacheRoot,
            int maxCacheSizeMb,
            CompletableFuture<Void> priorCloseFuture,
            Consumer<String> warningLogger,
            Consumer<String> softCapNoticeCallback) {
        this.cacheRoot = Objects.requireNonNull(cacheRoot, "cacheRoot");
        this.maxCacheSizeBytes = Math.max(1L, maxCacheSizeMb) * 1024L * 1024L;
        this.warningLogger = warningLogger;
        this.softCapNoticeCallback = softCapNoticeCallback;

        for (int i = 0; i < LOCK_STRIPES; i++) {
            stripeLocks[i] = new ReentrantReadWriteLock();
        }

        if (priorCloseFuture != null && !priorCloseFuture.isDone()) {
            try {
                priorCloseFuture.get(PRIOR_CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Exception ex) {
                warn("Timed out or failed waiting for prior cache store close: " + ex.getMessage());
            }
        }

        try {
            Files.createDirectories(cacheRoot);
        } catch (IOException ex) {
            warn("Failed creating cache directory " + cacheRoot + ": " + ex.getMessage());
        }

        AtomicInteger readThreadId = new AtomicInteger(1);
        this.readPool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "vovklod-io-read-" + readThreadId.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });

        this.writePool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "vovklod-io-write");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });

        this.maintenanceScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "vovklod-io-maint");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
        this.maintenanceScheduler.scheduleWithFixedDelay(
                this::periodicFlushAndPrune,
                PERIODIC_FLUSH_SECONDS,
                PERIODIC_FLUSH_SECONDS,
                TimeUnit.SECONDS);
    }

    public void setMaxCacheSizeMb(int maxCacheSizeMb) {
        long newLimit = Math.max(1L, maxCacheSizeMb) * 1024L * 1024L;
        long prev = this.maxCacheSizeBytes;
        this.maxCacheSizeBytes = newLimit;
        if (newLimit < prev && !closed.get()) {
            try {
                writePool.execute(() -> {
                    if (!closed.get()) {
                        pruneOutsideActiveRadius();
                    }
                });
            } catch (RejectedExecutionException ignored) {
                // Store closing
            }
        }
    }

    public void setSoftCapNoticeCallback(Consumer<String> callback) {
        this.softCapNoticeCallback = callback;
    }

    private static boolean getOccupiedBit(AtomicLongArray bits, int slot) {
        return (bits.get(slot >>> 6) & (1L << (slot & 63))) != 0L;
    }

    private static void setOccupiedBit(AtomicLongArray bits, int slot) {
        int wordIdx = slot >>> 6;
        long mask = 1L << (slot & 63);
        while (true) {
            long cur = bits.get(wordIdx);
            if ((cur & mask) != 0L) {
                return;
            }
            if (bits.compareAndSet(wordIdx, cur, cur | mask)) {
                return;
            }
        }
    }

    /**
     * Loads and caches a region's occupied-slot bitmap while strictly preserving lock order
     * {@code stripeLock -> regionOccupiedCache} so AB-BA deadlocks and cache poisoning are impossible.
     */
    private AtomicLongArray getOrLoadOccupiedBits(int rx, int rz, long rKey) {
        AtomicLongArray cached = regionOccupiedCache.get(rKey);
        if (cached != null) {
            return cached;
        }
        Path regionPath = cacheRoot.resolve(VlodRegionFile.regionFileName(rx, rz));
        ReentrantReadWriteLock.ReadLock readLock = stripeFor(rx, rz).readLock();
        readLock.lock();
        try {
            cached = regionOccupiedCache.get(rKey);
            if (cached != null) {
                return cached;
            }
            AtomicLongArray loaded;
            try {
                loaded = VlodRegionFile.readOccupiedSlotsAtomic(regionPath);
            } catch (IOException ex) {
                warn("Failed scanning region TOC (" + rx + "," + rz + "): " + ex.getMessage());
                loaded = new AtomicLongArray(VlodRegionFile.TOC_ENTRIES >>> 6);
            }
            AtomicLongArray prev = regionOccupiedCache.putIfAbsent(rKey, loaded);
            return prev != null ? prev : loaded;
        } finally {
            readLock.unlock();
        }
    }

    public boolean hasChunk(int cx, int cz) {
        long chunkKey = packKey(cx, cz);
        if (dirtyChunks.containsKey(chunkKey)) {
            return true;
        }
        if (closed.get()) {
            return false;
        }
        int rx = VlodRegionFile.regionCoord(cx);
        int rz = VlodRegionFile.regionCoord(cz);
        long rKey = packKey(rx, rz);
        AtomicLongArray bits = getOrLoadOccupiedBits(rx, rz, rKey);
        return getOccupiedBit(bits, VlodRegionFile.chunkSlotIndex(cx, cz));
    }

    public CompletableFuture<Optional<VoxelChunkSnapshot>> loadChunk(int cx, int cz) {
        long chunkKey = packKey(cx, cz);
        VoxelChunkSnapshot dirty = dirtyChunks.get(chunkKey);
        if (dirty != null) {
            return CompletableFuture.completedFuture(Optional.of(dirty));
        }
        if (closed.get()) {
            return EMPTY_FUTURE;
        }

        int rx = VlodRegionFile.regionCoord(cx);
        int rz = VlodRegionFile.regionCoord(cz);
        long rKey = packKey(rx, rz);
        int slot = VlodRegionFile.chunkSlotIndex(cx, cz);

        // O(1) lock-free zero-I/O fast path when region TOC is already cached in memory
        AtomicLongArray cachedBits = regionOccupiedCache.get(rKey);
        if (cachedBits != null && !getOccupiedBit(cachedBits, slot)) {
            VoxelChunkSnapshot racedDirty = dirtyChunks.get(chunkKey);
            return racedDirty != null ? CompletableFuture.completedFuture(Optional.of(racedDirty)) : EMPTY_FUTURE;
        }

        Path regionPath = cacheRoot.resolve(VlodRegionFile.regionFileName(rx, rz));
        ReentrantReadWriteLock.ReadLock readLock = stripeFor(rx, rz).readLock();

        try {
            return CompletableFuture.supplyAsync(() -> {
                if (closed.get()) {
                    return Optional.empty();
                }
                VoxelChunkSnapshot latestDirty = dirtyChunks.get(chunkKey);
                if (latestDirty != null) {
                    return Optional.of(latestDirty);
                }
                AtomicLongArray bits = getOrLoadOccupiedBits(rx, rz, rKey);
                if (!getOccupiedBit(bits, slot)) {
                    return Optional.ofNullable(dirtyChunks.get(chunkKey));
                }
                readLock.lock();
                try {
                    VlodRegionFile.ParsedRegionHeader cachedHeader;
                    synchronized (headerCache) {
                        cachedHeader = headerCache.get(rKey);
                    }
                    if (cachedHeader == null) {
                        // Single FileChannel open reads header AND target chunk on cache miss
                        Optional<VlodRegionFile.HeaderAndChunk> loaded =
                                VlodRegionFile.readRegionHeaderAndChunk(regionPath, cx, cz, warningLogger);
                        if (loaded.isEmpty()) {
                            return Optional.empty();
                        }
                        synchronized (headerCache) {
                            headerCache.put(rKey, loaded.get().header());
                        }
                        return loaded.get().chunk();
                    }
                    return VlodRegionFile.readSingleChunkCached(regionPath, cachedHeader, cx, cz, warningLogger);
                } catch (IOException ex) {
                    warn("Failed loading chunk (" + cx + "," + cz + ") from " + regionPath + ": " + ex.getMessage());
                    return Optional.empty();
                } finally {
                    readLock.unlock();
                }
            }, readPool);
        } catch (RejectedExecutionException ignored) {
            return EMPTY_FUTURE;
        }
    }

    public void putDirtyChunk(VoxelChunkSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        if (closed.get()) {
            return;
        }
        long chunkKey = packKey(snapshot.chunkX(), snapshot.chunkZ());
        dirtyChunks.put(chunkKey, snapshot);
        int rx = VlodRegionFile.regionCoord(snapshot.chunkX());
        int rz = VlodRegionFile.regionCoord(snapshot.chunkZ());
        long rKey = packKey(rx, rz);
        dirtyChunksByRegion.compute(rKey, (ignored, set) -> {
            Set<Long> target = (set != null) ? set : ConcurrentHashMap.newKeySet();
            target.add(chunkKey);
            return target;
        });
        dirtyRegions.add(rKey);
        AtomicLongArray cachedBits = regionOccupiedCache.get(rKey);
        if (cachedBits != null) {
            setOccupiedBit(cachedBits, VlodRegionFile.chunkSlotIndex(snapshot.chunkX(), snapshot.chunkZ()));
        }

        scheduleBackgroundFlushIfNeeded();
    }

    private void scheduleBackgroundFlushIfNeeded() {
        if (!closed.get()
                && (dirtyRegions.size() >= DIRTY_REGION_THRESHOLD || dirtyChunks.size() >= DIRTY_CHUNK_THRESHOLD)
                && flushScheduled.compareAndSet(false, true)) {
            try {
                writePool.execute(() -> {
                    try {
                        // Drain continuously while above threshold so dirtyChunks heap RAM stays tightly bounded during Turbo bursts
                        while (!closed.get()
                                && (dirtyRegions.size() >= DIRTY_REGION_THRESHOLD || dirtyChunks.size() >= DIRTY_CHUNK_THRESHOLD)) {
                            if (flushDirty(PERIODIC_FLUSH_MAX_REGIONS) == 0) {
                                break;
                            }
                        }
                        trimOccupiedCacheIfOversized();
                    } finally {
                        flushScheduled.set(false);
                        if (!closed.get()
                                && (dirtyRegions.size() >= DIRTY_REGION_THRESHOLD || dirtyChunks.size() >= DIRTY_CHUNK_THRESHOLD)) {
                            scheduleBackgroundFlushIfNeeded();
                        }
                    }
                });
            } catch (RejectedExecutionException ignored) {
                flushScheduled.set(false);
            }
        }
    }

    public void updateActiveRadius(int camChunkX, int camChunkZ, int lodRadiusChunks) {
        this.activeCamChunkX = camChunkX;
        this.activeCamChunkZ = camChunkZ;
        this.activeLodRadiusChunks = Math.max(0, lodRadiusChunks);
    }

    /**
     * Flushes up to {@code maxRegions} dirty regions synchronously on the calling thread ({@code maxRegions <= 0} flushes all).
     */
    public int flushDirty(int maxRegions) {
        if (dirtyRegions.isEmpty()) {
            return 0;
        }

        int limit = maxRegions <= 0 ? Integer.MAX_VALUE : maxRegions;
        List<Long> targetRegions = new ArrayList<>();
        Iterator<Long> it = dirtyRegions.iterator();
        while (it.hasNext() && targetRegions.size() < limit) {
            Long rKey = it.next();
            targetRegions.add(rKey);
        }

        int flushed = 0;
        for (long regionKey : targetRegions) {
            if (!dirtyRegions.remove(regionKey)) {
                continue;
            }
            int rx = unpackX(regionKey);
            int rz = unpackZ(regionKey);
            if (flushSingleRegion(rx, rz)) {
                flushed++;
            }
        }
        if (flushed > 0) {
            pruneOutsideActiveRadius();
        }
        return flushed;
    }

    public CompletableFuture<Void> purgeAll() {
        if (closed.get()) {
            return CompletableFuture.completedFuture(null);
        }
        try {
            return CompletableFuture.runAsync(() -> {
                // Re-check closed inside writePool so a stale purge queued across closeAsync() can NEVER delete a new session's files!
                if (closed.get()) {
                    return;
                }
                // Lock every stripe exclusively so no concurrent readers/writers race purge
                for (ReentrantReadWriteLock stripe : stripeLocks) {
                    stripe.writeLock().lock();
                }
                try {
                    if (closed.get()) {
                        return;
                    }
                    dirtyChunks.clear();
                    dirtyChunksByRegion.clear();
                    dirtyRegions.clear();
                    regionOccupiedCache.clear();
                    synchronized (headerCache) {
                        headerCache.clear();
                    }
                    softCapWarned.set(false);
                    if (Files.exists(cacheRoot)) {
                        try (Stream<Path> files = Files.list(cacheRoot)) {
                            files.filter(p -> {
                                String name = p.getFileName().toString();
                                return name.endsWith(".vlod") || name.endsWith(".vlod.tmp");
                            }).forEach(p -> {
                                try {
                                    Files.deleteIfExists(p);
                                } catch (IOException ex) {
                                    warn("Failed deleting purged region " + p + ": " + ex.getMessage());
                                }
                            });
                        }
                    }
                } catch (IOException ex) {
                    warn("Error scanning cache directory during purge: " + ex.getMessage());
                } finally {
                    for (int i = LOCK_STRIPES - 1; i >= 0; i--) {
                        stripeLocks[i].writeLock().unlock();
                    }
                }
            }, writePool);
        } catch (RejectedExecutionException ignored) {
            return CompletableFuture.completedFuture(null);
        }
    }

    public CompletableFuture<Void> closeAsync() {
        if (closed.compareAndSet(false, true)) {
            maintenanceScheduler.shutdownNow();
            try {
                writePool.execute(() -> {
                    try {
                        flushDirty(0);
                    } finally {
                        readPool.shutdown();
                        try {
                            if (!readPool.awaitTermination(5, TimeUnit.SECONDS)) {
                                readPool.shutdownNow();
                            }
                        } catch (InterruptedException e) {
                            readPool.shutdownNow();
                            Thread.currentThread().interrupt();
                        }
                        writePool.shutdown();
                        closeFuture.complete(null);
                    }
                });
            } catch (RejectedExecutionException ignored) {
                readPool.shutdownNow();
                writePool.shutdownNow();
                closeFuture.complete(null);
            }
        }
        return closeFuture;
    }

    @Override
    public void close() {
        closeAsync().join();
    }

    public CompletableFuture<Void> getCloseFuture() {
        return closeFuture;
    }

    public int dirtyChunkCount() {
        return dirtyChunks.size();
    }

    private void periodicFlushAndPrune() {
        if (closed.get()) {
            return;
        }
        try {
            writePool.execute(() -> {
                if (!closed.get()) {
                    int flushed = flushDirty(PERIODIC_FLUSH_MAX_REGIONS);
                    // flushDirty already invokes pruneOutsideActiveRadius when flushed > 0
                    if (flushed == 0) {
                        pruneOutsideActiveRadius();
                    }
                    trimOccupiedCacheIfOversized();
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Store closing
        }
    }

    private void trimOccupiedCacheIfOversized() {
        int keepRadius = activeLodRadiusChunks + 128;
        int regionSpan = ((keepRadius + VlodRegionFile.REGION_CHUNK_SIDE - 1) / VlodRegionFile.REGION_CHUNK_SIDE) * 2 + 2;
        int dynamicCap = Math.max(MAX_OCCUPIED_CACHE_REGIONS, regionSpan * regionSpan);
        if (regionOccupiedCache.size() <= dynamicCap) {
            return;
        }
        regionOccupiedCache.keySet().removeIf(rKey ->
                !isRegionInsideRadius(unpackX(rKey), unpackZ(rKey), activeCamChunkX, activeCamChunkZ, keepRadius));
    }

    private boolean flushSingleRegion(int rx, int rz) {
        long regionKey = packKey(rx, rz);
        Set<Long> regionChunkKeys = dirtyChunksByRegion.remove(regionKey);
        if (regionChunkKeys == null || regionChunkKeys.isEmpty()) {
            return false;
        }

        Map<Integer, VoxelChunkSnapshot> overlay = new HashMap<>(regionChunkKeys.size() * 2);
        List<Long> matchedKeys = new ArrayList<>(regionChunkKeys.size());
        List<VoxelChunkSnapshot> matchedSnaps = new ArrayList<>(regionChunkKeys.size());

        for (Long chunkKey : regionChunkKeys) {
            VoxelChunkSnapshot snap = dirtyChunks.get(chunkKey);
            if (snap != null) {
                int slot = VlodRegionFile.chunkSlotIndex(snap.chunkX(), snap.chunkZ());
                overlay.put(slot, snap);
                matchedKeys.add(chunkKey);
                matchedSnaps.add(snap);
            }
        }
        if (overlay.isEmpty()) {
            return false;
        }

        Path regionPath = cacheRoot.resolve(VlodRegionFile.regionFileName(rx, rz));
        ReentrantReadWriteLock.WriteLock writeLock = stripeFor(rx, rz).writeLock();
        writeLock.lock();
        try {
            // Incremental patch copies unchanged chunks' raw compressed bytes verbatim (zero decompress/re-encode amplification!)
            VlodRegionFile.patchRegion(regionPath, overlay, warningLogger);

            synchronized (headerCache) {
                headerCache.remove(regionKey);
            }
            AtomicLongArray cachedBits = regionOccupiedCache.get(regionKey);
            if (cachedBits != null) {
                for (Integer slot : overlay.keySet()) {
                    setOccupiedBit(cachedBits, slot);
                }
            }

            for (int i = 0, n = matchedKeys.size(); i < n; i++) {
                // Only remove the exact revision we wrote so concurrent newer edits remain queued
                dirtyChunks.remove(matchedKeys.get(i), matchedSnaps.get(i));
            }
            return true;
        } catch (IOException ex) {
            warn("Failed flushing region (" + rx + "," + rz + "): " + ex.getMessage());
            dirtyChunksByRegion.compute(regionKey, (ignored, set) -> {
                Set<Long> target = (set != null) ? set : ConcurrentHashMap.newKeySet();
                target.addAll(regionChunkKeys);
                return target;
            });
            dirtyRegions.add(regionKey);
            return false;
        } finally {
            writeLock.unlock();
        }
    }

    void pruneOutsideActiveRadius() {
        if (!Files.exists(cacheRoot)) {
            return;
        }
        List<RegionDiskEntry> allRegions = new ArrayList<>();
        long totalBytes = 0L;

        try (Stream<Path> files = Files.list(cacheRoot)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String name = p.getFileName().toString();
                Matcher m = REGION_FILE_PATTERN.matcher(name);
                if (!m.matches()) {
                    continue;
                }
                int rx;
                int rz;
                try {
                    rx = Integer.parseInt(m.group(1));
                    rz = Integer.parseInt(m.group(2));
                } catch (NumberFormatException ignored) {
                    continue;
                }
                BasicFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(p, BasicFileAttributes.class);
                } catch (IOException ignored) {
                    continue;
                }
                if (!attrs.isRegularFile()) {
                    continue;
                }
                long size = attrs.size();
                totalBytes += size;
                allRegions.add(new RegionDiskEntry(p, rx, rz, size, attrs.lastModifiedTime().toMillis()));
            }
        } catch (IOException ex) {
            warn("Failed scanning cache files for pruning: " + ex.getMessage());
            return;
        }

        long capBytes = this.maxCacheSizeBytes;
        if (totalBytes <= capBytes) {
            softCapWarned.set(false);
            return;
        }

        List<RegionDiskEntry> evictable = new ArrayList<>();
        for (RegionDiskEntry entry : allRegions) {
            if (!isRegionInsideRadius(entry.rx, entry.rz, activeCamChunkX, activeCamChunkZ, activeLodRadiusChunks)) {
                evictable.add(entry);
            }
        }
        evictable.sort(Comparator.comparingLong(RegionDiskEntry::mtimeMs));

        for (RegionDiskEntry candidate : evictable) {
            if (totalBytes <= capBytes) {
                break;
            }
            ReentrantReadWriteLock.WriteLock writeLock = stripeFor(candidate.rx, candidate.rz).writeLock();
            writeLock.lock();
            try {
                if (Files.deleteIfExists(candidate.path)) {
                    long prunedKey = packKey(candidate.rx, candidate.rz);
                    regionOccupiedCache.remove(prunedKey);
                    synchronized (headerCache) {
                        headerCache.remove(prunedKey);
                    }
                    totalBytes -= candidate.size;
                }
            } catch (IOException ex) {
                warn("Failed pruning region " + candidate.path + ": " + ex.getMessage());
            } finally {
                writeLock.unlock();
            }
        }

        if (totalBytes > capBytes && softCapWarned.compareAndSet(false, true)) {
            String msg = "vovklod.notice.quota_softcap: active regions occupy "
                    + (totalBytes / (1024L * 1024L)) + " MB > " + (capBytes / (1024L * 1024L)) + " MB";
            warn(msg);
            Consumer<String> cb = this.softCapNoticeCallback;
            if (cb != null) {
                cb.accept(msg);
            }
        }
    }

    private static boolean isRegionInsideRadius(int rx, int rz, int camCx, int camCz, int radiusChunks) {
        int minCx = rx * VlodRegionFile.REGION_CHUNK_SIDE;
        int maxCx = minCx + VlodRegionFile.REGION_CHUNK_SIDE - 1;
        int minCz = rz * VlodRegionFile.REGION_CHUNK_SIDE;
        int maxCz = minCz + VlodRegionFile.REGION_CHUNK_SIDE - 1;

        int nearestX = Math.max(minCx, Math.min(maxCx, camCx));
        int nearestZ = Math.max(minCz, Math.min(maxCz, camCz));
        int chebyshev = Math.max(Math.abs(camCx - nearestX), Math.abs(camCz - nearestZ));
        return chebyshev <= radiusChunks;
    }

    private ReentrantReadWriteLock stripeFor(int rx, int rz) {
        int hash = (rx * 31) ^ rz;
        return stripeLocks[(hash & 0x7FFFFFFF) % LOCK_STRIPES];
    }

    private static long packKey(int x, int z) {
        return (((long) x) << 32) | (z & 0xFFFFFFFFL);
    }

    private static int unpackX(long key) {
        return (int) (key >> 32);
    }

    private static int unpackZ(long key) {
        return (int) key;
    }

    private void warn(String msg) {
        if (warningLogger != null) {
            warningLogger.accept(msg);
        }
    }

    private record RegionDiskEntry(Path path, int rx, int rz, long size, long mtimeMs) {
    }
}
