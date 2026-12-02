package com.disareus.vovklod.storage;

import com.disareus.vovklod.core.model.VoxelChunkSnapshot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.BitSet;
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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
    private static final int PERIODIC_FLUSH_SECONDS = 15;
    private static final int PERIODIC_FLUSH_MAX_REGIONS = 8;
    private static final int DIRTY_REGION_THRESHOLD = 4;
    private static final int DIRTY_CHUNK_THRESHOLD = 512;
    private static final int MAX_OCCUPIED_CACHE_REGIONS = 1024;
    private static final int MAX_CACHED_HEADERS = 24;
    private static final Pattern REGION_FILE_PATTERN = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.vlod$");
    private static final CompletableFuture<Optional<VoxelChunkSnapshot>> EMPTY_FUTURE =
            CompletableFuture.completedFuture(Optional.empty());

    private final Path cacheRoot;
    private final long maxCacheSizeBytes;
    private final Consumer<String> warningLogger;
    private final Consumer<String> softCapNoticeCallback;

    private final ReentrantReadWriteLock[] stripeLocks = new ReentrantReadWriteLock[LOCK_STRIPES];
    private final ConcurrentHashMap<Long, VoxelChunkSnapshot> dirtyChunks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Set<Long>> dirtyChunksByRegion = new ConcurrentHashMap<>();
    private final Set<Long> dirtyRegions = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Long, BitSet> regionOccupiedCache = new ConcurrentHashMap<>();
    private final Map<Long, VlodRegionFile.ParsedRegionHeader> headerCache = new LinkedHashMap<>(32, 0.75f, true) {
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
            priorCloseFuture.join();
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
            return t;
        });

        this.writePool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "vovklod-io-write");
            t.setDaemon(true);
            return t;
        });

        this.maintenanceScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "vovklod-io-maint");
            t.setDaemon(true);
            return t;
        });
        this.maintenanceScheduler.scheduleWithFixedDelay(
                this::periodicFlushAndPrune,
                PERIODIC_FLUSH_SECONDS,
                PERIODIC_FLUSH_SECONDS,
                TimeUnit.SECONDS);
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
        BitSet bits = regionOccupiedCache.computeIfAbsent(rKey, ignored -> loadOccupiedFromDisk(rx, rz));
        int slot = VlodRegionFile.chunkSlotIndex(cx, cz);
        synchronized (bits) {
            return bits.get(slot);
        }
    }

    private BitSet loadOccupiedFromDisk(int rx, int rz) {
        Path regionPath = cacheRoot.resolve(VlodRegionFile.regionFileName(rx, rz));
        ReentrantReadWriteLock.ReadLock readLock = stripeFor(rx, rz).readLock();
        readLock.lock();
        try {
            return VlodRegionFile.readOccupiedSlots(regionPath);
        } catch (IOException ex) {
            warn("Failed scanning region TOC (" + rx + "," + rz + "): " + ex.getMessage());
            return new BitSet(VlodRegionFile.TOC_ENTRIES);
        } finally {
            readLock.unlock();
        }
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

        // O(1) zero-I/O fast path when region TOC is already cached in memory
        BitSet cachedBits = regionOccupiedCache.get(rKey);
        if (cachedBits != null) {
            boolean present;
            synchronized (cachedBits) {
                present = cachedBits.get(slot);
            }
            if (!present) {
                VoxelChunkSnapshot racedDirty = dirtyChunks.get(chunkKey);
                return racedDirty != null ? CompletableFuture.completedFuture(Optional.of(racedDirty)) : EMPTY_FUTURE;
            }
        }

        Path regionPath = cacheRoot.resolve(VlodRegionFile.regionFileName(rx, rz));
        ReentrantReadWriteLock.ReadLock readLock = stripeFor(rx, rz).readLock();

        return CompletableFuture.supplyAsync(() -> {
            VoxelChunkSnapshot latestDirty = dirtyChunks.get(chunkKey);
            if (latestDirty != null) {
                return Optional.of(latestDirty);
            }
            BitSet bits = regionOccupiedCache.computeIfAbsent(rKey, ignored -> loadOccupiedFromDisk(rx, rz));
            boolean present;
            synchronized (bits) {
                present = bits.get(slot);
            }
            if (!present) {
                return Optional.ofNullable(dirtyChunks.get(chunkKey));
            }
            readLock.lock();
            try {
                VlodRegionFile.ParsedRegionHeader cachedHeader;
                synchronized (headerCache) {
                    cachedHeader = headerCache.get(rKey);
                }
                if (cachedHeader == null) {
                    Optional<VlodRegionFile.ParsedRegionHeader> loaded =
                            VlodRegionFile.readRegionHeader(regionPath, warningLogger);
                    if (loaded.isEmpty()) {
                        return Optional.empty();
                    }
                    cachedHeader = loaded.get();
                    synchronized (headerCache) {
                        headerCache.put(rKey, cachedHeader);
                    }
                }
                return VlodRegionFile.readSingleChunkCached(regionPath, cachedHeader, cx, cz, warningLogger);
            } catch (IOException ex) {
                warn("Failed loading chunk (" + cx + "," + cz + ") from " + regionPath + ": " + ex.getMessage());
                return Optional.empty();
            } finally {
                readLock.unlock();
            }
        }, readPool);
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
        BitSet cachedBits = regionOccupiedCache.get(rKey);
        if (cachedBits != null) {
            int slot = VlodRegionFile.chunkSlotIndex(snapshot.chunkX(), snapshot.chunkZ());
            synchronized (cachedBits) {
                cachedBits.set(slot);
            }
        }

        if ((dirtyRegions.size() >= DIRTY_REGION_THRESHOLD || dirtyChunks.size() >= DIRTY_CHUNK_THRESHOLD)
                && flushScheduled.compareAndSet(false, true)) {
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
                }
            });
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
        return CompletableFuture.runAsync(() -> {
            // Lock every stripe exclusively so no concurrent readers/writers race purge
            for (ReentrantReadWriteLock stripe : stripeLocks) {
                stripe.writeLock().lock();
            }
            try {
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
    }

    public CompletableFuture<Void> closeAsync() {
        if (closed.compareAndSet(false, true)) {
            maintenanceScheduler.shutdownNow();
            writePool.execute(() -> {
                try {
                    flushDirty(0);
                } finally {
                    readPool.shutdown();
                    try {
                        readPool.awaitTermination(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    writePool.shutdown();
                    closeFuture.complete(null);
                }
            });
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
        writePool.execute(() -> {
            if (!closed.get()) {
                flushDirty(PERIODIC_FLUSH_MAX_REGIONS);
                pruneOutsideActiveRadius();
                trimOccupiedCacheIfOversized();
            }
        });
    }

    private void trimOccupiedCacheIfOversized() {
        if (regionOccupiedCache.size() <= MAX_OCCUPIED_CACHE_REGIONS) {
            return;
        }
        int keepRadius = activeLodRadiusChunks + 128;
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
            Map<Integer, VoxelChunkSnapshot> merged = VlodRegionFile.readAllChunks(regionPath, rx, rz, warningLogger);
            merged.putAll(overlay);
            VlodRegionFile.writeRegion(regionPath, merged, warningLogger);

            synchronized (headerCache) {
                headerCache.remove(regionKey);
            }
            BitSet cachedBits = regionOccupiedCache.get(regionKey);
            if (cachedBits != null) {
                synchronized (cachedBits) {
                    for (Integer slot : overlay.keySet()) {
                        cachedBits.set(slot);
                    }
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
                if (!m.matches() || !Files.isRegularFile(p)) {
                    continue;
                }
                int rx = Integer.parseInt(m.group(1));
                int rz = Integer.parseInt(m.group(2));
                long size = Files.size(p);
                FileTime mtime = Files.getLastModifiedTime(p);
                totalBytes += size;
                allRegions.add(new RegionDiskEntry(p, rx, rz, size, mtime.toMillis()));
            }
        } catch (IOException ex) {
            warn("Failed scanning cache files for pruning: " + ex.getMessage());
            return;
        }

        if (totalBytes <= maxCacheSizeBytes) {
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
            if (totalBytes <= maxCacheSizeBytes) {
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

        if (totalBytes > maxCacheSizeBytes && softCapWarned.compareAndSet(false, true)) {
            String msg = "vovklod.notice.quota_softcap: active regions occupy "
                    + (totalBytes / (1024L * 1024L)) + " MB > " + (maxCacheSizeBytes / (1024L * 1024L)) + " MB";
            warn(msg);
            if (softCapNoticeCallback != null) {
                softCapNoticeCallback.accept(msg);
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
