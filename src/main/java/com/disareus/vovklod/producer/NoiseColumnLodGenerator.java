package com.disareus.vovklod.producer;

import com.disareus.vovklod.core.mesh.VoxelGreedyMesher;
import com.disareus.vovklod.core.model.CanonicalPalette;
import com.disareus.vovklod.core.model.VoxelChunkSnapshot;
import com.disareus.vovklod.core.model.VoxelSection;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;

/**
 * Ultra-fast off-server 3D LOD terrain synthesizer.
 *
 * <p>For noise-based generators (vanilla Overworld, Terralith, Tectonic, Lithostitched, etc.), evaluates
 * {@link NoiseRouter#finalDensity()} directly with a coarse-to-fine vertical binary search across a shared
 * tile-level anchor grid ({@code 5x5} or {@code 9x9} anchors per {@code 4x4}-chunk tile), then bilinearly
 * interpolates smooth terrain slopes and floating islands across all missing chunks in the tile.
 */
public final class NoiseColumnLodGenerator {
    private static final String[] BADLANDS_BANDS = {
            "minecraft:terracotta",
            "minecraft:orange_terracotta",
            "minecraft:yellow_terracotta",
            "minecraft:red_terracotta",
            "minecraft:white_terracotta",
            "minecraft:brown_terracotta"
    };

    private static final int SKY_ISLAND_CHECK_ABOVE_SEA = 36;
    private static final int SKY_ISLAND_PROBE_DROP = 40;

    public record SurfaceBlocks(String topBlock, String subBlock, String waterTopBlock) {
    }

    /**
     * Biome-specific procedural tree canopy specification for fast Turbo-pass forest synthesis.
     */
    public record TreeCanopyStyle(
            String leafBlock,
            String logBlock,
            float density,
            int minHeight,
            int maxHeight,
            int radius,
            boolean conical,
            boolean snowyTop,
            int maxTreeY) {
    }

    private record ProceduralTree(
            int lx,
            int baseY,
            int lz,
            int topY,
            int biomeId,
            TreeCanopyStyle style) {
    }

    /**
     * Terrain column summary sampled at a single tile-grid anchor point.
     */
    public record AnchorSample(int groundY, int islandBottomY, int islandTopY, String biomeKey) {
        public boolean isVoid() {
            return groundY == Integer.MIN_VALUE && islandBottomY == Integer.MIN_VALUE;
        }

        public boolean hasIsland() {
            return islandBottomY != Integer.MIN_VALUE && islandTopY >= islandBottomY;
        }
    }

    private NoiseColumnLodGenerator() {
    }

    /**
     * Classifies biome-appropriate surface, subsurface, and water-cap block IDs for a terrain column.
     */
    public static SurfaceBlocks classifySurface(String biomeKey, int worldY, int seaLevel, boolean underwater) {
        return classifySurface(biomeKey, worldY, seaLevel, underwater, 0.0f);
    }

    /**
     * Classifies biome- and slope-aware surface blocks so steep mountain cliffs naturally expose rock/sandstone
     * strata instead of vertical grass walls, and gentle high alpine ridges collect snow.
     */
    public static SurfaceBlocks classifySurface(
            String biomeKey, int worldY, int seaLevel, boolean underwater, float slopePerBlock) {
        String key = (biomeKey != null) ? biomeKey.toLowerCase(Locale.ROOT) : "minecraft:plains";
        String waterTop = (key.contains("frozen_ocean") || key.contains("frozen_river") || key.contains("deep_frozen_ocean"))
                ? "minecraft:ice"
                : "minecraft:water";

        if (underwater) {
            if (worldY >= seaLevel - 8) {
                return new SurfaceBlocks("minecraft:sand", "minecraft:sandstone", waterTop);
            }
            return new SurfaceBlocks("minecraft:gravel", "minecraft:stone", waterTop);
        }

        if (key.contains("badlands") || key.contains("mesa") || key.contains("canyon")) {
            String band = BADLANDS_BANDS[Math.floorMod(worldY, BADLANDS_BANDS.length)];
            return new SurfaceBlocks(slopePerBlock >= 1.25f ? band : "minecraft:red_sand", band, waterTop);
        }
        if (key.contains("ice_spikes")) {
            return new SurfaceBlocks("minecraft:snow_block", "minecraft:packed_ice", waterTop);
        }
        // Steep cliff walls naturally expose stone or sandstone strata instead of stretched grass/snow
        if (slopePerBlock >= 1.35f) {
            if (key.contains("desert") || key.contains("beach")) {
                return new SurfaceBlocks("minecraft:sandstone", "minecraft:sandstone", waterTop);
            }
            if ((key.contains("peaks") || key.contains("stony")) && worldY >= 120 && Math.floorMod(worldY, 7) < 2) {
                return new SurfaceBlocks("minecraft:calcite", "minecraft:stone", waterTop);
            }
            return new SurfaceBlocks("minecraft:stone", "minecraft:stone", waterTop);
        }
        if (key.contains("peaks") || key.contains("jagged")) {
            return new SurfaceBlocks("minecraft:snow_block", "minecraft:stone", waterTop);
        }
        if (key.contains("snow") || key.contains("frozen") || key.contains("ice") || key.contains("grove")
                || key.contains("alpine") || key.contains("glacial") || key.contains("tundra")) {
            return new SurfaceBlocks("minecraft:snow_block", "minecraft:dirt", waterTop);
        }
        if (key.contains("desert") || key.contains("beach")) {
            return new SurfaceBlocks("minecraft:sand", "minecraft:sandstone", waterTop);
        }
        if (key.contains("old_growth") || key.contains("redwood") || key.contains("giant")) {
            return new SurfaceBlocks("minecraft:podzol", "minecraft:dirt", waterTop);
        }
        if (key.contains("mushroom")) {
            return new SurfaceBlocks("minecraft:mycelium", "minecraft:dirt", waterTop);
        }
        if (worldY >= 138 && slopePerBlock <= 0.85f
                && !key.contains("savanna") && !key.contains("jungle") && !key.contains("swamp")) {
            return new SurfaceBlocks("minecraft:snow_block", "minecraft:stone", waterTop);
        }
        if (key.contains("stony") || worldY >= 132) {
            return new SurfaceBlocks("minecraft:stone", "minecraft:stone", waterTop);
        }
        return new SurfaceBlocks("minecraft:grass_block", "minecraft:dirt", waterTop);
    }

    /**
     * Classifies procedural Turbo-pass tree canopy style for forested biomes, or {@code null} for open/barren biomes.
     */
    public static TreeCanopyStyle classifyTreeCanopy(String biomeKey) {
        if (biomeKey == null || biomeKey.isEmpty()) {
            return null;
        }
        String key = biomeKey.toLowerCase(Locale.ROOT);
        if (key.contains("ocean") || key.contains("river") || key.contains("beach") || key.contains("desert")
                || key.contains("badlands") || key.contains("mesa") || key.contains("canyon")
                || key.contains("plains") || key.contains("meadow") || key.contains("mushroom")
                || key.contains("ice_spikes") || key.contains("stony") || key.contains("peaks")
                || key.contains("jagged") || key.contains("barren") || key.contains("wasteland")
                || key.contains("tundra") || key.contains("glacier") || key.contains("void")) {
            return null;
        }
        if (key.contains("cherry") || key.contains("sakura") || key.contains("blossom")) {
            return new TreeCanopyStyle("minecraft:cherry_leaves", "minecraft:cherry_log", 0.44f, 5, 8, 2, false, false, 146);
        }
        if (key.contains("dark_forest") || key.contains("roofed") || key.contains("spooky") || key.contains("shadow")) {
            return new TreeCanopyStyle("minecraft:dark_oak_leaves", "minecraft:dark_oak_log", 0.74f, 6, 9, 2, false, false, 134);
        }
        if (key.contains("jungle") || key.contains("bamboo") || key.contains("rainforest") || key.contains("tropical")) {
            return new TreeCanopyStyle("minecraft:jungle_leaves", "minecraft:jungle_log", 0.72f, 7, 12, 2, false, false, 134);
        }
        if (key.contains("birch") || key.contains("aspen")) {
            return new TreeCanopyStyle("minecraft:birch_leaves", "minecraft:birch_log", 0.46f, 5, 8, 2, false, false, 136);
        }
        if (key.contains("taiga") || key.contains("pine") || key.contains("spruce") || key.contains("redwood")
                || key.contains("boreal") || key.contains("grove") || key.contains("alpine") || key.contains("cedar")
                || key.contains("old_growth") || key.contains("giant")) {
            boolean snowy = key.contains("snow") || key.contains("grove") || key.contains("frozen") || key.contains("alpine");
            int maxH = (key.contains("old_growth") || key.contains("redwood") || key.contains("giant")) ? 12 : 9;
            return new TreeCanopyStyle("minecraft:spruce_leaves", "minecraft:spruce_log", 0.52f, 6, maxH, 2, true, snowy, 150);
        }
        if (key.contains("mangrove")) {
            return new TreeCanopyStyle("minecraft:mangrove_leaves", "minecraft:mangrove_log", 0.42f, 5, 8, 2, false, false, 100);
        }
        if (key.contains("swamp") || key.contains("marsh") || key.contains("bog")) {
            return new TreeCanopyStyle("minecraft:oak_leaves", "minecraft:oak_log", 0.30f, 5, 7, 2, false, false, 96);
        }
        if (key.contains("savanna") || key.contains("steppe") || key.contains("shrub")) {
            return new TreeCanopyStyle("minecraft:acacia_leaves", "minecraft:acacia_log", 0.16f, 5, 7, 2, false, false, 132);
        }
        if (key.contains("forest") || key.contains("wood") || key.contains("timber") || key.contains("orchard")
                || key.contains("autumn") || key.contains("maple") || key.contains("highland") || key.contains("hills")) {
            return new TreeCanopyStyle("minecraft:oak_leaves", "minecraft:oak_log", 0.48f, 5, 8, 2, false, false, 136);
        }
        return null;
    }

    private static float computeColumnSlopePerBlock(
            int[] colGroundY, int colsAxis, int cxIdx, int czIdx, int fillStep) {
        int g = colGroundY[czIdx * colsAxis + cxIdx];
        if (g == Integer.MIN_VALUE) {
            return 0.0f;
        }
        int maxDiff = 0;
        if (cxIdx > 0) {
            int n = colGroundY[czIdx * colsAxis + (cxIdx - 1)];
            if (n != Integer.MIN_VALUE) {
                maxDiff = Math.max(maxDiff, Math.abs(g - n));
            }
        }
        if (cxIdx + 1 < colsAxis) {
            int n = colGroundY[czIdx * colsAxis + (cxIdx + 1)];
            if (n != Integer.MIN_VALUE) {
                maxDiff = Math.max(maxDiff, Math.abs(g - n));
            }
        }
        if (czIdx > 0) {
            int n = colGroundY[(czIdx - 1) * colsAxis + cxIdx];
            if (n != Integer.MIN_VALUE) {
                maxDiff = Math.max(maxDiff, Math.abs(g - n));
            }
        }
        if (czIdx + 1 < colsAxis) {
            int n = colGroundY[(czIdx + 1) * colsAxis + cxIdx];
            if (n != Integer.MIN_VALUE) {
                maxDiff = Math.max(maxDiff, Math.abs(g - n));
            }
        }
        return maxDiff / (float) Math.max(1, fillStep);
    }

    /**
     * Bilinearly interpolates 4 integer corner heights using normalized cell coordinates {@code fx, fz in [0, 1]}.
     */
    public static int bilinearInt(int h00, int h10, int h01, int h11, float fx, float fz) {
        float top = h00 + (h10 - h00) * fx;
        float bottom = h01 + (h11 - h01) * fx;
        return Math.round(top + (bottom - top) * fz);
    }

    /**
     * Synthesizes all missing chunks of a {@code 4x4}-chunk tile in one shared anchor-grid pass.
     *
     * @param anchorStep spacing in blocks between sampled anchors ({@code 8} for {@code 9x9} or {@code 16} for {@code 5x5})
     * @param fillStep   horizontal write granularity in blocks ({@code 2} or {@code 4})
     * @param chunkMissingMask length-16 mask ({@code dz * 4 + dx}) specifying which chunks need synthesis
     * @return length-16 array containing synthesized {@link VoxelChunkSnapshot}s for requested slots, {@code null} otherwise
     */
    public static VoxelChunkSnapshot[] generateTileFast(
            ChunkGenerator generator,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            int tileX,
            int tileZ,
            int anchorStep,
            int fillStep,
            boolean[] chunkMissingMask) {
        int aStep = (anchorStep == 8 || anchorStep == 16 || anchorStep == 32) ? anchorStep : 16;
        int fStep = (fillStep == 1 || fillStep == 2 || fillStep == 4 || fillStep == 8) ? fillStep : 4;
        int minSectionY = heightAccessor.getMinSection();
        int sectionCount = heightAccessor.getSectionsCount();
        int minY = heightAccessor.getMinBuildHeight();
        int maxY = heightAccessor.getMaxBuildHeight();
        int seaLevel = generator.getSeaLevel();
        BiomeSource biomeSource = generator.getBiomeSource();

        DensityFunction finalDensity = extractFinalDensity(generator, randomState);
        int tileBlocks = VoxelGreedyMesher.TILE_BLOCK_SIDE;
        int gridSide = (tileBlocks / aStep) + 1;
        AnchorSample[] anchors = new AnchorSample[gridSide * gridSide];
        IdentityHashMap<Biome, String> biomeKeyCache = new IdentityHashMap<>(16);
        MutablePointContext ctx = new MutablePointContext();

        int baseWx = tileX * tileBlocks;
        int baseWz = tileZ * tileBlocks;

        for (int az = 0; az < gridSide; az++) {
            int wz = baseWz + az * aStep;
            int rowOff = az * gridSide;
            for (int ax = 0; ax < gridSide; ax++) {
                int wx = baseWx + ax * aStep;
                if (finalDensity != null) {
                    anchors[rowOff + ax] = sampleAnchorFromDensity(
                            finalDensity, ctx, wx, wz, minY, maxY, seaLevel, biomeSource, randomState, biomeKeyCache);
                } else {
                    anchors[rowOff + ax] = sampleAnchorFromBaseColumn(
                            generator, randomState, heightAccessor, wx, wz, minY, maxY, biomeSource, biomeKeyCache);
                }
            }
        }

        return synthesizeTileFromAnchors(
                tileX, tileZ, minSectionY, sectionCount, minY, maxY, seaLevel, aStep, fStep, anchors, chunkMissingMask);
    }

    /**
     * Pure-Java tile synthesis from pre-sampled anchor points. Collapse uniform underground sections directly
     * to {@link VoxelSection#ofUniform(int)} without allocating intermediate {@code int[4096]} arrays.
     */
    public static VoxelChunkSnapshot[] synthesizeTileFromAnchors(
            int tileX,
            int tileZ,
            int minSectionY,
            int sectionCount,
            int minY,
            int maxY,
            int seaLevel,
            int anchorStep,
            int fillStep,
            AnchorSample[] anchors,
            boolean[] chunkMissingMask) {
        int side = VoxelGreedyMesher.TILE_CHUNK_SIDE;
        int tileBlocks = VoxelGreedyMesher.TILE_BLOCK_SIDE;
        int cellsPerTile = tileBlocks / anchorStep;
        int gridSide = cellsPerTile + 1;
        int colsPerChunkAxis = 16 / fillStep;
        int colsPerChunk = colsPerChunkAxis * colsPerChunkAxis;

        VoxelChunkSnapshot[] results = new VoxelChunkSnapshot[side * side];
        int baseCx = tileX * side;
        int baseCz = tileZ * side;

        // Reusable per-tile scratch buffers + shared immutable tile palettes (16x fewer palette objects & zero-remap meshing!)
        int[] colGroundY = new int[colsPerChunk];
        int[] colIslandBot = new int[colsPerChunk];
        int[] colIslandTop = new int[colsPerChunk];
        int[] colCanopyTopY = new int[colsPerChunk];
        TreeCanopyStyle[] colCanopyStyle = new TreeCanopyStyle[colsPerChunk];
        String[] colBiomeKey = new String[colsPerChunk];
        int[] colBiomeId = new int[colsPerChunk];
        List<ProceduralTree> chunkTrees = new ArrayList<>(16);
        int[] sectionScratch = new int[VoxelSection.VOLUME];

        CanonicalPalette blockPalette = new CanonicalPalette("minecraft:air");
        CanonicalPalette biomePalette = new CanonicalPalette("minecraft:plains");
        int stoneId = blockPalette.getOrRegister("minecraft:stone");
        int deepslateId = blockPalette.getOrRegister("minecraft:deepslate");
        int waterId = blockPalette.getOrRegister("minecraft:water");

        for (int cdz = 0; cdz < side; cdz++) {
            for (int cdx = 0; cdx < side; cdx++) {
                int chunkSlot = cdz * side + cdx;
                if (chunkMissingMask != null && !chunkMissingMask[chunkSlot]) {
                    continue;
                }

                chunkTrees.clear();

                int chunkWorldX = (baseCx + cdx) << 4;
                int chunkWorldZ = (baseCz + cdz) << 4;

                int minSolidY = Integer.MAX_VALUE;
                int maxFillY = Integer.MIN_VALUE;
                int defaultBiomeId = 0;
                boolean anyVoid = false;

                int halfStep = fillStep >> 1;
                for (int czIdx = 0; czIdx < colsPerChunkAxis; czIdx++) {
                    int tzBlock = (cdz << 4) + (czIdx * fillStep) + halfStep;
                    int az = Math.min(cellsPerTile - 1, tzBlock / anchorStep);
                    float fz = (tzBlock - az * anchorStep) / (float) anchorStep;
                    int row0 = az * gridSide;
                    int row1 = (az + 1) * gridSide;

                    for (int cxIdx = 0; cxIdx < colsPerChunkAxis; cxIdx++) {
                        int txBlock = (cdx << 4) + (cxIdx * fillStep) + halfStep;
                        int ax = Math.min(cellsPerTile - 1, txBlock / anchorStep);
                        float fx = (txBlock - ax * anchorStep) / (float) anchorStep;

                        AnchorSample a00 = anchors[row0 + ax];
                        AnchorSample a10 = anchors[row0 + ax + 1];
                        AnchorSample a01 = anchors[row1 + ax];
                        AnchorSample a11 = anchors[row1 + ax + 1];

                        int colIdx = czIdx * colsPerChunkAxis + cxIdx;
                        int nearestAx = (fx >= 0.5f) ? ax + 1 : ax;
                        int nearestAz = (fz >= 0.5f) ? az + 1 : az;
                        String bKey = anchors[nearestAz * gridSide + nearestAx].biomeKey();
                        if (bKey == null) {
                            bKey = "minecraft:plains";
                        }
                        int bId = biomePalette.getOrRegister(bKey);
                        colBiomeKey[colIdx] = bKey;
                        colBiomeId[colIdx] = bId;
                        colCanopyTopY[colIdx] = Integer.MIN_VALUE;
                        colCanopyStyle[colIdx] = null;
                        if (colIdx == 0) {
                            defaultBiomeId = bId;
                        }

                        int gY = interpolateGroundY(a00, a10, a01, a11, fx, fz, minY, maxY);
                        colGroundY[colIdx] = gY;

                        if (gY == Integer.MIN_VALUE) {
                            anyVoid = true;
                        } else {
                            if (gY < minSolidY) {
                                minSolidY = gY;
                            }
                            int colTop = Math.max(gY, seaLevel - 1);
                            if (colTop > maxFillY) {
                                maxFillY = colTop;
                            }
                            // For coarse far tiles (fillStep >= 4), synthesize fluffy column-level forest canopies
                            if (fillStep >= 4 && gY >= seaLevel) {
                                TreeCanopyStyle treeStyle = classifyTreeCanopy(bKey);
                                if (treeStyle != null && gY <= treeStyle.maxTreeY()) {
                                    int h = hash2d(chunkWorldX + cxIdx * fillStep, chunkWorldZ + czIdx * fillStep);
                                    float prob = (h & 0xFFFF) / 65536.0f;
                                    if (prob < treeStyle.density()) {
                                        int span = Math.max(1, (treeStyle.maxHeight() - treeStyle.minHeight()) + 1);
                                        int treeH = Math.max(3, (treeStyle.minHeight() + ((h >>> 16) & 0x7FFF) % span) - 1);
                                        int cTop = Math.min(maxY - 1, gY + treeH);
                                        colCanopyTopY[colIdx] = cTop;
                                        colCanopyStyle[colIdx] = treeStyle;
                                        if (cTop > maxFillY) {
                                            maxFillY = cTop;
                                        }
                                    }
                                }
                            }
                        }

                        // Interpolate floating island slab cleanly without stretching down to the seafloor
                        float w00 = (1.0f - fx) * (1.0f - fz);
                        float w10 = fx * (1.0f - fz);
                        float w01 = (1.0f - fx) * fz;
                        float w11 = fx * fz;
                        float islandW = 0.0f;
                        float sumBot = 0.0f;
                        float sumTop = 0.0f;
                        if (a00.hasIsland()) {
                            islandW += w00;
                            sumBot += a00.islandBottomY() * w00;
                            sumTop += a00.islandTopY() * w00;
                        }
                        if (a10.hasIsland()) {
                            islandW += w10;
                            sumBot += a10.islandBottomY() * w10;
                            sumTop += a10.islandTopY() * w10;
                        }
                        if (a01.hasIsland()) {
                            islandW += w01;
                            sumBot += a01.islandBottomY() * w01;
                            sumTop += a01.islandTopY() * w01;
                        }
                        if (a11.hasIsland()) {
                            islandW += w11;
                            sumBot += a11.islandBottomY() * w11;
                            sumTop += a11.islandTopY() * w11;
                        }

                        if (islandW >= 0.5f) {
                            int iBot = clampY(Math.round(sumBot / islandW), minY, maxY - 1);
                            int iTop = clampY(Math.round(sumTop / islandW), iBot, maxY - 1);
                            colIslandBot[colIdx] = iBot;
                            colIslandTop[colIdx] = iTop;
                            if (iTop > maxFillY) {
                                maxFillY = iTop;
                            }
                        } else {
                            colIslandBot[colIdx] = Integer.MIN_VALUE;
                            colIslandTop[colIdx] = Integer.MIN_VALUE;
                        }
                    }
                }

                // For high-detail near/mid Turbo tiles (fillStep <= 2), place crisp 3D procedural trees inside chunk bounds
                if (fillStep <= 2) {
                    for (int gz = 0; gz < 4; gz++) {
                        for (int gx = 0; gx < 4; gx++) {
                            int cellWx = chunkWorldX + gx * 4 + 2;
                            int cellWz = chunkWorldZ + gz * 4 + 2;
                            int h = hash2d(cellWx, cellWz);
                            int lx = clampInt(gx * 4 + 1 + ((h >>> 4) & 3), 2, 13);
                            int lz = clampInt(gz * 4 + 1 + ((h >>> 8) & 3), 2, 13);
                            int cIdx = (lz / fillStep) * colsPerChunkAxis + (lx / fillStep);
                            int gY = colGroundY[cIdx];
                            if (gY < seaLevel || colIslandBot[cIdx] != Integer.MIN_VALUE) {
                                continue;
                            }
                            if (computeColumnSlopePerBlock(colGroundY, colsPerChunkAxis, lx / fillStep, lz / fillStep, fillStep) >= 1.25f) {
                                continue; // Never spawn trees perched on sheer rock cliffs
                            }
                            TreeCanopyStyle style = classifyTreeCanopy(colBiomeKey[cIdx]);
                            if (style == null || gY > style.maxTreeY()) {
                                continue;
                            }
                            float prob = ((h >>> 12) & 0xFFFF) / 65536.0f;
                            if (prob >= style.density()) {
                                continue;
                            }
                            int span = Math.max(1, (style.maxHeight() - style.minHeight()) + 1);
                            int treeH = style.minHeight() + (Math.abs(h) % span);
                            int topY = Math.min(maxY - 1, gY + treeH);
                            if (topY > maxFillY) {
                                maxFillY = topY;
                            }
                            chunkTrees.add(new ProceduralTree(lx, gY, lz, topY, colBiomeId[cIdx], style));
                        }
                    }
                }

                int uniformStone = VoxelSection.pack(stoneId, defaultBiomeId, 13, 0, false, false, false);
                int uniformDeepslate = VoxelSection.pack(deepslateId, defaultBiomeId, 13, 0, false, false, false);

                VoxelSection[] sections = new VoxelSection[sectionCount];
                for (int s = 0; s < sectionCount; s++) {
                    int secMinY = (minSectionY + s) << 4;
                    int secMaxY = secMinY + 15;

                    if (maxFillY < secMinY) {
                        sections[s] = VoxelSection.EMPTY;
                        continue;
                    }
                    if (!anyVoid && minSolidY != Integer.MAX_VALUE && secMaxY < minSolidY - 4) {
                        sections[s] = VoxelSection.ofUniform(secMaxY < 0 ? uniformDeepslate : uniformStone);
                        continue;
                    }

                    int[] arr = sectionScratch;
                    boolean anyWritten = false;

                    for (int czIdx = 0; czIdx < colsPerChunkAxis; czIdx++) {
                        int lz0 = czIdx * fillStep;
                        for (int cxIdx = 0; cxIdx < colsPerChunkAxis; cxIdx++) {
                            int lx0 = cxIdx * fillStep;
                            int colIdx = czIdx * colsPerChunkAxis + cxIdx;
                            int gY = colGroundY[colIdx];
                            int iBot = colIslandBot[colIdx];
                            int iTop = colIslandTop[colIdx];
                            boolean hasIsland = iBot != Integer.MIN_VALUE;
                            String bKey = colBiomeKey[colIdx];
                            int bId = colBiomeId[colIdx];

                            if (gY != Integer.MIN_VALUE) {
                                boolean underwater = gY < seaLevel - 1;
                                // 1. Solid ground column up to gY
                                if (secMinY <= gY) {
                                    int yTop = Math.min(secMaxY, gY);
                                    float slope = (yTop >= gY - 3)
                                            ? computeColumnSlopePerBlock(colGroundY, colsPerChunkAxis, cxIdx, czIdx, fillStep)
                                            : 0.0f;
                                    SurfaceBlocks sb = (yTop >= gY - 3)
                                            ? classifySurface(bKey, gY, seaLevel, underwater, slope)
                                            : null;
                                    int topBlkId = (sb != null) ? blockPalette.getOrRegister(sb.topBlock()) : stoneId;
                                    int subBlkId = (sb != null) ? blockPalette.getOrRegister(sb.subBlock()) : stoneId;

                                    for (int wy = secMinY; wy <= yTop; wy++) {
                                        int depth = gY - wy;
                                        int packed;
                                        if (depth == 0) {
                                            boolean skyExposed = !underwater && !hasIsland;
                                            int skyLight = underwater ? 11 : (hasIsland ? 13 : 15);
                                            packed = VoxelSection.pack(topBlkId, bId, skyLight, 0, false, skyExposed, true);
                                        } else if (depth <= 3) {
                                            int skyLight = underwater ? 11 : 13;
                                            packed = VoxelSection.pack(subBlkId, bId, skyLight, 0, false, false, false);
                                        } else {
                                            int blk = (wy < 0) ? deepslateId : stoneId;
                                            packed = VoxelSection.pack(blk, bId, 13, 0, false, false, false);
                                        }
                                        fillColumnVoxel(arr, wy & 15, lx0, lz0, fillStep, packed);
                                        anyWritten = true;
                                    }
                                }

                                // 2. Water / ice column between gY + 1 and seaLevel - 1
                                if (underwater && secMaxY > gY && secMinY < seaLevel) {
                                    int wStart = Math.max(secMinY, gY + 1);
                                    int wEnd = Math.min(secMaxY, seaLevel - 1);
                                    SurfaceBlocks sb = (wEnd == seaLevel - 1)
                                            ? classifySurface(bKey, seaLevel - 1, seaLevel, false)
                                            : null;
                                    boolean iceCap = sb != null && "minecraft:ice".equals(sb.waterTopBlock());
                                    int iceId = iceCap ? blockPalette.getOrRegister("minecraft:ice") : waterId;

                                    for (int wy = wStart; wy <= wEnd; wy++) {
                                        int packed;
                                        if (wy == seaLevel - 1) {
                                            boolean skyExposed = !hasIsland;
                                            int skyLight = hasIsland ? 13 : 15;
                                            if (iceCap) {
                                                packed = VoxelSection.pack(iceId, bId, skyLight, 0, false, skyExposed, false);
                                            } else {
                                                packed = VoxelSection.pack(waterId, bId, skyLight, 0, true, skyExposed, false);
                                            }
                                        } else {
                                            packed = VoxelSection.pack(waterId, bId, 13, 0, true, false, false);
                                        }
                                        fillColumnVoxel(arr, wy & 15, lx0, lz0, fillStep, packed);
                                        anyWritten = true;
                                    }
                                }
                            }

                            // 3. Floating island slab [iBot..iTop]
                            if (hasIsland && secMinY <= iTop && secMaxY >= iBot) {
                                int yStart = Math.max(secMinY, iBot);
                                int yEnd = Math.min(secMaxY, iTop);
                                SurfaceBlocks sb = (yEnd >= iTop - 3)
                                        ? classifySurface(bKey, iTop, seaLevel, false)
                                        : null;
                                int topBlkId = (sb != null) ? blockPalette.getOrRegister(sb.topBlock()) : stoneId;
                                int subBlkId = (sb != null) ? blockPalette.getOrRegister(sb.subBlock()) : stoneId;

                                for (int wy = yStart; wy <= yEnd; wy++) {
                                    int depth = iTop - wy;
                                    int packed;
                                    if (depth == 0) {
                                        packed = VoxelSection.pack(topBlkId, bId, 15, 0, false, true, true);
                                    } else if (depth <= 3) {
                                        packed = VoxelSection.pack(subBlkId, bId, 13, 0, false, false, false);
                                    } else {
                                        packed = VoxelSection.pack(stoneId, bId, 13, 0, false, false, false);
                                    }
                                    fillColumnVoxel(arr, wy & 15, lx0, lz0, fillStep, packed);
                                    anyWritten = true;
                                }
                            }

                            // 4. Coarse far-tile forest canopy silhouette (fillStep >= 4)
                            int cTop = colCanopyTopY[colIdx];
                            if (cTop != Integer.MIN_VALUE && secMaxY > gY && secMinY <= cTop) {
                                TreeCanopyStyle st = colCanopyStyle[colIdx];
                                int leafId = blockPalette.getOrRegister(st.leafBlock());
                                int snowId = st.snowyTop() ? blockPalette.getOrRegister("minecraft:snow_block") : leafId;
                                int yStart = Math.max(secMinY, gY + 1);
                                int yEnd = Math.min(secMaxY, cTop);
                                for (int wy = yStart; wy <= yEnd; wy++) {
                                    boolean top = (wy == cTop);
                                    int blk = (top && st.snowyTop()) ? snowId : leafId;
                                    int packed = VoxelSection.pack(blk, bId, top ? 15 : 14, 0, false, top, true);
                                    fillColumnVoxel(arr, wy & 15, lx0, lz0, fillStep, packed);
                                    anyWritten = true;
                                }
                            }
                        }
                    }

                    // 5. High-detail 3D procedural trees for near/mid Turbo tiles (fillStep <= 2)
                    if (!chunkTrees.isEmpty()) {
                        for (int ti = 0, tn = chunkTrees.size(); ti < tn; ti++) {
                            ProceduralTree tree = chunkTrees.get(ti);
                            if (tree.topY() < secMinY || tree.baseY() + 1 > secMaxY) {
                                continue;
                            }
                            if (stampProceduralTreeInSection(arr, secMinY, secMaxY, tree, blockPalette)) {
                                anyWritten = true;
                            }
                        }
                    }

                    if (anyWritten) {
                        sections[s] = VoxelSection.of(arr);
                        Arrays.fill(arr, 0);
                    } else {
                        sections[s] = VoxelSection.EMPTY;
                    }
                }

                results[chunkSlot] = new VoxelChunkSnapshot(
                        baseCx + cdx, baseCz + cdz, minSectionY, sectionCount, blockPalette, biomePalette, sections);
            }
        }
        return results;
    }

    /**
     * Checks whether the current world generator supports direct {@link NoiseRouter#finalDensity()} probing.
     */
    public static boolean supportsDirectDensity(ChunkGenerator generator, RandomState randomState) {
        return extractFinalDensity(generator, randomState) != null;
    }

    private static DensityFunction extractFinalDensity(ChunkGenerator generator, RandomState randomState) {
        if (generator instanceof NoiseBasedChunkGenerator && randomState != null && randomState.router() != null) {
            return randomState.router().finalDensity();
        }
        return null;
    }

    private static AnchorSample sampleAnchorFromDensity(
            DensityFunction finalDensity,
            MutablePointContext ctx,
            int wx,
            int wz,
            int minY,
            int maxY,
            int seaLevel,
            BiomeSource biomeSource,
            RandomState randomState,
            IdentityHashMap<Biome, String> biomeKeyCache) {
        int topProbe = Math.min(maxY - 1, 288);
        int y = topProbe;
        int prevAirY = maxY;
        int hitY = Integer.MIN_VALUE;

        while (y >= minY) {
            if (isSolidDensity(finalDensity, ctx, wx, y, wz)) {
                hitY = y;
                break;
            }
            prevAirY = y;
            if (y > 240) {
                y -= 48;
            } else if (y > 112) {
                y -= 32;
            } else if (y > 68) {
                y -= 20;
            } else {
                y -= 16;
            }
        }

        if (hitY == Integer.MIN_VALUE) {
            return new AnchorSample(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, "minecraft:plains");
        }

        int topY = refineTopSurface(finalDensity, ctx, wx, wz, hitY, Math.min(maxY - 1, prevAirY));
        String biomeKey = lookupBiomeKey(biomeSource, randomState, wx, topY, wz, biomeKeyCache);

        // Quick floating-island check only for high terrain (> seaLevel + 36)
        if (topY >= seaLevel + SKY_ISLAND_CHECK_ABOVE_SEA) {
            int probeBelow = Math.max(seaLevel + 2, topY - SKY_ISLAND_PROBE_DROP);
            if (!isSolidDensity(finalDensity, ctx, wx, probeBelow, wz)) {
                int islandBot = refineIslandBottom(finalDensity, ctx, wx, wz, probeBelow, topY);
                int groundY = findGroundBelow(finalDensity, ctx, wx, wz, probeBelow - 16, probeBelow, minY);
                return new AnchorSample(groundY, islandBot, topY, biomeKey);
            }
        }

        return new AnchorSample(topY, Integer.MIN_VALUE, topY, biomeKey);
    }

    private static int refineTopSurface(
            DensityFunction density, MutablePointContext ctx, int wx, int wz, int solidLo, int airHi) {
        int lo = solidLo;
        int hi = airHi;
        while (hi - lo > 1) {
            int mid = lo + ((hi - lo) >> 1);
            if (isSolidDensity(density, ctx, wx, mid, wz)) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static int refineIslandBottom(
            DensityFunction density, MutablePointContext ctx, int wx, int wz, int airLo, int solidHi) {
        int lo = airLo;
        int hi = solidHi;
        while (hi - lo > 1) {
            int mid = lo + ((hi - lo) >> 1);
            if (isSolidDensity(density, ctx, wx, mid, wz)) {
                hi = mid;
            } else {
                lo = mid;
            }
        }
        return hi;
    }

    private static int findGroundBelow(
            DensityFunction density, MutablePointContext ctx, int wx, int wz, int startY, int prevAirY, int minY) {
        int y = startY;
        int airAbove = prevAirY;
        while (y >= minY) {
            if (isSolidDensity(density, ctx, wx, y, wz)) {
                return refineTopSurface(density, ctx, wx, wz, y, airAbove);
            }
            airAbove = y;
            y -= 16;
        }
        return Integer.MIN_VALUE;
    }

    private static boolean isSolidDensity(DensityFunction density, MutablePointContext ctx, int wx, int wy, int wz) {
        ctx.set(wx, wy, wz);
        return density.compute(ctx) > 0.0;
    }

    private static AnchorSample sampleAnchorFromBaseColumn(
            ChunkGenerator generator,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            int wx,
            int wz,
            int minY,
            int maxY,
            BiomeSource biomeSource,
            IdentityHashMap<Biome, String> biomeKeyCache) {
        NoiseColumn col = generator.getBaseColumn(wx, wz, heightAccessor, randomState);
        if (col == null) {
            return new AnchorSample(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, "minecraft:plains");
        }
        int topSolid = Integer.MIN_VALUE;
        for (int wy = maxY - 1; wy >= minY; wy--) {
            BlockState state = col.getBlock(wy);
            if (isSolidTerrain(state)) {
                topSolid = wy;
                break;
            }
        }
        if (topSolid == Integer.MIN_VALUE) {
            return new AnchorSample(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, "minecraft:plains");
        }
        String biomeKey = lookupBiomeKey(biomeSource, randomState, wx, topSolid, wz, biomeKeyCache);
        return new AnchorSample(topSolid, Integer.MIN_VALUE, topSolid, biomeKey);
    }

    private static String lookupBiomeKey(
            BiomeSource biomeSource,
            RandomState randomState,
            int wx,
            int wy,
            int wz,
            IdentityHashMap<Biome, String> biomeKeyCache) {
        Holder<Biome> holder = biomeSource.getNoiseBiome(wx >> 2, wy >> 2, wz >> 2, randomState.sampler());
        Biome biomeObj = holder.value();
        String cached = biomeKeyCache.get(biomeObj);
        if (cached != null) {
            return cached;
        }
        String key = holder.unwrapKey()
                .map(k -> k.location().toString())
                .orElse("minecraft:plains");
        biomeKeyCache.put(biomeObj, key);
        return key;
    }

    private static int interpolateGroundY(
            AnchorSample a00, AnchorSample a10, AnchorSample a01, AnchorSample a11,
            float fx, float fz, int minY, int maxY) {
        int g00 = a00.groundY();
        int g10 = a10.groundY();
        int g01 = a01.groundY();
        int g11 = a11.groundY();
        if (g00 != Integer.MIN_VALUE && g10 != Integer.MIN_VALUE
                && g01 != Integer.MIN_VALUE && g11 != Integer.MIN_VALUE) {
            return clampY(bilinearInt(g00, g10, g01, g11, fx, fz), minY, maxY - 1);
        }
        float w00 = (1.0f - fx) * (1.0f - fz);
        float w10 = fx * (1.0f - fz);
        float w01 = (1.0f - fx) * fz;
        float w11 = fx * fz;
        float validW = 0.0f;
        float sum = 0.0f;
        if (g00 != Integer.MIN_VALUE) {
            validW += w00;
            sum += g00 * w00;
        }
        if (g10 != Integer.MIN_VALUE) {
            validW += w10;
            sum += g10 * w10;
        }
        if (g01 != Integer.MIN_VALUE) {
            validW += w01;
            sum += g01 * w01;
        }
        if (g11 != Integer.MIN_VALUE) {
            validW += w11;
            sum += g11 * w11;
        }
        if (validW < 0.25f) {
            return Integer.MIN_VALUE;
        }
        return clampY(Math.round(sum / validW), minY, maxY - 1);
    }

    private static boolean stampProceduralTreeInSection(
            int[] secArr,
            int secMinY,
            int secMaxY,
            ProceduralTree tree,
            CanonicalPalette blockPalette) {
        TreeCanopyStyle style = tree.style();
        int leafId = blockPalette.getOrRegister(style.leafBlock());
        int logId = blockPalette.getOrRegister(style.logBlock());
        int snowId = style.snowyTop() ? blockPalette.getOrRegister("minecraft:snow_block") : leafId;
        int bId = tree.biomeId();

        int totalH = Math.max(4, tree.topY() - tree.baseY());
        int canopyStart = tree.baseY() + Math.max(2, totalH / 3);
        int trunkEnd = Math.max(canopyStart, tree.topY() - 2);
        boolean wrote = false;

        int yStart = Math.max(secMinY, tree.baseY() + 1);
        int yEnd = Math.min(secMaxY, tree.topY());
        int packedLog = VoxelSection.pack(logId, bId, 13, 0, false, false, true);

        for (int wy = yStart; wy <= yEnd; wy++) {
            int ly = wy & 15;
            if (wy <= trunkEnd) {
                secArr[VoxelSection.index(tree.lx(), ly, tree.lz())] = packedLog;
                wrote = true;
            }
            if (wy < canopyStart) {
                continue;
            }

            int distFromTop = tree.topY() - wy;
            int radius;
            boolean trimCorners;
            if (style.conical()) {
                if (distFromTop == 0) {
                    radius = 0;
                    trimCorners = false;
                } else if (distFromTop <= 2) {
                    radius = 1;
                    trimCorners = (distFromTop == 1);
                } else {
                    radius = style.radius();
                    trimCorners = true;
                }
            } else {
                if (distFromTop == 0) {
                    radius = 1;
                    trimCorners = true;
                } else if (distFromTop == 1) {
                    radius = style.radius();
                    trimCorners = true;
                } else {
                    radius = style.radius();
                    trimCorners = (wy == canopyStart);
                }
            }

            boolean topCrown = (distFromTop == 0);
            int blk = (topCrown && style.snowyTop()) ? snowId : leafId;
            int packedLeaf = VoxelSection.pack(blk, bId, topCrown ? 15 : 14, 0, false, topCrown, true);

            for (int dz = -radius; dz <= radius; dz++) {
                int z = tree.lz() + dz;
                if (z < 0 || z > 15) {
                    continue;
                }
                for (int dx = -radius; dx <= radius; dx++) {
                    int x = tree.lx() + dx;
                    if (x < 0 || x > 15) {
                        continue;
                    }
                    if (trimCorners && radius > 0 && Math.abs(dx) == radius && Math.abs(dz) == radius) {
                        continue;
                    }
                    if (dx == 0 && dz == 0 && wy <= trunkEnd) {
                        continue;
                    }
                    secArr[VoxelSection.index(x, ly, z)] = packedLeaf;
                    wrote = true;
                }
            }
        }
        return wrote;
    }

    private static int hash2d(int x, int z) {
        int h = x * 0x27D4EB2D ^ z * 0x165667B1;
        h ^= (h >>> 15);
        h *= 0x85EBCA6B;
        h ^= (h >>> 13);
        return h;
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static void fillColumnVoxel(int[] secArr, int ly, int lx0, int lz0, int fillStep, int packed) {
        int yOff = ly << 8;
        for (int dz = 0; dz < fillStep; dz++) {
            int zRow = yOff | ((lz0 + dz) << 4);
            Arrays.fill(secArr, zRow + lx0, zRow + lx0 + fillStep, packed);
        }
    }

    private static int clampY(int y, int minY, int maxInclusive) {
        return Math.max(minY, Math.min(maxInclusive, y));
    }

    private static boolean isSolidTerrain(BlockState state) {
        return state != null
                && !state.isAir()
                && !state.getFluidState().is(FluidTags.WATER)
                && state.getFluidState().isEmpty()
                && !state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
    }

    private static final class MutablePointContext implements DensityFunction.FunctionContext {
        private int x;
        private int y;
        private int z;

        void set(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override
        public int blockX() {
            return x;
        }

        @Override
        public int blockY() {
            return y;
        }

        @Override
        public int blockZ() {
            return z;
        }
    }
}
