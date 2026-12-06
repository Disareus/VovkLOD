package com.disareus.vovklod.storage;

import com.disareus.vovklod.core.model.CanonicalPalette;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.core.model.VoxelSection;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4FastDecompressor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Consumer;
import java.util.zip.CRC32;

/**
 * Pure-Java {@code FileChannel} codec for {@code 32x32}-chunk {@code r.<rx>.<rz>.vlod} Schema v2 region files.
 */
public final class VlodRegionFile {
    public static final int MAGIC = 0x564C4F44; // "VLOD"
    public static final int SCHEMA_VERSION = 2;
    public static final int HEADER_BYTES = 20;
    public static final int REGION_CHUNK_SIDE = 32;
    public static final int TOC_ENTRIES = REGION_CHUNK_SIDE * REGION_CHUNK_SIDE; // 1024
    public static final int TOC_ENTRY_BYTES = 16;
    public static final int TOC_TOTAL_BYTES = TOC_ENTRIES * TOC_ENTRY_BYTES; // 16384
    public static final long MAX_UNCOMPRESSED_CHUNK_BYTES = 1_048_576L;
    public static final long MAX_PALETTE_SECTION_BYTES = 16L * 1024L * 1024L;

    private static final byte SECTION_MODE_UNIFORM = 0;
    private static final byte SECTION_MODE_PALETTED_BYTE = 1;
    private static final byte SECTION_MODE_PALETTED_SHORT = 2;

    private static final int MOVE_MAX_ATTEMPTS = 3;
    private static final long MOVE_RETRY_SLEEP_MS = 25L;

    private static final LZ4Factory LZ4 = initLz4Factory();

    private VlodRegionFile() {
    }

    private static LZ4Factory initLz4Factory() {
        try {
            return LZ4Factory.fastestJavaInstance();
        } catch (Throwable ignored) {
            return LZ4Factory.safeInstance();
        }
    }

    public static String regionFileName(int rx, int rz) {
        return "r." + rx + "." + rz + ".vlod";
    }

    public static int chunkSlotIndex(int chunkX, int chunkZ) {
        int localX = chunkX & (REGION_CHUNK_SIDE - 1);
        int localZ = chunkZ & (REGION_CHUNK_SIDE - 1);
        return (localZ * REGION_CHUNK_SIDE) + localX;
    }

    public static int regionCoord(int chunkCoord) {
        return Math.floorDiv(chunkCoord, REGION_CHUNK_SIDE);
    }

    /**
     * Reads only the 1024-slot TOC bitmap from {@code path} into a lock-free 16-long atomic bitset.
     */
    public static AtomicLongArray readOccupiedSlotsAtomic(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        AtomicLongArray occupied = new AtomicLongArray(TOC_ENTRIES >>> 6);
        if (!Files.exists(path)) {
            return occupied;
        }
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            ParsedRegionHeader header = readAndValidateHeader(channel, fileSize, path, null);
            if (header == null) {
                return occupied;
            }
            ByteBuffer toc = ByteBuffer.wrap(header.tocBytes).order(ByteOrder.BIG_ENDIAN);
            for (int slot = 0; slot < TOC_ENTRIES; slot++) {
                int entryOff = slot * TOC_ENTRY_BYTES;
                int compressedLen = toc.getInt(entryOff + 4);
                if (compressedLen != 0) {
                    int wordIdx = slot >>> 6;
                    occupied.set(wordIdx, occupied.get(wordIdx) | (1L << (slot & 63)));
                }
            }
        }
        return occupied;
    }

    /**
     * Reads only the 1024-slot TOC bitmap from {@code path} without decompressing any chunk payloads.
     */
    public static BitSet readOccupiedSlots(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        BitSet occupied = new BitSet(TOC_ENTRIES);
        if (!Files.exists(path)) {
            return occupied;
        }
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            ParsedRegionHeader header = readAndValidateHeader(channel, fileSize, path, null);
            if (header == null) {
                return occupied;
            }
            ByteBuffer toc = ByteBuffer.wrap(header.tocBytes).order(ByteOrder.BIG_ENDIAN);
            for (int slot = 0; slot < TOC_ENTRIES; slot++) {
                int entryOff = slot * TOC_ENTRY_BYTES;
                int compressedLen = toc.getInt(entryOff + 4);
                if (compressedLen != 0) {
                    occupied.set(slot);
                }
            }
        }
        return occupied;
    }

    /**
     * Reads all valid chunks from a {@code .vlod} region file, discarding corrupted chunks while preserving valid siblings.
     */
    public static Map<Integer, VoxelChunkSnapshot> readAllChunks(
            Path path,
            int regionX,
            int regionZ,
            Consumer<String> warningLogger) throws IOException {
        Objects.requireNonNull(path, "path");
        Map<Integer, VoxelChunkSnapshot> result = new HashMap<>();
        if (!Files.exists(path)) {
            return result;
        }

        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            ParsedRegionHeader header = readAndValidateHeader(channel, fileSize, path, warningLogger);
            if (header == null) {
                return result;
            }
            for (int slot = 0; slot < TOC_ENTRIES; slot++) {
                VoxelChunkSnapshot snapshot = readSlotSnapshot(channel, fileSize, header, regionX, regionZ, slot, path, warningLogger);
                if (snapshot != null) {
                    result.put(slot, snapshot);
                }
            }
        }
        return result;
    }

    /**
     * Reads and validates a region file's header, palettes, and TOC once so callers can cache it across chunk reads.
     */
    public static Optional<ParsedRegionHeader> readRegionHeader(
            Path path,
            Consumer<String> warningLogger) throws IOException {
        Objects.requireNonNull(path, "path");
        if (!Files.exists(path)) {
            return Optional.empty();
        }
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            return Optional.ofNullable(readAndValidateHeader(channel, fileSize, path, warningLogger));
        }
    }

    /**
     * Reads a single chunk using a previously validated {@link ParsedRegionHeader}, skipping redundant header/TOC CRC32
     * and UTF-8 palette decoding.
     */
    public static Optional<VoxelChunkSnapshot> readSingleChunkCached(
            Path path,
            ParsedRegionHeader header,
            int chunkX,
            int chunkZ,
            Consumer<String> warningLogger) throws IOException {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(header, "header");
        if (!Files.exists(path)) {
            return Optional.empty();
        }
        int rx = regionCoord(chunkX);
        int rz = regionCoord(chunkZ);
        int slot = chunkSlotIndex(chunkX, chunkZ);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            return Optional.ofNullable(
                    readSlotSnapshot(channel, fileSize, header, rx, rz, slot, path, warningLogger));
        }
    }

    /**
     * Reads a single chunk from {@code path}, returning {@link Optional#empty()} if absent, legacy v1, or corrupt.
     */
    public static Optional<VoxelChunkSnapshot> readSingleChunk(
            Path path,
            int chunkX,
            int chunkZ,
            Consumer<String> warningLogger) throws IOException {
        Objects.requireNonNull(path, "path");
        if (!Files.exists(path)) {
            return Optional.empty();
        }

        int rx = regionCoord(chunkX);
        int rz = regionCoord(chunkZ);
        int slot = chunkSlotIndex(chunkX, chunkZ);

        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            ParsedRegionHeader header = readAndValidateHeader(channel, fileSize, path, warningLogger);
            if (header == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(
                    readSlotSnapshot(channel, fileSize, header, rx, rz, slot, path, warningLogger));
        }
    }

    public record HeaderAndChunk(ParsedRegionHeader header, Optional<VoxelChunkSnapshot> chunk) {
    }

    /**
     * Reads and validates header AND extracts one target chunk in a single {@code FileChannel} open (avoids double open on cache miss).
     */
    public static Optional<HeaderAndChunk> readRegionHeaderAndChunk(
            Path path,
            int chunkX,
            int chunkZ,
            Consumer<String> warningLogger) throws IOException {
        Objects.requireNonNull(path, "path");
        if (!Files.exists(path)) {
            return Optional.empty();
        }
        int rx = regionCoord(chunkX);
        int rz = regionCoord(chunkZ);
        int slot = chunkSlotIndex(chunkX, chunkZ);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            long fileSize = channel.size();
            ParsedRegionHeader header = readAndValidateHeader(channel, fileSize, path, warningLogger);
            if (header == null) {
                return Optional.empty();
            }
            VoxelChunkSnapshot snap = readSlotSnapshot(channel, fileSize, header, rx, rz, slot, path, warningLogger);
            return Optional.of(new HeaderAndChunk(header, Optional.ofNullable(snap)));
        }
    }

    /**
     * Incrementally patches an existing {@code .vlod} region file with {@code overlay} chunks: preserves existing region
     * palette IDs (appending only new keys), copies unchanged chunks' raw LZ4-compressed blobs verbatim without
     * decompression/re-encoding, and writes atomically via a buffered {@code .tmp} file.
     * Falls back cleanly to {@link #writeRegion} if the file does not exist or its header is invalid.
     */
    public static void patchRegion(
            Path targetPath,
            Map<Integer, VoxelChunkSnapshot> overlay,
            Consumer<String> warningLogger) throws IOException {
        Objects.requireNonNull(targetPath, "targetPath");
        Objects.requireNonNull(overlay, "overlay");
        if (!Files.exists(targetPath)) {
            writeRegion(targetPath, overlay, warningLogger);
            return;
        }
        Path tmpPath = targetPath.resolveSibling(targetPath.getFileName().toString() + ".tmp");
        Map<Integer, VoxelChunkSnapshot> fallbackFullWrite = null;
        boolean patchedIntoTmp = false;
        try {
            try (FileChannel existingChannel = FileChannel.open(targetPath, StandardOpenOption.READ)) {
                long existingFileSize = existingChannel.size();
                ParsedRegionHeader existingHeader = readAndValidateHeader(existingChannel, existingFileSize, targetPath, warningLogger);
                if (existingHeader == null) {
                    fallbackFullWrite = overlay;
                } else {
                    // Start from existing palettes so all unchanged slots keep exact palette IDs with zero re-encoding!
                    CanonicalPalette regionBlocks = CanonicalPalette.forBlocks("minecraft:air", warningLogger);
                    CanonicalPalette regionBiomes = CanonicalPalette.forBiomes("minecraft:plains", warningLogger);
                    for (String k : existingHeader.blockPalette().snapshotKeysArray()) {
                        regionBlocks.getOrRegister(k);
                    }
                    for (String k : existingHeader.biomePalette().snapshotKeysArray()) {
                        regionBiomes.getOrRegister(k);
                    }
                    IdentityHashMap<CanonicalPalette, int[]> blockMaps = new IdentityHashMap<>(8);
                    IdentityHashMap<CanonicalPalette, int[]> biomeMaps = new IdentityHashMap<>(8);
                    for (VoxelChunkSnapshot snap : overlay.values()) {
                        if (snap == null) {
                            continue;
                        }
                        blockMaps.computeIfAbsent(snap.blockPalette(), p -> buildPaletteMap(p, regionBlocks));
                        biomeMaps.computeIfAbsent(snap.biomePalette(), p -> buildPaletteMap(p, regionBiomes));
                    }
                    // If appending overlay overflowed a palette, fall back to full compaction so dead keys can be reclaimed
                    if (regionBlocks.hasOverflowed() || regionBiomes.hasOverflowed()) {
                        int regionX = 0;
                        int regionZ = 0;
                        for (VoxelChunkSnapshot snap : overlay.values()) {
                            if (snap != null) {
                                regionX = regionCoord(snap.chunkX());
                                regionZ = regionCoord(snap.chunkZ());
                                break;
                            }
                        }
                        Map<Integer, VoxelChunkSnapshot> merged = new HashMap<>();
                        for (int slot = 0; slot < TOC_ENTRIES; slot++) {
                            if (overlay.containsKey(slot)) {
                                continue;
                            }
                            VoxelChunkSnapshot s = readSlotSnapshot(existingChannel, existingFileSize, existingHeader, regionX, regionZ, slot, targetPath, warningLogger);
                            if (s != null) {
                                merged.put(slot, s);
                            }
                        }
                        merged.putAll(overlay);
                        fallbackFullWrite = merged;
                    } else {
                        byte[] paletteBytes = encodeSplitPalettes(regionBlocks, regionBiomes);
                        if (paletteBytes.length > MAX_PALETTE_SECTION_BYTES) {
                            throw new IOException("Palette section exceeds limit: " + paletteBytes.length);
                        }
                        long tocOffset = HEADER_BYTES + (long) paletteBytes.length;
                        long dataStart = tocOffset + TOC_TOTAL_BYTES;

                        Path parent = targetPath.getParent();
                        if (parent != null) {
                            Files.createDirectories(parent);
                        }

                        LZ4Compressor compressor = LZ4.fastCompressor();
                        CRC32 crc = new CRC32();
                        byte[] compScratch = new byte[65536];
                        byte[] copyScratch = new byte[65536];
                        ByteBuffer writeBuf = ByteBuffer.allocate(131072);
                        ByteBuffer oldToc = ByteBuffer.wrap(existingHeader.tocBytes()).order(ByteOrder.BIG_ENDIAN);
                        ByteBuffer newToc = ByteBuffer.allocate(TOC_TOTAL_BYTES).order(ByteOrder.BIG_ENDIAN);
                        long currentDataOffset = dataStart;

                        try (FileChannel out = FileChannel.open(
                                tmpPath,
                                StandardOpenOption.CREATE,
                                StandardOpenOption.TRUNCATE_EXISTING,
                                StandardOpenOption.WRITE)) {
                            // Reserve header + palette + TOC space at front; stream payloads directly at dataStart
                            out.position(dataStart);
                            for (int slot = 0; slot < TOC_ENTRIES; slot++) {
                                VoxelChunkSnapshot snap = overlay.get(slot);
                                if (snap != null) {
                                    int[] bMap = blockMaps.get(snap.blockPalette());
                                    int[] bioMap = biomeMaps.get(snap.biomePalette());
                                    byte[] raw = encodeChunkPayload(snap, bMap, bioMap);
                                    if (raw.length > MAX_UNCOMPRESSED_CHUNK_BYTES) {
                                        throw new IOException("Chunk payload exceeds max limit: " + raw.length);
                                    }
                                    crc.reset();
                                    crc.update(raw, 0, raw.length);
                                    int chunkCrc = (int) crc.getValue();
                                    int maxComp = compressor.maxCompressedLength(raw.length);
                                    if (compScratch.length < maxComp) {
                                        compScratch = new byte[maxComp];
                                    }
                                    int compLen = compressor.compress(raw, 0, raw.length, compScratch, 0, maxComp);
                                    if (currentDataOffset + compLen > 0xFFFFFFFFL) {
                                        throw new IOException("Region file exceeds 4 GiB uint32 offset space");
                                    }
                                    newToc.putInt((int) currentDataOffset);
                                    newToc.putInt(compLen);
                                    newToc.putInt(raw.length);
                                    newToc.putInt(chunkCrc);
                                    writeBuffered(out, writeBuf, compScratch, 0, compLen);
                                    currentDataOffset += compLen;
                                } else {
                                    int entryOff = slot * TOC_ENTRY_BYTES;
                                    long oldOffset = Integer.toUnsignedLong(oldToc.getInt(entryOff));
                                    long oldCompLen = Integer.toUnsignedLong(oldToc.getInt(entryOff + 4));
                                    long oldUncompLen = Integer.toUnsignedLong(oldToc.getInt(entryOff + 8));
                                    int oldCrc = oldToc.getInt(entryOff + 12);
                                    if (oldCompLen == 0L
                                            || oldUncompLen == 0L
                                            || oldUncompLen > MAX_UNCOMPRESSED_CHUNK_BYTES
                                            || oldOffset < existingHeader.dataStartOffset()
                                            || oldOffset + oldCompLen > existingFileSize
                                            || oldCompLen > Integer.MAX_VALUE) {
                                        newToc.putInt(0);
                                        newToc.putInt(0);
                                        newToc.putInt(0);
                                        newToc.putInt(0);
                                        continue;
                                    }
                                    int compLen = (int) oldCompLen;
                                    if (currentDataOffset + compLen > 0xFFFFFFFFL) {
                                        throw new IOException("Region file exceeds 4 GiB uint32 offset space");
                                    }
                                    if (copyScratch.length < compLen) {
                                        copyScratch = new byte[compLen];
                                    }
                                    if (!readFully(existingChannel, oldOffset, ByteBuffer.wrap(copyScratch, 0, compLen))) {
                                        newToc.putInt(0);
                                        newToc.putInt(0);
                                        newToc.putInt(0);
                                        newToc.putInt(0);
                                        continue;
                                    }
                                    newToc.putInt((int) currentDataOffset);
                                    newToc.putInt(compLen);
                                    newToc.putInt((int) oldUncompLen);
                                    newToc.putInt(oldCrc);
                                    writeBuffered(out, writeBuf, copyScratch, 0, compLen);
                                    currentDataOffset += compLen;
                                }
                            }
                            flushWriteBuffer(out, writeBuf);
                            writeHeaderPaletteAndToc(out, paletteBytes, tocOffset, newToc.array(), crc);
                            patchedIntoTmp = true;
                        }
                    }
                }
            }
            // existingChannel is now cleanly closed BEFORE replacing targetPath (Windows NTFS safe!)
            if (fallbackFullWrite != null) {
                writeRegion(targetPath, fallbackFullWrite, warningLogger);
            } else if (patchedIntoTmp) {
                moveWithWindowsRetry(tmpPath, targetPath);
            }
        } finally {
            try {
                Files.deleteIfExists(tmpPath);
            } catch (IOException ignored) {
                // Best-effort temp cleanup
            }
        }
    }

    /**
     * Atomically writes {@code chunksBySlot} (remapping per-snapshot palettes into unified region palettes) via
     * buffered {@code .tmp} write + {@code ATOMIC_MOVE}.
     */
    public static void writeRegion(
            Path targetPath,
            Map<Integer, VoxelChunkSnapshot> chunksBySlot,
            Consumer<String> warningLogger) throws IOException {
        Objects.requireNonNull(targetPath, "targetPath");
        Objects.requireNonNull(chunksBySlot, "chunksBySlot");

        Path parent = targetPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        CanonicalPalette regionBlocks = CanonicalPalette.forBlocks("minecraft:air", warningLogger);
        CanonicalPalette regionBiomes = CanonicalPalette.forBiomes("minecraft:plains", warningLogger);

        // Cache palette remappings by identity so chunks sharing the same CanonicalPalette are mapped once instead of 1024x!
        IdentityHashMap<CanonicalPalette, int[]> blockMaps = new IdentityHashMap<>(8);
        IdentityHashMap<CanonicalPalette, int[]> biomeMaps = new IdentityHashMap<>(8);
        for (VoxelChunkSnapshot snap : chunksBySlot.values()) {
            if (snap == null) {
                continue;
            }
            blockMaps.computeIfAbsent(snap.blockPalette(), p -> buildPaletteMap(p, regionBlocks));
            biomeMaps.computeIfAbsent(snap.biomePalette(), p -> buildPaletteMap(p, regionBiomes));
        }

        byte[] paletteBytes = encodeSplitPalettes(regionBlocks, regionBiomes);
        if (paletteBytes.length > MAX_PALETTE_SECTION_BYTES) {
            throw new IOException("Palette section exceeds limit: " + paletteBytes.length);
        }
        long tocOffset = HEADER_BYTES + (long) paletteBytes.length;
        long dataStart = tocOffset + TOC_TOTAL_BYTES;

        LZ4Compressor compressor = LZ4.fastCompressor();
        CRC32 crc = new CRC32();
        byte[] compScratch = new byte[65536];
        ByteBuffer writeBuf = ByteBuffer.allocate(131072);
        ByteBuffer tocBuffer = ByteBuffer.allocate(TOC_TOTAL_BYTES).order(ByteOrder.BIG_ENDIAN);
        long currentDataOffset = dataStart;

        Path tmpPath = targetPath.resolveSibling(targetPath.getFileName().toString() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(
                    tmpPath,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE)) {
                channel.position(dataStart);
                for (int slot = 0; slot < TOC_ENTRIES; slot++) {
                    VoxelChunkSnapshot snap = chunksBySlot.get(slot);
                    if (snap == null) {
                        tocBuffer.putInt(0);
                        tocBuffer.putInt(0);
                        tocBuffer.putInt(0);
                        tocBuffer.putInt(0);
                        continue;
                    }

                    int[] bMap = blockMaps.get(snap.blockPalette());
                    int[] bioMap = biomeMaps.get(snap.biomePalette());
                    byte[] raw = encodeChunkPayload(snap, bMap, bioMap);
                    if (raw.length > MAX_UNCOMPRESSED_CHUNK_BYTES) {
                        throw new IOException("Chunk payload exceeds max limit: " + raw.length);
                    }
                    crc.reset();
                    crc.update(raw, 0, raw.length);
                    int chunkCrc = (int) crc.getValue();
                    int maxComp = compressor.maxCompressedLength(raw.length);
                    if (compScratch.length < maxComp) {
                        compScratch = new byte[maxComp];
                    }
                    int compLen = compressor.compress(raw, 0, raw.length, compScratch, 0, maxComp);

                    if (currentDataOffset + compLen > 0xFFFFFFFFL) {
                        throw new IOException("Region file exceeds 4 GiB uint32 offset space");
                    }

                    tocBuffer.putInt((int) currentDataOffset);
                    tocBuffer.putInt(compLen);
                    tocBuffer.putInt(raw.length);
                    tocBuffer.putInt(chunkCrc);
                    writeBuffered(channel, writeBuf, compScratch, 0, compLen);
                    currentDataOffset += compLen;
                }
                flushWriteBuffer(channel, writeBuf);
                writeHeaderPaletteAndToc(channel, paletteBytes, tocOffset, tocBuffer.array(), crc);
            }
            moveWithWindowsRetry(tmpPath, targetPath);
        } finally {
            try {
                Files.deleteIfExists(tmpPath);
            } catch (IOException ignored) {
                // Best-effort temp cleanup
            }
        }
    }

    private static void writeHeaderPaletteAndToc(
            FileChannel channel,
            byte[] paletteBytes,
            long tocOffset,
            byte[] tocBytes,
            CRC32 crc) throws IOException {
        ByteBuffer headerPrefix = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN);
        headerPrefix.putInt(MAGIC);
        headerPrefix.putShort((short) SCHEMA_VERSION);
        headerPrefix.putShort((short) 0);
        headerPrefix.putInt(paletteBytes.length);
        headerPrefix.putInt((int) tocOffset);
        byte[] prefixBytes = headerPrefix.array();

        crc.reset();
        crc.update(prefixBytes);
        crc.update(paletteBytes);
        crc.update(tocBytes);
        int headerCrcVal = (int) crc.getValue();

        ByteBuffer fullHeader = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
        fullHeader.put(prefixBytes);
        fullHeader.putInt(headerCrcVal);
        fullHeader.flip();

        channel.position(0L);
        writeFully(channel, fullHeader);
        writeFully(channel, ByteBuffer.wrap(paletteBytes));
        writeFully(channel, ByteBuffer.wrap(tocBytes));
    }

    private static void writeBuffered(
            FileChannel channel, ByteBuffer writeBuf, byte[] data, int off, int len) throws IOException {
        if (len <= writeBuf.remaining()) {
            writeBuf.put(data, off, len);
            return;
        }
        flushWriteBuffer(channel, writeBuf);
        if (len <= writeBuf.capacity()) {
            writeBuf.put(data, off, len);
        } else {
            writeFully(channel, ByteBuffer.wrap(data, off, len));
        }
    }

    private static void flushWriteBuffer(FileChannel channel, ByteBuffer writeBuf) throws IOException {
        if (writeBuf.position() > 0) {
            writeBuf.flip();
            writeFully(channel, writeBuf);
            writeBuf.clear();
        }
    }

    private static ParsedRegionHeader readAndValidateHeader(
            FileChannel channel,
            long fileSize,
            Path path,
            Consumer<String> warningLogger) throws IOException {
        if (fileSize < HEADER_BYTES + (long) TOC_TOTAL_BYTES) {
            warn(warningLogger, "Truncated .vlod file ignored: " + path + " (size=" + fileSize + ")");
            return null;
        }

        ByteBuffer headerBuf = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
        if (!readFully(channel, 0L, headerBuf)) {
            warn(warningLogger, "Failed reading header for " + path);
            return null;
        }
        headerBuf.flip();

        int magic = headerBuf.getInt();
        int schemaVersion = Short.toUnsignedInt(headerBuf.getShort());
        int flags = Short.toUnsignedInt(headerBuf.getShort());
        long paletteLen = Integer.toUnsignedLong(headerBuf.getInt());
        long tocOffset = Integer.toUnsignedLong(headerBuf.getInt());
        int expectedCrc = headerBuf.getInt();

        if (magic != MAGIC) {
            warn(warningLogger, "Invalid .vlod magic in " + path + ": 0x" + Integer.toHexString(magic));
            return null;
        }
        if (schemaVersion != SCHEMA_VERSION) {
            warn(warningLogger, "Unsupported .vlod schemaVersion=" + schemaVersion + " in " + path);
            return null;
        }
        if (flags != 0) {
            warn(warningLogger, "Unsupported .vlod flags=" + flags + " in " + path);
            return null;
        }
        if (paletteLen > MAX_PALETTE_SECTION_BYTES || tocOffset != HEADER_BYTES + paletteLen) {
            warn(warningLogger, "Invalid palette/TOC geometry in " + path);
            return null;
        }
        if (tocOffset + TOC_TOTAL_BYTES > fileSize) {
            warn(warningLogger, "Truncated TOC in " + path);
            return null;
        }

        byte[] paletteBytes = new byte[(int) paletteLen];
        if (!readFully(channel, HEADER_BYTES, ByteBuffer.wrap(paletteBytes))) {
            warn(warningLogger, "Failed reading palette bytes in " + path);
            return null;
        }

        byte[] tocBytes = new byte[TOC_TOTAL_BYTES];
        if (!readFully(channel, tocOffset, ByteBuffer.wrap(tocBytes))) {
            warn(warningLogger, "Failed reading TOC bytes in " + path);
            return null;
        }

        byte[] prefixBytes = new byte[16];
        headerBuf.position(0);
        headerBuf.get(prefixBytes);

        CRC32 crc = new CRC32();
        crc.update(prefixBytes);
        crc.update(paletteBytes);
        crc.update(tocBytes);
        if ((int) crc.getValue() != expectedCrc) {
            warn(warningLogger, "Header+palette+TOC CRC32 mismatch in " + path);
            return null;
        }

        CanonicalPalette blockPalette = CanonicalPalette.forBlocks("minecraft:air", warningLogger);
        CanonicalPalette biomePalette = CanonicalPalette.forBiomes("minecraft:plains", warningLogger);
        if (!decodeSplitPalettes(paletteBytes, blockPalette, biomePalette, warningLogger, path)) {
            return null;
        }

        return new ParsedRegionHeader(blockPalette, biomePalette, tocBytes, tocOffset + TOC_TOTAL_BYTES);
    }

    private static VoxelChunkSnapshot readSlotSnapshot(
            FileChannel channel,
            long fileSize,
            ParsedRegionHeader header,
            int regionX,
            int regionZ,
            int slot,
            Path path,
            Consumer<String> warningLogger) throws IOException {
        ByteBuffer toc = ByteBuffer.wrap(header.tocBytes, slot * TOC_ENTRY_BYTES, TOC_ENTRY_BYTES)
                .order(ByteOrder.BIG_ENDIAN);
        long dataOffset = Integer.toUnsignedLong(toc.getInt());
        long compressedLen = Integer.toUnsignedLong(toc.getInt());
        long uncompressedLen = Integer.toUnsignedLong(toc.getInt());
        int expectedCrc = toc.getInt();

        if (compressedLen == 0L) {
            return null;
        }
        if (uncompressedLen == 0L || uncompressedLen > MAX_UNCOMPRESSED_CHUNK_BYTES) {
            warn(warningLogger, "Rejecting forged uncompressedLen=" + uncompressedLen + " slot=" + slot + " in " + path);
            return null;
        }
        if (dataOffset < header.dataStartOffset || dataOffset + compressedLen > fileSize || compressedLen > Integer.MAX_VALUE) {
            warn(warningLogger, "Invalid chunk slice bounds slot=" + slot + " in " + path);
            return null;
        }

        byte[] compressed = new byte[(int) compressedLen];
        if (!readFully(channel, dataOffset, ByteBuffer.wrap(compressed))) {
            warn(warningLogger, "Truncated chunk payload slot=" + slot + " in " + path);
            return null;
        }

        byte[] uncompressed = new byte[(int) uncompressedLen];
        try {
            LZ4FastDecompressor decompressor = LZ4.fastDecompressor();
            int read = decompressor.decompress(compressed, 0, uncompressed, 0, (int) uncompressedLen);
            if (read != (int) compressedLen) {
                warn(warningLogger, "LZ4 compressed length mismatch slot=" + slot + " in " + path);
                return null;
            }
        } catch (RuntimeException ex) {
            warn(warningLogger, "LZ4 decompression failure slot=" + slot + " in " + path + ": " + ex.getMessage());
            return null;
        }

        if (crc32(uncompressed, 0, uncompressed.length) != expectedCrc) {
            warn(warningLogger, "Chunk CRC32 mismatch slot=" + slot + " in " + path);
            return null;
        }

        int localX = slot & (REGION_CHUNK_SIDE - 1);
        int localZ = slot >>> 5;
        int chunkX = (regionX * REGION_CHUNK_SIDE) + localX;
        int chunkZ = (regionZ * REGION_CHUNK_SIDE) + localZ;
        return decodeChunkPayload(chunkX, chunkZ, uncompressed, header.blockPalette, header.biomePalette, warningLogger, path, slot);
    }

    private static byte[] encodeSplitPalettes(CanonicalPalette blocks, CanonicalPalette biomes) throws IOException {
        String[] blockKeys = blocks.snapshotKeysArray();
        String[] biomeKeys = biomes.snapshotKeysArray();
        if (blockKeys.length > CanonicalPalette.MAX_ENTRIES || biomeKeys.length > CanonicalPalette.MAX_ENTRIES) {
            throw new IOException("Palette size exceeds uint16 cap");
        }

        int totalSize = 4;
        byte[][] blockUtf8 = new byte[blockKeys.length][];
        for (int i = 0; i < blockKeys.length; i++) {
            blockUtf8[i] = blockKeys[i].getBytes(StandardCharsets.UTF_8);
            if (blockUtf8[i].length > 65_535) {
                throw new IOException("Palette key UTF-8 length exceeds 65535");
            }
            totalSize += 2 + blockUtf8[i].length;
        }
        byte[][] biomeUtf8 = new byte[biomeKeys.length][];
        for (int i = 0; i < biomeKeys.length; i++) {
            biomeUtf8[i] = biomeKeys[i].getBytes(StandardCharsets.UTF_8);
            if (biomeUtf8[i].length > 65_535) {
                throw new IOException("Palette key UTF-8 length exceeds 65535");
            }
            totalSize += 2 + biomeUtf8[i].length;
        }

        ByteBuffer buf = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN);
        buf.putShort((short) blockKeys.length);
        for (byte[] entry : blockUtf8) {
            buf.putShort((short) entry.length);
            buf.put(entry);
        }
        buf.putShort((short) biomeKeys.length);
        for (byte[] entry : biomeUtf8) {
            buf.putShort((short) entry.length);
            buf.put(entry);
        }
        return buf.array();
    }

    private static boolean decodeSplitPalettes(
            byte[] paletteBytes,
            CanonicalPalette blocks,
            CanonicalPalette biomes,
            Consumer<String> warningLogger,
            Path path) {
        ByteBuffer buf = ByteBuffer.wrap(paletteBytes).order(ByteOrder.BIG_ENDIAN);
        if (!readSinglePalette(buf, blocks, warningLogger, path)) {
            return false;
        }
        if (!readSinglePalette(buf, biomes, warningLogger, path)) {
            return false;
        }
        if (buf.hasRemaining()) {
            warn(warningLogger, "Trailing bytes in palette section of " + path);
            return false;
        }
        return true;
    }

    private static boolean readSinglePalette(
            ByteBuffer buf,
            CanonicalPalette target,
            Consumer<String> warningLogger,
            Path path) {
        if (buf.remaining() < 2) {
            warn(warningLogger, "Truncated palette count in " + path);
            return false;
        }
        int count = Short.toUnsignedInt(buf.getShort());
        if (count > CanonicalPalette.MAX_ENTRIES) {
            warn(warningLogger, "Palette count exceeds 65535 in " + path);
            return false;
        }
        for (int i = 0; i < count; i++) {
            if (buf.remaining() < 2) {
                warn(warningLogger, "Truncated palette entry length in " + path);
                return false;
            }
            int len = Short.toUnsignedInt(buf.getShort());
            if (buf.remaining() < len) {
                warn(warningLogger, "Truncated palette string in " + path);
                return false;
            }
            int strPos = buf.position();
            buf.position(strPos + len);
            target.getOrRegister(new String(buf.array(), buf.arrayOffset() + strPos, len, StandardCharsets.UTF_8));
        }
        return true;
    }

    private static byte[] encodeChunkPayload(
            VoxelChunkSnapshot snap,
            int[] blockMap,
            int[] biomeMap) {

        int nonEmptyCount = snap.nonEmptySectionCount();
        int sectionCount = snap.sectionCount();

        // Pre-compute exact/tight byte capacity (uniform=7B, paletted=5+4*P+4096B) -> ~10x smaller temporary buffers!
        int estimatedBytes = 8;
        boolean hasPalettedSection = false;
        for (int si = 0; si < sectionCount; si++) {
            VoxelSection sec = snap.section(si);
            if (sec.isEmpty()) {
                continue;
            }
            if (sec.isUniform()) {
                estimatedBytes += 7;
            } else if (sec.isPaletted()) {
                estimatedBytes += 5 + (sec.paletteSize() * 4) + VoxelSection.VOLUME;
                hasPalettedSection = true;
            } else {
                estimatedBytes += 5 + (VoxelSection.VOLUME * 6);
            }
        }

        byte[] rawBacking = new byte[estimatedBytes];
        ByteBuffer buf = ByteBuffer.wrap(rawBacking).order(ByteOrder.BIG_ENDIAN);
        buf.putInt(snap.minSectionY());
        buf.putShort((short) sectionCount);
        buf.putShort((short) nonEmptyCount);

        byte[] directByteIndices = hasPalettedSection ? new byte[VoxelSection.VOLUME] : null;
        Int2IntOpenHashMap localMap = null;
        int[] localPalette = null;
        short[] localIndices = null;

        for (int si = 0; si < sectionCount; si++) {
            VoxelSection sec = snap.section(si);
            if (sec.isEmpty()) {
                continue;
            }
            buf.putShort((short) si);
            if (sec.isUniform()) {
                buf.put(SECTION_MODE_UNIFORM);
                buf.putInt(remapVoxel(sec.uniformValue(), blockMap, biomeMap));
                continue;
            }
            if (sec.isPaletted()) {
                int localCount = sec.paletteSize();
                buf.put(SECTION_MODE_PALETTED_BYTE);
                buf.putShort((short) localCount);
                for (int i = 0; i < localCount; i++) {
                    buf.putInt(remapVoxel(sec.paletteEntry(i), blockMap, biomeMap));
                }
                sec.copyPaletteIndicesBytes(directByteIndices);
                buf.put(directByteIndices, 0, VoxelSection.VOLUME);
                continue;
            }

            if (localMap == null) {
                localMap = new Int2IntOpenHashMap(256);
                localMap.defaultReturnValue(-1);
                localPalette = new int[VoxelSection.VOLUME];
                localIndices = new short[VoxelSection.VOLUME];
            } else {
                localMap.clear();
            }
            int localCount = 0;
            for (int idx = 0; idx < VoxelSection.VOLUME; idx++) {
                int remapped = remapVoxel(sec.getByIndex(idx), blockMap, biomeMap);
                int localId = localMap.get(remapped);
                if (localId < 0) {
                    localId = localCount++;
                    localPalette[localId] = remapped;
                    localMap.put(remapped, localId);
                }
                localIndices[idx] = (short) localId;
            }

            if (localCount <= 256) {
                buf.put(SECTION_MODE_PALETTED_BYTE);
                buf.putShort((short) localCount);
                for (int i = 0; i < localCount; i++) {
                    buf.putInt(localPalette[i]);
                }
                for (int idx = 0; idx < VoxelSection.VOLUME; idx++) {
                    buf.put((byte) localIndices[idx]);
                }
            } else {
                buf.put(SECTION_MODE_PALETTED_SHORT);
                buf.putShort((short) localCount);
                for (int i = 0; i < localCount; i++) {
                    buf.putInt(localPalette[i]);
                }
                for (int idx = 0; idx < VoxelSection.VOLUME; idx++) {
                    buf.putShort(localIndices[idx]);
                }
            }
        }

        int written = buf.position();
        if (written == rawBacking.length) {
            return rawBacking;
        }
        return Arrays.copyOf(rawBacking, written);
    }

    private static VoxelChunkSnapshot decodeChunkPayload(
            int chunkX,
            int chunkZ,
            byte[] payload,
            CanonicalPalette blockPalette,
            CanonicalPalette biomePalette,
            Consumer<String> warningLogger,
            Path path,
            int slot) {
        ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);
        if (buf.remaining() < 8) {
            warn(warningLogger, "Truncated v2 chunk header slot=" + slot + " in " + path);
            return null;
        }
        int minSectionY = buf.getInt();
        int sectionCount = Short.toUnsignedInt(buf.getShort());
        int nonEmptyCount = Short.toUnsignedInt(buf.getShort());
        if (sectionCount == 0 || sectionCount > 64 || nonEmptyCount > sectionCount) {
            warn(warningLogger, "Invalid v2 section counts slot=" + slot + " in " + path);
            return null;
        }

        VoxelSection[] sections = new VoxelSection[sectionCount];
        Arrays.fill(sections, VoxelSection.EMPTY);

        for (int n = 0; n < nonEmptyCount; n++) {
            if (buf.remaining() < 3) {
                warn(warningLogger, "Truncated v2 section header slot=" + slot + " in " + path);
                return null;
            }
            int secIdx = Short.toUnsignedInt(buf.getShort());
            byte mode = buf.get();
            if (secIdx >= sectionCount) {
                warn(warningLogger, "Out-of-bounds secIdx=" + secIdx + " slot=" + slot + " in " + path);
                return null;
            }

            if (mode == SECTION_MODE_UNIFORM) {
                if (buf.remaining() < 4) {
                    warn(warningLogger, "Truncated uniform voxel slot=" + slot + " in " + path);
                    return null;
                }
                int voxel = buf.getInt();
                if (!validateVoxel(voxel, blockPalette, biomePalette)) {
                    warn(warningLogger, "Corrupt uniform voxel palette ref slot=" + slot + " in " + path);
                    return null;
                }
                sections[secIdx] = VoxelSection.ofUniform(voxel);
            } else if (mode == SECTION_MODE_PALETTED_BYTE || mode == SECTION_MODE_PALETTED_SHORT) {
                if (buf.remaining() < 2) {
                    warn(warningLogger, "Truncated local palette count slot=" + slot + " in " + path);
                    return null;
                }
                int localCount = Short.toUnsignedInt(buf.getShort());
                int maxLocal = (mode == SECTION_MODE_PALETTED_BYTE) ? 256 : VoxelSection.VOLUME;
                int indexBytes = (mode == SECTION_MODE_PALETTED_BYTE) ? VoxelSection.VOLUME : VoxelSection.VOLUME * 2;
                if (localCount == 0 || localCount > maxLocal
                        || buf.remaining() < (localCount * 4L) + indexBytes) {
                    warn(warningLogger, "Invalid paletted section length slot=" + slot + " in " + path);
                    return null;
                }
                int[] localPalette = new int[localCount];
                for (int i = 0; i < localCount; i++) {
                    int voxel = buf.getInt();
                    if (!validateVoxel(voxel, blockPalette, biomePalette)) {
                        warn(warningLogger, "Corrupt paletted voxel ref slot=" + slot + " in " + path);
                        return null;
                    }
                    localPalette[i] = voxel;
                }
                if (mode == SECTION_MODE_PALETTED_BYTE) {
                    byte[] rawIdx = new byte[VoxelSection.VOLUME];
                    buf.get(rawIdx);
                    for (int idx = 0; idx < VoxelSection.VOLUME; idx++) {
                        if ((rawIdx[idx] & 0xFF) >= localCount) {
                            warn(warningLogger, "Out-of-bounds local byte index slot=" + slot + " in " + path);
                            return null;
                        }
                    }
                    sections[secIdx] = VoxelSection.ofPalettedBytes(localPalette, rawIdx, true);
                } else {
                    int[] voxels = new int[VoxelSection.VOLUME];
                    for (int idx = 0; idx < VoxelSection.VOLUME; idx++) {
                        int id = Short.toUnsignedInt(buf.getShort());
                        if (id >= localCount) {
                            warn(warningLogger, "Out-of-bounds local short index slot=" + slot + " in " + path);
                            return null;
                        }
                        voxels[idx] = localPalette[id];
                    }
                    sections[secIdx] = VoxelSection.of(voxels);
                }
            } else {
                warn(warningLogger, "Unknown v2 section mode=" + mode + " slot=" + slot + " in " + path);
                return null;
            }
        }

        if (buf.hasRemaining()) {
            warn(warningLogger, "Trailing bytes in v2 chunk payload slot=" + slot + " in " + path);
            return null;
        }
        return new VoxelChunkSnapshot(chunkX, chunkZ, minSectionY, sectionCount, blockPalette, biomePalette, sections);
    }

    private static boolean validateVoxel(int voxel, CanonicalPalette blocks, CanonicalPalette biomes) {
        if (VoxelSection.isAir(voxel)) {
            return true;
        }
        return VoxelSection.blockId(voxel) < blocks.size() && VoxelSection.biomeId(voxel) < biomes.size();
    }

    private static int[] buildPaletteMap(CanonicalPalette source, CanonicalPalette target) {
        int count = source.size();
        int[] map = new int[count];
        for (int i = 0; i < count; i++) {
            map[i] = target.getOrRegister(source.getKey(i));
        }
        return map;
    }

    private static int remapVoxel(int voxel, int[] blockMap, int[] biomeMap) {
        return VoxelSection.remapSingleVoxel(voxel, blockMap, biomeMap);
    }

    private static void moveWithWindowsRetry(Path src, Path dst) throws IOException {
        IOException lastEx = null;
        boolean atomicSupported = true;
        for (int attempt = 1; attempt <= MOVE_MAX_ATTEMPTS; attempt++) {
            try {
                if (atomicSupported) {
                    Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (AtomicMoveNotSupportedException ex) {
                atomicSupported = false;
                try {
                    Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
                    return;
                } catch (FileSystemException fse) {
                    lastEx = fse;
                    if (attempt == MOVE_MAX_ATTEMPTS) {
                        throw fse;
                    }
                    try {
                        Thread.sleep(MOVE_RETRY_SLEEP_MS * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw fse;
                    }
                }
            } catch (FileSystemException ex) {
                lastEx = ex;
                if (attempt == MOVE_MAX_ATTEMPTS) {
                    throw ex;
                }
                try {
                    Thread.sleep(MOVE_RETRY_SLEEP_MS * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
        if (lastEx != null) {
            throw lastEx;
        }
    }

    private static void writeFully(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private static boolean readFully(FileChannel channel, long offset, ByteBuffer buffer) throws IOException {
        long pos = offset;
        while (buffer.hasRemaining()) {
            int n = channel.read(buffer, pos);
            if (n < 0) {
                return false;
            }
            pos += n;
        }
        return true;
    }

    private static int crc32(byte[] data, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, offset, length);
        return (int) crc.getValue();
    }

    private static void warn(Consumer<String> logger, String msg) {
        if (logger != null) {
            logger.accept(msg);
        }
    }

    public record ParsedRegionHeader(
            CanonicalPalette blockPalette,
            CanonicalPalette biomePalette,
            byte[] tocBytes,
            long dataStartOffset) {
    }
}
