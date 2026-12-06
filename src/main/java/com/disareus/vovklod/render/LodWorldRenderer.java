package com.disareus.vovklod.render;

import com.disareus.vovklod.core.mesh.VoxelGreedyMesher;
import com.disareus.vovklod.core.readiness.ChunkReadinessTracker;
import com.disareus.vovklod.producer.TurboLodPreloader;
import com.disareus.vovklod.render.color.ClientColorLookup;
import com.disareus.vovklod.render.gl.BlockTextureArray;
import com.disareus.vovklod.render.gl.DepthReprojectProgram;
import com.disareus.vovklod.render.gl.LodShaderProgram;
import com.disareus.vovklod.render.gl.ReadinessTextureMask;
import com.disareus.vovklod.render.memory.TileArenaCache;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL43;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * {@link AutoCloseable} OpenGL 3.3+ / GL 4.3+ Multi-Draw Indirect LOD renderer executed at {@code AFTER_CUTOUT_BLOCKS}
 * in vanilla/Sodium mode or at {@code AFTER_LEVEL} (post-final composite) when an Iris shaderpack is active,
 * using shared GPU arenas, tight per-tile AABB frustum culling, triple-buffered MDI streaming, and specialized pass shaders.
 */
public final class LodWorldRenderer implements AutoCloseable {
    private static final float LOD_NEAR = 4.0f;
    private static final float MIN_LOD_FAR = 6144.0f;
    private static final float VANILLA_NEAR = 0.05f;
    private static final int MAX_SPIRAL_SCANS_PER_FRAME = 256;
    private static final int INDIRECT_CMD_BYTES = 16; // DrawArraysIndirectCommand (count, instanceCount, first, baseInstance)
    private static final int TILE_META_BYTES = 32;
    private static final int INITIAL_MDI_CAPACITY = 2048;
    private static final int MDI_RING_SIZE = 3;
    // 128 radial distance rings (4 chunks = 1 tile per ring out to 512 chunks) for O(N) zero-allocation Early-Z ordering
    private static final int DIST_BUCKET_COUNT = 128;

    private final TileArenaCache arenaCache = new TileArenaCache();
    private final Matrix4f lodProjMat = new Matrix4f();
    private final Matrix4f modelViewMat = new Matrix4f();
    private final Matrix4f lodViewProjMat = new Matrix4f();
    private final FrustumIntersection lodFrustumInt = new FrustumIntersection();
    private final ArrayList<TileArenaCache.TileArenaEntry>[] distBuckets = createDistBuckets();
    private final HorizonOccluder horizonOccluder = new HorizonOccluder();
    private final GlStateBackup stateBackup = new GlStateBackup();

    private int spiralAnchorTileX = Integer.MIN_VALUE;
    private int spiralAnchorTileZ = Integer.MIN_VALUE;
    private int spiralCachedRadius = -1;
    private long[] spiralTileOffsets = new long[0];
    private int spiralCursor;

    private LodShaderProgram shaderProgram;
    private DepthReprojectProgram depthReprojectProgram;
    private ReadinessTextureMask readinessMask;
    private BlockTextureArray blockTextureArray;
    private int depthCopyFbo;
    private int depthCopyTex;
    private int depthCopyWidth;
    private int depthCopyHeight;
    private int depthCopyInternalFormat;
    private int lastMainDepthTexId;

    // Post-Iris sky/horizon color copy (allocated lazily ONLY when an Iris shaderpack is active)
    private int irisSkyCopyFbo;
    private int irisSkyCopyTex;
    private int irisSkyCopyWidth;
    private int irisSkyCopyHeight;

    // Fog state captured at AFTER_CUTOUT_BLOCKS before LevelRenderer resets fog at frame end (used at AFTER_LEVEL under Iris)
    private final float[] cachedIrisFogColor = {0.75f, 0.84f, 1.0f, 1.0f};
    private float cachedIrisFogStart = 128.0f;
    private float cachedIrisFogEnd = 256.0f;
    private boolean cachedIrisFogValid;
    private boolean cachedIrisInFluid;

    // Triple-buffered GL 4.3+ Multi-Draw Indirect streaming rings (zero per-frame reallocation, zero GPU read hazards!)
    private final int[] indirectBufferRing = new int[MDI_RING_SIZE];
    private final int[] tileMetaSsboRing = new int[MDI_RING_SIZE];
    private int mdiRingIndex;
    private boolean mdiBuffersCreated;
    private int ssboOffsetAlign = 256;
    private int indirectByteCap;
    private int metaByteCap;
    private ByteBuffer indirectStaging;
    private ByteBuffer metaStaging;
    private int[] arenaOpaqueCmdOff = new int[16];
    private int[] arenaOpaqueMetaOff = new int[16];
    private int[] arenaOpaqueDrawCount = new int[16];
    private int[] arenaCutoutCmdOff = new int[16];
    private int[] arenaCutoutMetaOff = new int[16];
    private int[] arenaCutoutDrawCount = new int[16];
    private int[] arenaWaterCmdOff = new int[16];
    private int[] arenaWaterMetaOff = new int[16];
    private int[] arenaWaterDrawCount = new int[16];

    @SuppressWarnings("unchecked")
    private static ArrayList<TileArenaCache.TileArenaEntry>[] createDistBuckets() {
        ArrayList<TileArenaCache.TileArenaEntry>[] arr =
                (ArrayList<TileArenaCache.TileArenaEntry>[]) new ArrayList<?>[DIST_BUCKET_COUNT];
        for (int i = 0; i < DIST_BUCKET_COUNT; i++) {
            arr[i] = new ArrayList<>(16);
        }
        return arr;
    }

    private volatile int debugOverlayMode;
    private volatile int lastVisibleTiles;
    private volatile int lastDrawCalls;
    private boolean closed;
    private LodTileMeshCoordinator boundCoordinator;
    private final ArrayList<TileArenaCache.TileArenaEntry> ringSurvivors = new ArrayList<>(64);
    private final LodTileMeshCoordinator.CutoutHorizonUploadTryConsumer uploadTileCallback =
            (tx, tz, stride, qBuf, iBuf, idxCount, opaqueIdxCount, cutoutIdxCount, meshMinY, meshMaxY, solidHorizonY, opaqueDirs, waterDirs) ->
                    arenaCache.uploadTile(
                            tx, tz, stride, qBuf, iBuf, idxCount, opaqueIdxCount, cutoutIdxCount,
                            meshMinY, meshMaxY, solidHorizonY, opaqueDirs, waterDirs) != null;

    public int debugOverlayMode() {
        return debugOverlayMode;
    }

    public boolean toggleDebugOverlay() {
        debugOverlayMode = (debugOverlayMode == 0) ? 1 : 0;
        return debugOverlayMode != 0;
    }

    public long vramAllocatedBytes() {
        return arenaCache.vramAllocatedBytes();
    }

    public int residentTileCount() {
        return arenaCache.tileCount();
    }

    public int lastVisibleTiles() {
        return lastVisibleTiles;
    }

    public int lastDrawCalls() {
        return lastDrawCalls;
    }

    /**
     * Frees all OpenGL resources cleanly on Iris activation or rendering toggle off without destroying the session.
     */
    public void clearGpuResources() {
        arenaCache.clearAll();
        for (int i = 0; i < DIST_BUCKET_COUNT; i++) {
            distBuckets[i].clear();
        }
        spiralAnchorTileX = Integer.MIN_VALUE;
        spiralAnchorTileZ = Integer.MIN_VALUE;
        spiralCursor = 0;
        deleteDepthCopy();
        deleteIrisSkyCopy();
        deleteMdiBuffers();
        if (shaderProgram != null) {
            shaderProgram.close();
            shaderProgram = null;
        }
        if (depthReprojectProgram != null) {
            depthReprojectProgram.close();
            depthReprojectProgram = null;
        }
        if (readinessMask != null) {
            readinessMask.close();
            readinessMask = null;
        }
        if (blockTextureArray != null) {
            blockTextureArray.close();
            blockTextureArray = null;
        }
        lastVisibleTiles = 0;
        lastDrawCalls = 0;
    }

    public void renderLevel(
            RenderLevelStageEvent event,
            ClientLevel level,
            int lodRenderDistanceChunks,
            float textureDetailStrength,
            float lodFogIntensity,
            boolean irisActive,
            float irisShaderBrightness,
            float sunPathRotationDeg,
            ClientColorLookup colorLookup,
            ChunkReadinessTracker readinessTracker,
            LodTileMeshCoordinator coordinator) {
        if (closed || level == null) {
            return;
        }
        RenderLevelStageEvent.Stage stage = event.getStage();
        if (irisActive) {
            if (stage == RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) {
                // Capture active terrain fog before LevelRenderer resets fog prior to AFTER_LEVEL
                float[] curFog = RenderSystem.getShaderFogColor();
                if (curFog != null && curFog.length >= 4) {
                    System.arraycopy(curFog, 0, cachedIrisFogColor, 0, 4);
                }
                cachedIrisFogStart = RenderSystem.getShaderFogStart();
                cachedIrisFogEnd = RenderSystem.getShaderFogEnd();
                cachedIrisInFluid = event.getCamera().getFluidInCamera() != FogType.NONE;
                cachedIrisFogValid = true;
                return;
            }
            if (stage != RenderLevelStageEvent.Stage.AFTER_LEVEL) {
                return;
            }
        } else {
            cachedIrisFogValid = false;
            if (stage != RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) {
                return;
            }
        }

        Minecraft mc = Minecraft.getInstance();
        RenderTarget mainTarget = mc.getMainRenderTarget();
        if (mainTarget.viewWidth <= 0 || mainTarget.viewHeight <= 0) {
            return;
        }

        ensureGlObjects(
                mainTarget.viewWidth,
                mainTarget.viewHeight,
                mainTarget.getDepthTextureId(),
                mainTarget.isStencilEnabled(),
                irisActive);
        if (boundCoordinator != coordinator) {
            boundCoordinator = coordinator;
            arenaCache.setEvictionListener(coordinator::markTileUnloaded);
        }

        Camera camera = event.getCamera();
        Vec3 camPos = camera.getPosition();
        int camChunkX = (int) Math.floor(camPos.x) >> 4;
        int camChunkZ = (int) Math.floor(camPos.z) >> 4;
        int minBuildHeight = level.getMinBuildHeight();

        // Build LOD projection preserving the full vanilla projection (view bobbing, hurt tilt, spyglass, roll mods)
        Matrix4f vanillaProj = event.getProjectionMatrix();
        float lodFar = Math.max(MIN_LOD_FAR, lodRenderDistanceChunks * 16.0f * 1.8f);
        float aLod = -(lodFar + LOD_NEAR) / (lodFar - LOD_NEAR);
        float bLod = -(2.0f * lodFar * LOD_NEAR) / (lodFar - LOD_NEAR);
        lodProjMat.set(vanillaProj);
        lodProjMat.m02(-aLod * vanillaProj.m03());
        lodProjMat.m12(-aLod * vanillaProj.m13());
        lodProjMat.m22(-aLod * vanillaProj.m23());
        lodProjMat.m32((-aLod * vanillaProj.m33()) + bLod);

        modelViewMat.set(event.getModelViewMatrix());
        lodViewProjMat.set(lodProjMat).mul(modelViewMat);
        lodFrustumInt.set(lodViewProjMat);

        // Screen-space projected pixel scale (Voxy-style SSE metric): keeps crisp 1x1/2x2 blocks on 1440p/4K & zoomed FOV
        float sseScale = clamp((mainTarget.viewHeight * Math.abs(lodProjMat.m11())) / (1080.0f * 1.428f), 0.70f, 2.50f);
        coordinator.setScreenSpaceScale(sseScale);

        int tileRadius = Math.floorDiv(lodRenderDistanceChunks + VoxelGreedyMesher.TILE_CHUNK_SIDE - 1, VoxelGreedyMesher.TILE_CHUNK_SIDE);
        int camTileX = Math.floorDiv(camChunkX, VoxelGreedyMesher.TILE_CHUNK_SIDE);
        int camTileZ = Math.floorDiv(camChunkZ, VoxelGreedyMesher.TILE_CHUNK_SIDE);

        // Zero-allocation 360-degree tile scheduling: priority dirty queue first, then bounded rolling spiral scan
        scheduleTiles360(coordinator, camChunkX, camChunkZ, camTileX, camTileZ, tileRadius, lodRenderDistanceChunks, minBuildHeight);

        // Frame-1 GPU Blast: stream pre-meshed startup horizon tiles straight into VRAM at 128 tiles/frame
        // with batched GL_COPY_READ/WRITE_BUFFER state save/restore (at most 1 glGetInteger pair/frame instead of 256!)
        arenaCache.beginUploadBatch();
        try {
            coordinator.drainPrebuiltUploadsCutout(
                    LodTileMeshCoordinator.STARTUP_PREBUILT_BLAST_PER_FRAME, uploadTileCallback);
            coordinator.drainCompletedUploadsCutout(
                    coordinator.activeMaxUploadsPerFrame(), uploadTileCallback);
        } finally {
            arenaCache.endUploadBatch();
        }

        // Zero-allocation tight-AABB frustum culling + O(N) view-space Z front-to-back bucketing (exact diagonal depth order!)
        long frameStamp = arenaCache.advanceFrameStamp();
        int visibleTileCount = 0;
        int minUsedBucket = DIST_BUCKET_COUNT;
        int maxUsedBucket = -1;
        double camXd = camPos.x;
        double camYd = camPos.y;
        double camZd = camPos.z;
        float camY = (float) camYd;
        float tileSide = (float) VoxelGreedyMesher.TILE_BLOCK_SIDE;
        double tileSideD = VoxelGreedyMesher.TILE_BLOCK_SIDE;
        // Camera forward vector in world space = -row2 of modelView matrix (view-space depth = dot(relPos, fwd))
        float fwdX = -modelViewMat.m02();
        float fwdY = -modelViewMat.m12();
        float fwdZ = -modelViewMat.m22();
        int maskedRd = readinessTracker.maskedRdChunks();
        int maskCheckLimit = maskedRd + 2;
        float maxMaskR = Math.max(0.0f, maskedRd - 0.5f);
        float maxMaskBlocks = maxMaskR * 16.0f;
        float maxMaskBlocks2 = maxMaskBlocks * maxMaskBlocks;
        List<TileArenaCache.TileArenaEntry> residentList = arenaCache.entries();

        for (int i = 0, n = residentList.size(); i < n; i++) {
            TileArenaCache.TileArenaEntry entry = residentList.get(i);
            if (entry.indexCount <= 0) {
                continue;
            }
            int nearestDist = VoxelGreedyMesher.nearestChunkChebyshevDistance(camChunkX, camChunkZ, entry.tileX, entry.tileZ);
            if (nearestDist > lodRenderDistanceChunks) {
                continue;
            }
            float baseMinX = (float) ((entry.tileX * tileSideD) - camXd);
            float baseMinZ = (float) ((entry.tileZ * tileSideD) - camZd);
            float minRelY = (float) (entry.minWorldY - camYd);
            float maxRelY = (float) (entry.maxWorldY - camYd);
            boolean mayBeMasked = nearestDist <= maskCheckLimit;
            if (mayBeMasked
                    && isTileBoxInsideSphere3D(baseMinX, baseMinX + tileSide, minRelY, maxRelY, baseMinZ, baseMinZ + tileSide, maxMaskBlocks2)
                    && readinessTracker.isTileFullyMasked(entry.tileX, entry.tileZ)) {
                continue;
            }
            if (lodFrustumInt.testAab(
                    baseMinX - 1.0f, minRelY - 1.0f, baseMinZ - 1.0f,
                    baseMinX + tileSide + 1.0f, maxRelY + 1.0f, baseMinZ + tileSide + 1.0f)) {
                TileArenaCache.markSeen(entry, frameStamp);
                entry.mayBeMasked = mayBeMasked;
                // Bucket by minimum view-space Z of the tile AABB (64-block rings) so front-to-back order holds on ALL angles!
                float nearX = (fwdX >= 0.0f) ? baseMinX : (baseMinX + tileSide);
                float nearY = (fwdY >= 0.0f) ? minRelY : maxRelY;
                float nearZ = (fwdZ >= 0.0f) ? baseMinZ : (baseMinZ + tileSide);
                float minViewZ = Math.max(0.0f, nearX * fwdX + nearY * fwdY + nearZ * fwdZ);
                int distRing = Math.min(DIST_BUCKET_COUNT - 1, (int) (minViewZ * (1.0f / 64.0f)));
                distBuckets[distRing].add(entry);
                if (distRing < minUsedBucket) {
                    minUsedBucket = distRing;
                }
                if (distRing > maxUsedBucket) {
                    maxUsedBucket = distRing;
                }
                visibleTileCount++;
            }
        }

        if (visibleTileCount == 0) {
            this.lastVisibleTiles = 0;
            this.lastDrawCalls = 0;
            return;
        }

        // Drain view-Z buckets front-to-back with 128-bin conservative CPU Horizon Occlusion Culling.
        // Commit each ring's solid planes ONLY AFTER testing all tiles in that ring so same-ring tiles NEVER occlude each other!
        List<TileArenaCache.ArenaBucket> arenas = arenaCache.arenas();
        for (int i = 0, n = arenas.size(); i < n; i++) {
            TileArenaCache.ArenaBucket bucket = arenas.get(i);
            bucket.visiblePass().clear();
            bucket.cutoutPass().clear();
            bucket.waterPass().clear();
        }
        // Auto-disable screen-space horizon culling if camera is rolled/tilted (e.g. Do a Barrel Roll) or looking steeply up/down
        boolean useHorizonCull = Math.abs(modelViewMat.m01()) < 0.02f && modelViewMat.m11() > 0.35f;
        if (useHorizonCull) {
            horizonOccluder.reset();
        }
        int renderedTileCount = 0;
        boolean anyOpaque = false;
        boolean anyCutout = false;
        boolean anyWater = false;
        for (int r = minUsedBucket; r <= maxUsedBucket; r++) {
            ArrayList<TileArenaCache.TileArenaEntry> ring = distBuckets[r];
            int rn = ring.size();
            if (rn == 0) {
                continue;
            }
            ringSurvivors.clear();
            for (int j = 0; j < rn; j++) {
                TileArenaCache.TileArenaEntry entry = ring.get(j);
                float minX = (float) ((entry.tileX * tileSideD) - camXd);
                float minZ = (float) ((entry.tileZ * tileSideD) - camZd);
                float minRelY = (float) (entry.minWorldY - camYd);
                float maxRelY = (float) (entry.maxWorldY - camYd);
                if (useHorizonCull && !entry.mayBeMasked && r >= 2
                        && horizonOccluder.isBoxOccluded(lodViewProjMat, minX, minX + tileSide, minRelY, maxRelY, minZ, minZ + tileSide)) {
                    continue;
                }
                TileArenaCache.ArenaBucket bucket = entry.arena;
                if (entry.opaqueIndexCount > 0) {
                    bucket.visiblePass().add(entry);
                    anyOpaque = true;
                }
                if (entry.cutoutIndexCount > 0) {
                    bucket.cutoutPass().add(entry);
                    anyCutout = true;
                }
                if (entry.indexCount > entry.opaqueIndexCount + entry.cutoutIndexCount) {
                    bucket.waterPass().add(entry);
                    anyWater = true;
                }
                renderedTileCount++;
                if (useHorizonCull
                        && !entry.mayBeMasked
                        && entry.solidHorizonY > Integer.MIN_VALUE
                        && camY >= entry.minWorldY + 2.0f) {
                    ringSurvivors.add(entry);
                }
            }
            for (int j = 0, sn = ringSurvivors.size(); j < sn; j++) {
                TileArenaCache.TileArenaEntry entry = ringSurvivors.get(j);
                float minX = (float) ((entry.tileX * tileSideD) - camXd);
                float minZ = (float) ((entry.tileZ * tileSideD) - camZd);
                horizonOccluder.rasterizeSolidPlane(
                        lodViewProjMat, minX + 2.0f, minX + tileSide - 2.0f,
                        (float) (entry.solidHorizonY - camYd), minZ + 2.0f, minZ + tileSide - 2.0f);
            }
            ring.clear();
        }
        visibleTileCount = renderedTileCount;
        if (visibleTileCount == 0) {
            this.lastVisibleTiles = 0;
            this.lastDrawCalls = 0;
            return;
        }

        boolean useMdi = shaderProgram.isMdiEnabled();
        boolean useIrisSky = irisActive && irisSkyCopyFbo != 0 && irisSkyCopyTex != 0;
        stateBackup.capture(useMdi, useIrisSky, anyWater);
        boolean depthCleared = false;
        try {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glDisable(GL11.GL_STENCIL_TEST);
            GL11.glDisable(GL30.GL_FRAMEBUFFER_SRGB);
            GL11.glViewport(0, 0, mainTarget.viewWidth, mainTarget.viewHeight);
            // Clear any GL3.3 sampler objects bound by Iris/Sodium/ImmediatelyFast so textures are always complete
            GL33.glBindSampler(0, 0);
            GL33.glBindSampler(1, 0);
            GL33.glBindSampler(2, 0);
            if (useIrisSky) {
                GL33.glBindSampler(3, 0);
            }
            if (!useMdi) {
                GL33.glBindSampler(4, 0);
            }

            // 1. Copy MainRenderTarget depth buffer into read-only copy texture (for occlusion + post-LOD restore)
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, mainTarget.frameBufferId);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, depthCopyFbo);
            GL30.glBlitFramebuffer(
                    0, 0, mainTarget.viewWidth, mainTarget.viewHeight,
                    0, 0, depthCopyWidth, depthCopyHeight,
                    GL11.GL_DEPTH_BUFFER_BIT, GL11.GL_NEAREST);
            if (useIrisSky) {
                // Capture half-res Iris sky/horizon/atmosphere with hardware bilinear downsample (4x faster blit & mipmap!)
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, mainTarget.frameBufferId);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, irisSkyCopyFbo);
                GL30.glBlitFramebuffer(
                        0, 0, mainTarget.viewWidth, mainTarget.viewHeight,
                        0, 0, irisSkyCopyWidth, irisSkyCopyHeight,
                        GL11.GL_COLOR_BUFFER_BIT, GL11.GL_LINEAR);
                GL13.glActiveTexture(GL13.GL_TEXTURE3);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, irisSkyCopyTex);
                GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
            }
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, mainTarget.frameBufferId);

            // 2. Reproject vanilla depth into mainTarget's LOD depth space (1 fullscreen triangle, ~0.03 ms)
            //    Use direct raw GL calls inside GlStateBackup so GlStateManager's shadow cache never drops state changes!
            GL11.glColorMask(false, false, false, false);
            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthFunc(GL11.GL_ALWAYS);
            GL11.glDepthMask(true);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glDisable(GL11.GL_BLEND);

            GL20.glUseProgram(depthReprojectProgram.programId);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, depthCopyTex);
            float vanillaFar = mc.gameRenderer.getDepthFar();
            float lodSpan = lodFar - LOD_NEAR;
            GL20.glUniform3f(
                    depthReprojectProgram.uVanillaLinParams,
                    VANILLA_NEAR * vanillaFar,
                    vanillaFar,
                    vanillaFar - VANILLA_NEAR);
            GL20.glUniform4f(
                    depthReprojectProgram.uLodProjParams,
                    LOD_NEAR,
                    lodFar,
                    lodFar / lodSpan,
                    (LOD_NEAR * lodFar) / lodSpan);
            GL30.glBindVertexArray(depthReprojectProgram.emptyVao);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            depthCleared = true;
            GL11.glColorMask(true, true, true, true);

            // 3. Sync R32UI readiness mask on unit 0 and GL_TEXTURE_2D_ARRAY block textures on unit 2 (never clobber unit 1!)
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            readinessMask.syncFrom(readinessTracker);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, readinessMask.textureId());
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            blockTextureArray.syncFrom(colorLookup);
            GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, blockTextureArray.textureId());

            // 4. Precompute ALL per-frame lighting, fog, weather, and masking constants ONCE on CPU!
            int readinessOriginX = readinessTracker.originChunkX();
            int readinessOriginZ = readinessTracker.originChunkZ();
            float maxMaskR2 = maxMaskR * maxMaskR;
            float immediateMaskEnabled = (maskedRd >= 3) ? 1.0f : 0.0f;

            float[] fogColor = (irisActive && cachedIrisFogValid)
                    ? cachedIrisFogColor
                    : RenderSystem.getShaderFogColor();
            float partialTick = event.getPartialTick().getGameTimeDeltaPartialTick(false);
            float gamma = clamp(mc.options.gamma().get().floatValue(), 0.0f, 1.0f);
            boolean hasSkyLight = level.dimensionType().hasSkyLight();
            float tintR;
            float tintG;
            float tintB;
            float rainLevel;
            float thunderLevel;
            float weatherDim;
            float dayFactor;
            float nightFactor;
            float sunsetFactor;
            float sunContrast;
            float stormDesat;

            if (hasSkyLight) {
                float skyDarken = clamp(level.getSkyDarken(partialTick), 0.18f, 1.0f);
                float skyDayFactor = clamp((skyDarken - 0.20f) / 0.80f, 0.0f, 1.0f);
                float baseLight = lerp(0.16f + (0.09f * gamma), 1.0f, (float) Math.pow(skyDayFactor, 0.68));
                float sunsetGlow = 4.0f * skyDayFactor * (1.0f - skyDayFactor);
                tintR = baseLight * lerp(0.82f, 1.0f, skyDayFactor);
                tintG = baseLight * lerp(0.88f, 1.0f, skyDayFactor);
                tintB = baseLight * lerp(1.18f, 1.0f, skyDayFactor);
                tintR = clamp(lerp(tintR, Math.max(tintR, fogColor[0] * 0.95f), sunsetGlow * 0.28f), 0.14f, 1.0f);
                tintG = clamp(lerp(tintG, Math.max(tintG, fogColor[1] * 0.95f), sunsetGlow * 0.28f), 0.15f, 1.0f);
                tintB = clamp(lerp(tintB, Math.max(tintB, fogColor[2] * 0.95f), sunsetGlow * 0.28f), 0.20f, 1.0f);

                rainLevel = clamp(level.getRainLevel(partialTick), 0.0f, 1.0f);
                thunderLevel = clamp(level.getThunderLevel(partialTick), 0.0f, 1.0f);
                weatherDim = lerp(1.0f, 0.82f, rainLevel) * lerp(1.0f, 0.80f, thunderLevel);
                dayFactor = clamp((tintR - 0.18f) / 0.82f, 0.0f, 1.0f);
                nightFactor = clamp(1.0f - dayFactor, 0.0f, 1.0f);
                sunsetFactor = 4.0f * dayFactor * (1.0f - dayFactor);
                sunContrast = 1.0f - rainLevel * 0.72f;
                stormDesat = rainLevel * 0.14f + thunderLevel * 0.10f;
            } else if (level.dimensionType().hasCeiling()) {
                // Nether: warm ambient cavern illumination with zero sun/weather cycle
                float netherAmp = lerp(0.48f, 0.74f, gamma);
                tintR = clamp(netherAmp * 1.08f, 0.28f, 0.95f);
                tintG = clamp(netherAmp * 0.88f, 0.22f, 0.85f);
                tintB = clamp(netherAmp * 0.82f, 0.20f, 0.80f);
                rainLevel = 0.0f;
                thunderLevel = 0.0f;
                weatherDim = 1.0f;
                dayFactor = 0.35f;
                nightFactor = 0.0f;
                sunsetFactor = 0.0f;
                sunContrast = 0.15f;
                stormDesat = 0.0f;
            } else {
                // End: crisp neutral-violet ambient light over the void
                float endAmp = lerp(0.54f, 0.80f, gamma);
                tintR = clamp(endAmp * 0.96f, 0.30f, 0.92f);
                tintG = clamp(endAmp * 0.94f, 0.30f, 0.90f);
                tintB = clamp(endAmp * 1.05f, 0.34f, 0.98f);
                rainLevel = 0.0f;
                thunderLevel = 0.0f;
                weatherDim = 1.0f;
                dayFactor = 0.45f;
                nightFactor = 0.0f;
                sunsetFactor = 0.0f;
                sunContrast = 0.20f;
                stormDesat = 0.0f;
            }

            float sunAngle = level.getSunAngle(partialTick);
            float sx = (float) -Math.sin(sunAngle);
            float sy;
            float sz;
            if (irisActive && Math.abs(sunPathRotationDeg) > 0.01f) {
                double rotRad = Math.toRadians(sunPathRotationDeg);
                float syRaw = (float) Math.cos(sunAngle);
                sy = (float) (syRaw * Math.cos(rotRad));
                sz = (float) (syRaw * Math.sin(rotRad));
            } else {
                sy = (float) Math.cos(sunAngle);
                sz = 0.25f;
            }
            if (sy < 0.05f) {
                sx = -sx;
                sy = Math.max(0.25f, -sy);
                if (irisActive) {
                    sz = -sz;
                }
            }
            float invSunLen = 1.0f / (float) Math.sqrt((sx * sx) + (sy * sy) + (sz * sz));
            float sunDirX = sx * invSunLen;
            float sunDirY = sy * invSunLen;
            float sunDirZ = sz * invSunLen;

            float detailScale = clamp(textureDetailStrength, 0.0f, 1.5f);
            float gradScale = (detailScale > 1.0f) ? (1.0f / detailScale) : 1.0f;

            float vanillaFogStart = (irisActive && cachedIrisFogValid)
                    ? cachedIrisFogStart
                    : RenderSystem.getShaderFogStart();
            float vanillaFogEnd = (irisActive && cachedIrisFogValid)
                    ? cachedIrisFogEnd
                    : RenderSystem.getShaderFogEnd();
            boolean inFluid = (irisActive && cachedIrisFogValid)
                    ? cachedIrisInFluid
                    : (camera.getFluidInCamera() != FogType.NONE);
            float lodMaxBlocks = lodRenderDistanceChunks * 16.0f;
            boolean closeSpecialFog = inFluid || vanillaFogEnd < 64.0f;
            float fogStart = closeSpecialFog ? Math.min(vanillaFogStart, 32.0f) : (lodMaxBlocks * 0.82f);
            float fogEnd = closeSpecialFog ? Math.min(vanillaFogEnd, 64.0f) : (lodMaxBlocks * 1.08f);
            float invFogRange = 1.0f / Math.max(1.0f, fogEnd - fogStart);
            // Guarantee strictly increasing smoothstep edges (aerialStart < aerialEnd) even in lava/blindness where fogStart <= 0
            float aerialStart = Math.max(0.0f, fogStart * 0.45f);
            float aerialEnd = Math.max(aerialStart + 1.0f, fogEnd * 0.98f);
            float effectiveFogAlpha = closeSpecialFog
                    ? fogColor[3]
                    : (fogColor[3] * clamp(lodFogIntensity, 0.0f, 1.0f));
            float weatherMistScale = (effectiveFogAlpha >= 0.001f)
                    ? ((rainLevel * 0.24f + thunderLevel * 0.16f) * clamp(effectiveFogAlpha + 0.35f, 0.0f, 1.0f))
                    : 0.0f;

            float invVpW = 1.0f / Math.max(1.0f, (float) mainTarget.viewWidth);
            float invVpH = 1.0f / Math.max(1.0f, (float) mainTarget.viewHeight);
            float irisExposure = Math.max(0.35f, clamp(irisShaderBrightness, 0.5f, 1.6f));
            float irisSunR = lerp(1.06f, 1.18f, sunsetFactor) * 1.12f;
            float irisSunG = lerp(1.01f, 0.86f, sunsetFactor) * 1.12f;
            float irisSunB = lerp(0.94f, 0.58f, sunsetFactor) * 1.12f;

            int activeIndirectBuf = 0;
            int activeMetaSsbo = 0;
            if (useMdi) {
                // Pack and upload ALL arenas' opaque + water MDI commands & SSBO metadata into next triple-buffered ring slot!
                uploadAllArenaMdiBuffers(arenas, camPos);
                activeIndirectBuf = indirectBufferRing[mdiRingIndex];
                activeMetaSsbo = tileMetaSsboRing[mdiRingIndex];
                GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, activeIndirectBuf);
            }

            // 5. Configure GL state for hardware Early-Z programmable quad-pulling terrain rendering
            GL11.glDepthFunc(GL11.GL_LEQUAL);
            GL11.glDepthMask(true);
            GL11.glEnable(GL11.GL_CULL_FACE);
            GL30.glBindVertexArray(arenaCache.emptyVao());

            int draws = 0;

            try (MemoryStack stack = MemoryStack.stackPush()) {
                FloatBuffer matBuf = stack.mallocFloat(16);
                lodViewProjMat.get(matBuf);

                // Pass 1: Opaque terrain and submerged seafloors (specialized opaque shader variant!)
                if (anyOpaque) {
                    GL11.glDisable(GL11.GL_BLEND);
                    LodShaderProgram.Variant opaqueVar = shaderProgram.variant(false, irisActive);
                    opaqueVar.use();
                    uploadSharedUniforms(
                            opaqueVar, matBuf, minBuildHeight, readinessOriginX, readinessOriginZ,
                            maxMaskR2, maxMaskBlocks2, immediateMaskEnabled,
                            tintR, tintG, tintB, sunDirX, sunDirY, sunDirZ,
                            weatherDim, dayFactor, nightFactor, sunContrast,
                            fogColor[0], fogColor[1], fogColor[2], effectiveFogAlpha,
                            fogStart, invFogRange, aerialStart, aerialEnd,
                            detailScale, gradScale, stormDesat, weatherMistScale,
                            irisActive, invVpW, invVpH, irisExposure, irisSunR, irisSunG, irisSunB);

                    for (int i = 0, n = arenas.size(); i < n; i++) {
                        TileArenaCache.ArenaBucket bucket = arenas.get(i);
                        if (useMdi) {
                            int drawCount = arenaOpaqueDrawCount[i];
                            if (drawCount <= 0) {
                                continue;
                            }
                            GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, bucket.quadBuffer());
                            GL30.glBindBufferRange(
                                    GL43.GL_SHADER_STORAGE_BUFFER, 0, activeMetaSsbo,
                                    arenaOpaqueMetaOff[i], (long) drawCount * TILE_META_BYTES);
                            GL43.glMultiDrawArraysIndirect(
                                    GL11.GL_TRIANGLES, arenaOpaqueCmdOff[i], drawCount, INDIRECT_CMD_BYTES);
                            draws++;
                        } else {
                            List<TileArenaCache.TileArenaEntry> list = bucket.visiblePass();
                            if (list.isEmpty()) {
                                continue;
                            }
                            draws += drawArenaPassFallback(opaqueVar, bucket, list, false, camPos);
                        }
                    }
                }

                // Pass 1.5: Alpha-cutout 2-quad crossed grass, flowers, ferns, crops & bushes (double-sided, depth-tested against Pass 1!)
                if (anyCutout) {
                    GL11.glDisable(GL11.GL_BLEND);
                    GL11.glDisable(GL11.GL_CULL_FACE);
                    LodShaderProgram.Variant cutoutVar = shaderProgram.variant(false, true, irisActive);
                    cutoutVar.use();
                    uploadSharedUniforms(
                            cutoutVar, matBuf, minBuildHeight, readinessOriginX, readinessOriginZ,
                            maxMaskR2, maxMaskBlocks2, immediateMaskEnabled,
                            tintR, tintG, tintB, sunDirX, sunDirY, sunDirZ,
                            weatherDim, dayFactor, nightFactor, sunContrast,
                            fogColor[0], fogColor[1], fogColor[2], effectiveFogAlpha,
                            fogStart, invFogRange, aerialStart, aerialEnd,
                            detailScale, gradScale, stormDesat, weatherMistScale,
                            irisActive, invVpW, invVpH, irisExposure, irisSunR, irisSunG, irisSunB);

                    for (int i = 0, n = arenas.size(); i < n; i++) {
                        TileArenaCache.ArenaBucket bucket = arenas.get(i);
                        if (useMdi) {
                            int drawCount = arenaCutoutDrawCount[i];
                            if (drawCount <= 0) {
                                continue;
                            }
                            GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, bucket.quadBuffer());
                            GL30.glBindBufferRange(
                                    GL43.GL_SHADER_STORAGE_BUFFER, 0, activeMetaSsbo,
                                    arenaCutoutMetaOff[i], (long) drawCount * TILE_META_BYTES);
                            GL43.glMultiDrawArraysIndirect(
                                    GL11.GL_TRIANGLES, arenaCutoutCmdOff[i], drawCount, INDIRECT_CMD_BYTES);
                            draws++;
                        } else {
                            List<TileArenaCache.TileArenaEntry> list = bucket.cutoutPass();
                            if (list.isEmpty()) {
                                continue;
                            }
                            draws += drawArenaCutoutFallback(cutoutVar, bucket, list, camPos);
                        }
                    }
                    GL11.glEnable(GL11.GL_CULL_FACE);
                }

                // Pass 2: Translucent water over rendered seafloors (specialized water shader variant!)
                if (anyWater) {
                    GL11.glEnable(GL11.GL_BLEND);
                    GL14.glBlendEquation(GL14.GL_FUNC_ADD);
                    GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
                    GL11.glDepthMask(true);

                    LodShaderProgram.Variant waterVar = shaderProgram.variant(true, irisActive);
                    waterVar.use();
                    uploadSharedUniforms(
                            waterVar, matBuf, minBuildHeight, readinessOriginX, readinessOriginZ,
                            maxMaskR2, maxMaskBlocks2, immediateMaskEnabled,
                            tintR, tintG, tintB, sunDirX, sunDirY, sunDirZ,
                            weatherDim, dayFactor, nightFactor, sunContrast,
                            fogColor[0], fogColor[1], fogColor[2], effectiveFogAlpha,
                            fogStart, invFogRange, aerialStart, aerialEnd,
                            detailScale, gradScale, stormDesat, weatherMistScale,
                            irisActive, invVpW, invVpH, irisExposure, irisSunR, irisSunG, irisSunB);

                    float timeSec = (float) ((System.nanoTime() * 1.0e-9) % 3600.0);
                    float specScale = lerp(0.14f, irisActive ? 0.65f : 0.42f, dayFactor) * (1.0f - rainLevel * 0.80f);
                    float sunGlowScale = (0.18f + 0.25f * sunsetFactor) * dayFactor * (1.0f - rainLevel * 0.75f);
                    GL20.glUniform1f(waterVar.uTimeSec, timeSec);
                    GL20.glUniform4f(waterVar.uWaterParams, weatherDim, specScale, sunGlowScale, sunsetFactor);

                    for (int i = 0, n = arenas.size(); i < n; i++) {
                        TileArenaCache.ArenaBucket bucket = arenas.get(i);
                        if (useMdi) {
                            int drawCount = arenaWaterDrawCount[i];
                            if (drawCount <= 0) {
                                continue;
                            }
                            GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, bucket.quadBuffer());
                            GL30.glBindBufferRange(
                                    GL43.GL_SHADER_STORAGE_BUFFER, 0, activeMetaSsbo,
                                    arenaWaterMetaOff[i], (long) drawCount * TILE_META_BYTES);
                            GL43.glMultiDrawArraysIndirect(
                                    GL11.GL_TRIANGLES, arenaWaterCmdOff[i], drawCount, INDIRECT_CMD_BYTES);
                            draws++;
                        } else {
                            List<TileArenaCache.TileArenaEntry> list = bucket.waterPass();
                            if (list.isEmpty()) {
                                continue;
                            }
                            draws += drawArenaPassFallback(waterVar, bucket, list, true, camPos);
                        }
                    }
                }
            }

            this.lastVisibleTiles = visibleTileCount;
            this.lastDrawCalls = draws;
        } finally {
            if (depthCleared) {
                // Restore untouched vanilla depth buffer so translucent water, entities, weather, clouds, and hand match vanilla
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, depthCopyFbo);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, mainTarget.frameBufferId);
                GL30.glBlitFramebuffer(
                        0, 0, depthCopyWidth, depthCopyHeight,
                        0, 0, mainTarget.viewWidth, mainTarget.viewHeight,
                        GL11.GL_DEPTH_BUFFER_BIT, GL11.GL_NEAREST);
            }
            stateBackup.restore();
        }
    }

    private void uploadSharedUniforms(
            LodShaderProgram.Variant var,
            FloatBuffer matBuf,
            int minBuildHeight,
            int readinessOriginX,
            int readinessOriginZ,
            float maxMaskR2,
            float maxMaskBlocks2,
            float immediateMaskEnabled,
            float tintR,
            float tintG,
            float tintB,
            float sunDirX,
            float sunDirY,
            float sunDirZ,
            float weatherDim,
            float dayFactor,
            float nightFactor,
            float sunContrast,
            float fogR,
            float fogG,
            float fogB,
            float fogA,
            float fogStart,
            float invFogRange,
            float aerialStart,
            float aerialEnd,
            float detailScale,
            float gradScale,
            float stormDesat,
            float weatherMistScale,
            boolean irisActive,
            float invVpW,
            float invVpH,
            float irisExposure,
            float irisSunR,
            float irisSunG,
            float irisSunB) {
        GL20.glUniformMatrix4fv(var.uLodViewProj, false, matBuf);
        GL20.glUniform1i(var.uMinBuildHeight, minBuildHeight);
        GL20.glUniform2i(var.uReadinessOrigin, readinessOriginX, readinessOriginZ);
        float maxTexLayer = (float) Math.max(0, blockTextureArray.uploadedLayerCount() - 1);
        GL20.glUniform4f(var.uMaskParams, maxMaskR2, maxMaskBlocks2, immediateMaskEnabled, maxTexLayer);
        GL20.glUniform3f(var.uSkyLightTint, tintR, tintG, tintB);
        GL20.glUniform3f(var.uSunDir, sunDirX, sunDirY, sunDirZ);
        GL20.glUniform4f(var.uLightingParams, weatherDim, dayFactor, nightFactor, sunContrast);
        GL20.glUniform4f(var.uFogColor, fogR, fogG, fogB, fogA);
        GL20.glUniform4f(var.uFogParams, fogStart, invFogRange, aerialStart, aerialEnd);
        GL20.glUniform4f(var.uRenderParams, detailScale, gradScale, stormDesat, weatherMistScale);
        GL20.glUniform1i(var.uDebugOverlay, debugOverlayMode);
        if (irisActive) {
            GL20.glUniform2f(var.uInvViewportSize, invVpW, invVpH);
            GL20.glUniform1f(var.uIrisExposure, irisExposure);
            if (var.uIrisSunColor >= 0) {
                GL20.glUniform3f(var.uIrisSunColor, irisSunR, irisSunG, irisSunB);
            }
        }
    }

    private void uploadAllArenaMdiBuffers(List<TileArenaCache.ArenaBucket> arenas, Vec3 camPos) {
        int arenaCount = arenas.size();
        if (arenaCount > arenaOpaqueCmdOff.length) {
            int newLen = Math.max(16, arenaCount * 2);
            arenaOpaqueCmdOff = new int[newLen];
            arenaOpaqueMetaOff = new int[newLen];
            arenaOpaqueDrawCount = new int[newLen];
            arenaCutoutCmdOff = new int[newLen];
            arenaCutoutMetaOff = new int[newLen];
            arenaCutoutDrawCount = new int[newLen];
            arenaWaterCmdOff = new int[newLen];
            arenaWaterMetaOff = new int[newLen];
            arenaWaterDrawCount = new int[newLen];
        }

        double camX = camPos.x;
        double camY = camPos.y;
        double camZ = camPos.z;
        int align = ssboOffsetAlign;
        int totalCmdBytes = 0;
        int totalMetaBytes = 0;
        for (int i = 0; i < arenaCount; i++) {
            TileArenaCache.ArenaBucket b = arenas.get(i);
            arenaOpaqueDrawCount[i] = 0;
            arenaCutoutDrawCount[i] = 0;
            arenaWaterDrawCount[i] = 0;
            int opqDraws = b.visiblePass().isEmpty() ? 0 : countSliceDraws(b.visiblePass(), false, camX, camY, camZ);
            if (opqDraws > 0) {
                totalMetaBytes = alignUp(totalMetaBytes, align);
                arenaOpaqueCmdOff[i] = totalCmdBytes;
                arenaOpaqueMetaOff[i] = totalMetaBytes;
                arenaOpaqueDrawCount[i] = opqDraws;
                totalCmdBytes += opqDraws * INDIRECT_CMD_BYTES;
                totalMetaBytes += opqDraws * TILE_META_BYTES;
            }
            int cutDraws = b.cutoutPass().size();
            if (cutDraws > 0) {
                totalMetaBytes = alignUp(totalMetaBytes, align);
                arenaCutoutCmdOff[i] = totalCmdBytes;
                arenaCutoutMetaOff[i] = totalMetaBytes;
                arenaCutoutDrawCount[i] = cutDraws;
                totalCmdBytes += cutDraws * INDIRECT_CMD_BYTES;
                totalMetaBytes += cutDraws * TILE_META_BYTES;
            }
            int watDraws = b.waterPass().isEmpty() ? 0 : countSliceDraws(b.waterPass(), true, camX, camY, camZ);
            if (watDraws > 0) {
                totalMetaBytes = alignUp(totalMetaBytes, align);
                arenaWaterCmdOff[i] = totalCmdBytes;
                arenaWaterMetaOff[i] = totalMetaBytes;
                arenaWaterDrawCount[i] = watDraws;
                totalCmdBytes += watDraws * INDIRECT_CMD_BYTES;
                totalMetaBytes += watDraws * TILE_META_BYTES;
            }
        }
        if (totalCmdBytes == 0) {
            return;
        }

        ensureMdiByteCapacity(totalCmdBytes, totalMetaBytes);
        long cmdBaseAddr = MemoryUtil.memAddress(indirectStaging);
        long metaBaseAddr = MemoryUtil.memAddress(metaStaging);

        for (int i = 0; i < arenaCount; i++) {
            TileArenaCache.ArenaBucket b = arenas.get(i);
            if (arenaOpaqueDrawCount[i] > 0) {
                writeMdiSliceUnsafe(
                        b.visiblePass(), false, camX, camY, camZ,
                        cmdBaseAddr + arenaOpaqueCmdOff[i],
                        metaBaseAddr + arenaOpaqueMetaOff[i]);
            }
            if (arenaCutoutDrawCount[i] > 0) {
                writeMdiCutoutUnsafe(
                        b.cutoutPass(), camX, camY, camZ,
                        cmdBaseAddr + arenaCutoutCmdOff[i],
                        metaBaseAddr + arenaCutoutMetaOff[i]);
            }
            if (arenaWaterDrawCount[i] > 0) {
                writeMdiSliceUnsafe(
                        b.waterPass(), true, camX, camY, camZ,
                        cmdBaseAddr + arenaWaterCmdOff[i],
                        metaBaseAddr + arenaWaterMetaOff[i]);
            }
        }

        indirectStaging.position(0).limit(totalCmdBytes);
        metaStaging.position(0).limit(totalMetaBytes);

        // Rotate to the next triple-buffered ring slot so glBufferSubData NEVER stalls on an in-flight GPU frame!
        mdiRingIndex = (mdiRingIndex + 1) % MDI_RING_SIZE;
        GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, indirectBufferRing[mdiRingIndex]);
        GL15.glBufferSubData(GL40.GL_DRAW_INDIRECT_BUFFER, 0L, indirectStaging);

        GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, tileMetaSsboRing[mdiRingIndex]);
        GL15.glBufferSubData(GL43.GL_SHADER_STORAGE_BUFFER, 0L, metaStaging);
    }

    /**
     * Exact CPU half-space visibility mask per tile directional bucket (culls ~50-60% of back-facing vertices before GPU!).
     * Opaque bucket order: 0=+Y, 1=+Z, 2=+X, 3=-Z, 4=-X, 5=-Y.
     * Water bucket order:  0=+Y, 1=+Z, 2=-Z, 3=+X, 4=-X.
     */
    private static int computeDirVisMask(
            TileArenaCache.TileArenaEntry e, boolean waterPass, double camX, double camY, double camZ) {
        double minX = e.tileX * (double) VoxelGreedyMesher.TILE_BLOCK_SIDE;
        double maxX = minX + VoxelGreedyMesher.TILE_BLOCK_SIDE;
        double minZ = e.tileZ * (double) VoxelGreedyMesher.TILE_BLOCK_SIDE;
        double maxZ = minZ + VoxelGreedyMesher.TILE_BLOCK_SIDE;
        int mask = 0;
        if (camY > e.minWorldY - 0.5) mask |= (1 << 0);
        if (camZ > minZ - 0.5) mask |= (1 << 1);
        if (waterPass) {
            if (camZ < maxZ + 0.5) mask |= (1 << 2);
            if (camX > minX - 0.5) mask |= (1 << 3);
            if (camX < maxX + 0.5) mask |= (1 << 4);
        } else {
            if (camX > minX - 0.5) mask |= (1 << 2);
            if (camZ < maxZ + 0.5) mask |= (1 << 3);
            if (camX < maxX + 0.5) mask |= (1 << 4);
            if (camY < e.maxWorldY + 0.5) mask |= (1 << 5);
        }
        return mask;
    }

    private static int countSliceDraws(
            List<TileArenaCache.TileArenaEntry> entries,
            boolean waterPass,
            double camX,
            double camY,
            double camZ) {
        int totalDraws = 0;
        for (int i = 0, count = entries.size(); i < count; i++) {
            TileArenaCache.TileArenaEntry e = entries.get(i);
            int[] dirQuads = waterPass ? e.waterDirQuads : e.opaqueDirQuads;
            if (dirQuads == null) {
                totalDraws++;
                continue;
            }
            int visMask = computeDirVisMask(e, waterPass, camX, camY, camZ);
            boolean inRun = false;
            for (int b = 0, len = dirQuads.length; b < len; b++) {
                if (dirQuads[b] <= 0) {
                    continue;
                }
                if ((visMask & (1 << b)) != 0) {
                    if (!inRun) {
                        totalDraws++;
                        inRun = true;
                    }
                } else {
                    inRun = false;
                }
            }
        }
        return totalDraws;
    }

    private static void writeMdiCutoutUnsafe(
            List<TileArenaCache.TileArenaEntry> entries,
            double camX,
            double camY,
            double camZ,
            long cmdPtr,
            long metaPtr) {
        float relY = (float) (-camY);
        for (int i = 0, count = entries.size(); i < count; i++) {
            TileArenaCache.TileArenaEntry e = entries.get(i);
            int baseQuad = e.baseQuad + e.opaqueQuadCount;
            float relX = (float) ((e.tileX * (double) VoxelGreedyMesher.TILE_BLOCK_SIDE) - camX);
            float relZ = (float) ((e.tileZ * (double) VoxelGreedyMesher.TILE_BLOCK_SIDE) - camZ);
            int tileChunkX = e.tileX * VoxelGreedyMesher.TILE_CHUNK_SIDE;
            int tileChunkZ = e.tileZ * VoxelGreedyMesher.TILE_CHUNK_SIDE;
            int mayMaskInt = e.mayBeMasked ? 1 : 0;
            writeSingleMdiCmd(cmdPtr, metaPtr, e.cutoutIndexCount, baseQuad * 6, relX, relY, relZ, tileChunkX, tileChunkZ, mayMaskInt);
            cmdPtr += INDIRECT_CMD_BYTES;
            metaPtr += TILE_META_BYTES;
        }
    }

    private static void writeMdiSliceUnsafe(
            List<TileArenaCache.TileArenaEntry> entries,
            boolean waterPass,
            double camX,
            double camY,
            double camZ,
            long cmdPtr,
            long metaPtr) {
        float relY = (float) (-camY);
        for (int i = 0, count = entries.size(); i < count; i++) {
            TileArenaCache.TileArenaEntry e = entries.get(i);
            int baseQuad = waterPass ? (e.baseQuad + e.opaqueQuadCount + e.cutoutQuadCount) : e.baseQuad;
            float relX = (float) ((e.tileX * (double) VoxelGreedyMesher.TILE_BLOCK_SIDE) - camX);
            float relZ = (float) ((e.tileZ * (double) VoxelGreedyMesher.TILE_BLOCK_SIDE) - camZ);
            int tileChunkX = e.tileX * VoxelGreedyMesher.TILE_CHUNK_SIDE;
            int tileChunkZ = e.tileZ * VoxelGreedyMesher.TILE_CHUNK_SIDE;
            int mayMaskInt = e.mayBeMasked ? 1 : 0;

            int[] dirQuads = waterPass ? e.waterDirQuads : e.opaqueDirQuads;
            if (dirQuads == null) {
                int vertCount = waterPass ? (e.indexCount - e.opaqueIndexCount - e.cutoutIndexCount) : e.opaqueIndexCount;
                writeSingleMdiCmd(cmdPtr, metaPtr, vertCount, baseQuad * 6, relX, relY, relZ, tileChunkX, tileChunkZ, mayMaskInt);
                cmdPtr += INDIRECT_CMD_BYTES;
                metaPtr += TILE_META_BYTES;
                continue;
            }

            int visMask = computeDirVisMask(e, waterPass, camX, camY, camZ);
            int quadOffset = 0;
            int runStartQuad = -1;
            int runQuads = 0;
            for (int b = 0, len = dirQuads.length; b < len; b++) {
                int q = dirQuads[b];
                if (q <= 0) {
                    continue; // Empty directional bucket never splits an adjacent visible run!
                }
                if ((visMask & (1 << b)) != 0) {
                    if (runStartQuad < 0) {
                        runStartQuad = quadOffset;
                    }
                    runQuads += q;
                } else if (runQuads > 0) {
                    writeSingleMdiCmd(
                            cmdPtr, metaPtr, runQuads * 6, (baseQuad + runStartQuad) * 6,
                            relX, relY, relZ, tileChunkX, tileChunkZ, mayMaskInt);
                    cmdPtr += INDIRECT_CMD_BYTES;
                    metaPtr += TILE_META_BYTES;
                    runStartQuad = -1;
                    runQuads = 0;
                }
                quadOffset += q;
            }
            if (runQuads > 0) {
                writeSingleMdiCmd(
                        cmdPtr, metaPtr, runQuads * 6, (baseQuad + runStartQuad) * 6,
                        relX, relY, relZ, tileChunkX, tileChunkZ, mayMaskInt);
                cmdPtr += INDIRECT_CMD_BYTES;
                metaPtr += TILE_META_BYTES;
            }
        }
    }

    private static void writeSingleMdiCmd(
            long cmdPtr,
            long metaPtr,
            int vertCount,
            int firstVertex,
            float relX,
            float relY,
            float relZ,
            int tileChunkX,
            int tileChunkZ,
            int mayMaskInt) {
        // 16-byte DrawArraysIndirectCommand (count, instanceCount, first, baseInstance) — ZERO index buffer!
        MemoryUtil.memPutInt(cmdPtr, vertCount);
        MemoryUtil.memPutInt(cmdPtr + 4L, 1);
        MemoryUtil.memPutInt(cmdPtr + 8L, firstVertex);
        MemoryUtil.memPutInt(cmdPtr + 12L, 0);

        MemoryUtil.memPutFloat(metaPtr, relX);
        MemoryUtil.memPutFloat(metaPtr + 4L, relY);
        MemoryUtil.memPutFloat(metaPtr + 8L, relZ);
        MemoryUtil.memPutFloat(metaPtr + 12L, 0.0f);
        MemoryUtil.memPutInt(metaPtr + 16L, tileChunkX);
        MemoryUtil.memPutInt(metaPtr + 20L, tileChunkZ);
        MemoryUtil.memPutInt(metaPtr + 24L, mayMaskInt);
        MemoryUtil.memPutInt(metaPtr + 28L, 0);
    }

    private int drawArenaCutoutFallback(
            LodShaderProgram.Variant var,
            TileArenaCache.ArenaBucket bucket,
            List<TileArenaCache.TileArenaEntry> entries,
            Vec3 camPos) {
        int count = entries.size();
        int draws = 0;
        GL13.glActiveTexture(GL13.GL_TEXTURE4);
        GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, bucket.quadTexBuffer());
        double camX = camPos.x;
        double camY = camPos.y;
        double camZ = camPos.z;
        float relY = (float) (-camY);
        for (int i = 0; i < count; i++) {
            TileArenaCache.TileArenaEntry e = entries.get(i);
            int baseQuad = e.baseQuad + e.opaqueQuadCount;
            float relX = (float) ((e.tileX * (double) VoxelGreedyMesher.TILE_BLOCK_SIDE) - camX);
            float relZ = (float) ((e.tileZ * (double) VoxelGreedyMesher.TILE_BLOCK_SIDE) - camZ);
            GL20.glUniform3f(var.uTileRelOrigin, relX, relY, relZ);
            GL20.glUniform3i(
                    var.uTileChunkOrigin,
                    e.tileX * VoxelGreedyMesher.TILE_CHUNK_SIDE,
                    e.tileZ * VoxelGreedyMesher.TILE_CHUNK_SIDE,
                    e.mayBeMasked ? 1 : 0);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, baseQuad * 6, e.cutoutIndexCount);
            draws++;
        }
        return draws;
    }

    private int drawArenaPassFallback(
            LodShaderProgram.Variant var,
            TileArenaCache.ArenaBucket bucket,
            List<TileArenaCache.TileArenaEntry> entries,
            boolean waterPass,
            Vec3 camPos) {
        int count = entries.size();
        int draws = 0;
        GL13.glActiveTexture(GL13.GL_TEXTURE4);
        GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, bucket.quadTexBuffer());
        double camX = camPos.x;
        double camY = camPos.y;
        double camZ = camPos.z;
        float relY = (float) (-camY);
        for (int i = 0; i < count; i++) {
            TileArenaCache.TileArenaEntry e = entries.get(i);
            int baseQuad = waterPass ? (e.baseQuad + e.opaqueQuadCount + e.cutoutQuadCount) : e.baseQuad;
            float relX = (float) ((e.tileX * (double) VoxelGreedyMesher.TILE_BLOCK_SIDE) - camX);
            float relZ = (float) ((e.tileZ * (double) VoxelGreedyMesher.TILE_BLOCK_SIDE) - camZ);
            int[] dirQuads = waterPass ? e.waterDirQuads : e.opaqueDirQuads;

            if (dirQuads == null) {
                int vertCount = waterPass ? (e.indexCount - e.opaqueIndexCount - e.cutoutIndexCount) : e.opaqueIndexCount;
                GL20.glUniform3f(var.uTileRelOrigin, relX, relY, relZ);
                GL20.glUniform3i(
                        var.uTileChunkOrigin,
                        e.tileX * VoxelGreedyMesher.TILE_CHUNK_SIDE,
                        e.tileZ * VoxelGreedyMesher.TILE_CHUNK_SIDE,
                        e.mayBeMasked ? 1 : 0);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, baseQuad * 6, vertCount);
                draws++;
                continue;
            }

            int visMask = computeDirVisMask(e, waterPass, camX, camY, camZ);
            boolean uniformsBound = false;
            int quadOffset = 0;
            int runStartQuad = -1;
            int runQuads = 0;
            for (int b = 0, len = dirQuads.length; b < len; b++) {
                int q = dirQuads[b];
                if (q <= 0) {
                    continue;
                }
                if ((visMask & (1 << b)) != 0) {
                    if (runStartQuad < 0) {
                        runStartQuad = quadOffset;
                    }
                    runQuads += q;
                } else if (runQuads > 0) {
                    if (!uniformsBound) {
                        GL20.glUniform3f(var.uTileRelOrigin, relX, relY, relZ);
                        GL20.glUniform3i(
                                var.uTileChunkOrigin,
                                e.tileX * VoxelGreedyMesher.TILE_CHUNK_SIDE,
                                e.tileZ * VoxelGreedyMesher.TILE_CHUNK_SIDE,
                                e.mayBeMasked ? 1 : 0);
                        uniformsBound = true;
                    }
                    GL11.glDrawArrays(GL11.GL_TRIANGLES, (baseQuad + runStartQuad) * 6, runQuads * 6);
                    draws++;
                    runStartQuad = -1;
                    runQuads = 0;
                }
                quadOffset += q;
            }
            if (runQuads > 0) {
                if (!uniformsBound) {
                    GL20.glUniform3f(var.uTileRelOrigin, relX, relY, relZ);
                    GL20.glUniform3i(
                            var.uTileChunkOrigin,
                            e.tileX * VoxelGreedyMesher.TILE_CHUNK_SIDE,
                            e.tileZ * VoxelGreedyMesher.TILE_CHUNK_SIDE,
                            e.mayBeMasked ? 1 : 0);
                }
                GL11.glDrawArrays(GL11.GL_TRIANGLES, (baseQuad + runStartQuad) * 6, runQuads * 6);
                draws++;
            }
        }
        return draws;
    }

    private static int alignUp(int value, int alignment) {
        int rem = value % alignment;
        return rem == 0 ? value : value + (alignment - rem);
    }

    private void scheduleTiles360(
            LodTileMeshCoordinator coordinator,
            int camChunkX,
            int camChunkZ,
            int camTileX,
            int camTileZ,
            int tileRadius,
            int lodRenderDistanceChunks,
            int minBuildHeight) {
        int maxInFlight = coordinator.activeMaxInFlightBuilds();
        if (coordinator.inFlightCount() >= maxInFlight) {
            return;
        }
        coordinator.scheduleDirtyQueue(camChunkX, camChunkZ, lodRenderDistanceChunks, minBuildHeight);
        if (coordinator.inFlightCount() >= maxInFlight) {
            return;
        }

        boolean radiusChanged = spiralCachedRadius != tileRadius || spiralTileOffsets.length == 0;
        if (spiralAnchorTileX != camTileX || spiralAnchorTileZ != camTileZ || radiusChanged) {
            spiralAnchorTileX = camTileX;
            spiralAnchorTileZ = camTileZ;
            if (radiusChanged) {
                spiralCachedRadius = tileRadius;
                // Relative tile offsets depend ONLY on tileRadius — never rebuild/sort on tile boundary crossings!
                spiralTileOffsets = TurboLodPreloader.buildTileSpiralOffsets(0, tileRadius);
            }
            spiralCursor = 0;
        }
        int total = spiralTileOffsets.length;
        if (total == 0) {
            return;
        }
        int maxScans = coordinator.isStartupBurstActive() ? (MAX_SPIRAL_SCANS_PER_FRAME * 2) : MAX_SPIRAL_SCANS_PER_FRAME;
        int scans = Math.min(total, maxScans);
        for (int i = 0; i < scans && coordinator.inFlightCount() < maxInFlight; i++) {
            if (spiralCursor >= total) {
                spiralCursor = 0;
            }
            long off = spiralTileOffsets[spiralCursor++];
            int tx = spiralAnchorTileX + ChunkPos.getX(off);
            int tz = spiralAnchorTileZ + ChunkPos.getZ(off);
            if (VoxelGreedyMesher.nearestChunkChebyshevDistance(camChunkX, camChunkZ, tx, tz) <= lodRenderDistanceChunks) {
                coordinator.tryScheduleTile(tx, tz, camChunkX, camChunkZ, minBuildHeight, false);
            }
        }
    }

    private void ensureMdiByteCapacity(int neededCmdBytes, int neededMetaBytes) {
        if (!mdiBuffersCreated) {
            for (int i = 0; i < MDI_RING_SIZE; i++) {
                indirectBufferRing[i] = GL15.glGenBuffers();
                tileMetaSsboRing[i] = GL15.glGenBuffers();
            }
            ssboOffsetAlign = Math.max(32, GL11.glGetInteger(GL43.GL_SHADER_STORAGE_BUFFER_OFFSET_ALIGNMENT));
            mdiBuffersCreated = true;
        }
        if (neededCmdBytes > indirectByteCap) {
            int newCap = Math.max(INITIAL_MDI_CAPACITY * INDIRECT_CMD_BYTES, Integer.highestOneBit(neededCmdBytes) << 1);
            if (indirectStaging != null) {
                MemoryUtil.memFree(indirectStaging);
            }
            indirectStaging = MemoryUtil.memAlloc(newCap).order(ByteOrder.nativeOrder());
            indirectByteCap = newCap;
            for (int i = 0; i < MDI_RING_SIZE; i++) {
                GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, indirectBufferRing[i]);
                GL15.glBufferData(GL40.GL_DRAW_INDIRECT_BUFFER, newCap, GL15.GL_STREAM_DRAW);
            }
        }
        if (neededMetaBytes > metaByteCap) {
            int newCap = Math.max(INITIAL_MDI_CAPACITY * TILE_META_BYTES, Integer.highestOneBit(neededMetaBytes) << 1);
            if (metaStaging != null) {
                MemoryUtil.memFree(metaStaging);
            }
            metaStaging = MemoryUtil.memAlloc(newCap).order(ByteOrder.nativeOrder());
            metaByteCap = newCap;
            for (int i = 0; i < MDI_RING_SIZE; i++) {
                GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, tileMetaSsboRing[i]);
                GL15.glBufferData(GL43.GL_SHADER_STORAGE_BUFFER, newCap, GL15.GL_STREAM_DRAW);
            }
        }
    }

    private void deleteMdiBuffers() {
        if (mdiBuffersCreated) {
            for (int i = 0; i < MDI_RING_SIZE; i++) {
                if (indirectBufferRing[i] != 0) {
                    GL15.glDeleteBuffers(indirectBufferRing[i]);
                    indirectBufferRing[i] = 0;
                }
                if (tileMetaSsboRing[i] != 0) {
                    GL15.glDeleteBuffers(tileMetaSsboRing[i]);
                    tileMetaSsboRing[i] = 0;
                }
            }
            mdiBuffersCreated = false;
            mdiRingIndex = 0;
        }
        if (indirectStaging != null) {
            MemoryUtil.memFree(indirectStaging);
            indirectStaging = null;
        }
        if (metaStaging != null) {
            MemoryUtil.memFree(metaStaging);
            metaStaging = null;
        }
        indirectByteCap = 0;
        metaByteCap = 0;
    }

    private void ensureGlObjects(int width, int height, int mainDepthTexId, boolean stencil, boolean irisActive) {
        if (shaderProgram == null) {
            shaderProgram = new LodShaderProgram();
            if (shaderProgram.isMdiEnabled()) {
                // Query SSBO alignment BEFORE Frame 1 computes MDI buffer offsets!
                ssboOffsetAlign = Math.max(32, GL11.glGetInteger(GL43.GL_SHADER_STORAGE_BUFFER_OFFSET_ALIGNMENT));
            }
        }
        if (depthReprojectProgram == null) {
            depthReprojectProgram = new DepthReprojectProgram();
        }
        if (readinessMask == null) {
            readinessMask = new ReadinessTextureMask();
        }
        if (blockTextureArray == null) {
            blockTextureArray = new BlockTextureArray();
        }

        int desiredDepthFmt;
        if (depthCopyFbo == 0 || depthCopyWidth != width || depthCopyHeight != height || lastMainDepthTexId != mainDepthTexId) {
            desiredDepthFmt = queryDepthInternalFormat(mainDepthTexId, stencil);
            // Always update lastMainDepthTexId so same-format depth swaps never cause per-frame glGetTexLevelParameteri stalls!
            lastMainDepthTexId = mainDepthTexId;
        } else {
            desiredDepthFmt = depthCopyInternalFormat;
        }

        if (depthCopyFbo == 0
                || depthCopyWidth != width
                || depthCopyHeight != height
                || depthCopyInternalFormat != desiredDepthFmt) {
            deleteDepthCopy();
            depthCopyWidth = width;
            depthCopyHeight = height;
            depthCopyInternalFormat = desiredDepthFmt;

            int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
            int prevUnpackPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);

            depthCopyTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, depthCopyTex);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

            int glFormat;
            int glType;
            int attachment;
            if (desiredDepthFmt == GL30.GL_DEPTH24_STENCIL8) {
                glFormat = GL30.GL_DEPTH_STENCIL;
                glType = GL30.GL_UNSIGNED_INT_24_8;
                attachment = GL30.GL_DEPTH_STENCIL_ATTACHMENT;
            } else if (desiredDepthFmt == GL30.GL_DEPTH32F_STENCIL8) {
                glFormat = GL30.GL_DEPTH_STENCIL;
                glType = GL30.GL_FLOAT_32_UNSIGNED_INT_24_8_REV;
                attachment = GL30.GL_DEPTH_STENCIL_ATTACHMENT;
            } else if (desiredDepthFmt == GL30.GL_DEPTH_COMPONENT32F) {
                glFormat = GL11.GL_DEPTH_COMPONENT;
                glType = GL11.GL_FLOAT;
                attachment = GL30.GL_DEPTH_ATTACHMENT;
            } else if (desiredDepthFmt == GL14.GL_DEPTH_COMPONENT32) {
                glFormat = GL11.GL_DEPTH_COMPONENT;
                glType = GL11.GL_UNSIGNED_INT;
                attachment = GL30.GL_DEPTH_ATTACHMENT;
            } else if (desiredDepthFmt == GL14.GL_DEPTH_COMPONENT16) {
                glFormat = GL11.GL_DEPTH_COMPONENT;
                glType = GL11.GL_UNSIGNED_SHORT;
                attachment = GL30.GL_DEPTH_ATTACHMENT;
            } else {
                desiredDepthFmt = GL14.GL_DEPTH_COMPONENT24;
                depthCopyInternalFormat = desiredDepthFmt;
                glFormat = GL11.GL_DEPTH_COMPONENT;
                glType = GL11.GL_UNSIGNED_INT;
                attachment = GL30.GL_DEPTH_ATTACHMENT;
            }
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, desiredDepthFmt, width, height, 0, glFormat, glType, 0L);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevUnpackPbo);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);

            depthCopyFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, depthCopyFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, attachment, GL11.GL_TEXTURE_2D, depthCopyTex, 0);
            GL11.glDrawBuffer(GL11.GL_NONE);
            GL11.glReadBuffer(GL11.GL_NONE);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
        }

        if (irisActive) {
            int skyW = Math.max(1, width >> 1);
            int skyH = Math.max(1, height >> 1);
            if (irisSkyCopyFbo == 0 || irisSkyCopyWidth != skyW || irisSkyCopyHeight != skyH) {
                deleteIrisSkyCopy();
                irisSkyCopyWidth = skyW;
                irisSkyCopyHeight = skyH;

                int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
                int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
                int prevUnpackPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);

                irisSkyCopyTex = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, irisSkyCopyTex);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                // Half-res sky capture capped at mip 5 (4x faster blit & mipmap, 4x less VRAM; mip 5 == full-res mip 6!)
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 5);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, skyW, skyH, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L);
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevUnpackPbo);
                GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);

                irisSkyCopyFbo = GL30.glGenFramebuffers();
                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, irisSkyCopyFbo);
                GL30.glFramebufferTexture2D(
                        GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, irisSkyCopyTex, 0);
                GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
                GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
            }
        } else if (irisSkyCopyFbo != 0) {
            deleteIrisSkyCopy();
        }
    }

    private static int queryDepthInternalFormat(int depthTexId, boolean stencilFallback) {
        if (depthTexId > 0) {
            int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, depthTexId);
            int fmt = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_INTERNAL_FORMAT);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            if (fmt == GL30.GL_DEPTH24_STENCIL8
                    || fmt == GL30.GL_DEPTH32F_STENCIL8
                    || fmt == GL30.GL_DEPTH_COMPONENT32F
                    || fmt == GL14.GL_DEPTH_COMPONENT32
                    || fmt == GL14.GL_DEPTH_COMPONENT24
                    || fmt == GL14.GL_DEPTH_COMPONENT16) {
                return fmt;
            }
        }
        return stencilFallback ? GL30.GL_DEPTH24_STENCIL8 : GL14.GL_DEPTH_COMPONENT24;
    }

    private void deleteDepthCopy() {
        if (depthCopyFbo != 0) {
            GL30.glDeleteFramebuffers(depthCopyFbo);
            depthCopyFbo = 0;
        }
        if (depthCopyTex != 0) {
            GL11.glDeleteTextures(depthCopyTex);
            depthCopyTex = 0;
        }
        depthCopyWidth = 0;
        depthCopyHeight = 0;
        depthCopyInternalFormat = 0;
        lastMainDepthTexId = 0;
    }

    private void deleteIrisSkyCopy() {
        if (irisSkyCopyFbo != 0) {
            GL30.glDeleteFramebuffers(irisSkyCopyFbo);
            irisSkyCopyFbo = 0;
        }
        if (irisSkyCopyTex != 0) {
            GL11.glDeleteTextures(irisSkyCopyTex);
            irisSkyCopyTex = 0;
        }
        irisSkyCopyWidth = 0;
        irisSkyCopyHeight = 0;
        cachedIrisFogValid = false;
    }

    private static boolean isTileBoxInsideSphere3D(
            float minX, float maxX, float minY, float maxY, float minZ, float maxZ, float maxRadiusSq) {
        float dx = Math.max(Math.abs(minX), Math.abs(maxX));
        float dy = Math.max(Math.abs(minY), Math.abs(maxY));
        float dz = Math.max(Math.abs(minZ), Math.abs(maxZ));
        return (dx * dx) + (dy * dy) + (dz * dz) <= maxRadiusSq;
    }

    private static float lerp(float a, float b, float t) {
        return a + ((b - a) * t);
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            clearGpuResources();
            arenaCache.close();
        }
    }

    /**
     * L1-cache-resident 128-bin conservative screen-space horizon occlusion culler (512 bytes, ~0.03 ms/frame).
     * Rasterizes airtight closer solid terrain roofs front-to-back and skips distant tiles guaranteed to lie strictly
     * behind closer mountain ridges before the GPU vertex shader ever sees them.
     */
    public static final class HorizonOccluder {
        public static final int BIN_COUNT = 128;
        private static final float CONSERVATIVE_MARGIN_NDC = 0.025f;
        private final float[] horizonNdcY = new float[BIN_COUNT];

        public void reset() {
            Arrays.fill(horizonNdcY, -2.0f);
        }

        public boolean isBoxOccluded(
                Matrix4f vp, float minX, float maxX, float minY, float maxY, float minZ, float maxZ) {
            float m00 = vp.m00(), m10 = vp.m10(), m20 = vp.m20(), m30 = vp.m30();
            float m01 = vp.m01(), m11 = vp.m11(), m21 = vp.m21(), m31 = vp.m31();
            float m03 = vp.m03(), m13 = vp.m13(), m23 = vp.m23(), m33 = vp.m33();

            float ndcMinX = Float.POSITIVE_INFINITY;
            float ndcMaxX = Float.NEGATIVE_INFINITY;
            float ndcMaxY = Float.NEGATIVE_INFINITY;

            for (int c = 0; c < 8; c++) {
                float x = ((c & 1) == 0) ? minX : maxX;
                float y = ((c & 2) == 0) ? minY : maxY;
                float z = ((c & 4) == 0) ? minZ : maxZ;
                float w = m03 * x + m13 * y + m23 * z + m33;
                if (w <= 0.1f) {
                    return false; // Straddles near plane -> never cull
                }
                float invW = 1.0f / w;
                float nx = (m00 * x + m10 * y + m20 * z + m30) * invW;
                float ny = (m01 * x + m11 * y + m21 * z + m31) * invW;
                if (nx < ndcMinX) ndcMinX = nx;
                if (nx > ndcMaxX) ndcMaxX = nx;
                if (ny > ndcMaxY) ndcMaxY = ny;
            }
            if (ndcMaxX < -1.0f || ndcMinX > 1.0f) {
                return false;
            }
            // Expand test bins outward by 1 bin on each side for strict conservatism
            int bin0 = Math.max(0, (int) Math.floor((ndcMinX * 0.5f + 0.5f) * BIN_COUNT) - 1);
            int bin1 = Math.min(BIN_COUNT - 1, (int) Math.ceil((ndcMaxX * 0.5f + 0.5f) * BIN_COUNT) + 1);
            float minHorizon = Float.POSITIVE_INFINITY;
            for (int b = bin0; b <= bin1; b++) {
                float h = horizonNdcY[b];
                if (h < minHorizon) {
                    minHorizon = h;
                }
            }
            return ndcMaxY < (minHorizon - CONSERVATIVE_MARGIN_NDC);
        }

        public void rasterizeSolidPlane(
                Matrix4f vp, float minX, float maxX, float relY, float minZ, float maxZ) {
            if (maxX <= minX || maxZ <= minZ) {
                return;
            }
            float m00 = vp.m00(), m10 = vp.m10(), m20 = vp.m20(), m30 = vp.m30();
            float m01 = vp.m01(), m11 = vp.m11(), m21 = vp.m21(), m31 = vp.m31();
            float m03 = vp.m03(), m13 = vp.m13(), m23 = vp.m23(), m33 = vp.m33();

            float sMinX = Float.POSITIVE_INFINITY;
            float sMaxX = Float.NEGATIVE_INFINITY;
            float sMinY = Float.POSITIVE_INFINITY;

            for (int c = 0; c < 4; c++) {
                float x = ((c & 1) == 0) ? minX : maxX;
                float z = ((c & 2) == 0) ? minZ : maxZ;
                float w = m03 * x + m13 * relY + m23 * z + m33;
                if (w <= 4.0f) {
                    return; // Too close to near plane -> do not write horizon
                }
                float invW = 1.0f / w;
                float nx = (m00 * x + m10 * relY + m20 * z + m30) * invW;
                float ny = (m01 * x + m11 * relY + m21 * z + m31) * invW;
                if (nx < sMinX) sMinX = nx;
                if (nx > sMaxX) sMaxX = nx;
                if (ny < sMinY) sMinY = ny;
            }
            if (sMaxX <= -1.0f || sMinX >= 1.0f || sMinY <= -1.0f) {
                return;
            }
            // Shrink rasterized bins strictly INWARD so horizon silhouette never over-extends horizontally
            int b0 = Math.max(0, (int) Math.ceil((sMinX * 0.5f + 0.5f) * BIN_COUNT));
            int b1 = Math.min(BIN_COUNT - 1, (int) Math.floor((sMaxX * 0.5f + 0.5f) * BIN_COUNT) - 1);
            float clampedY = Math.min(1.0f, sMinY);
            for (int b = b0; b <= b1; b++) {
                if (clampedY > horizonNdcY[b]) {
                    horizonNdcY[b] = clampedY;
                }
            }
        }
    }

    /**
     * Reusable zero-allocation OpenGL state guard querying ONLY state mutated by the active passes.
     */
    private static final class GlStateBackup {
        private boolean capturedMdi;
        private boolean capturedUnit3;
        private boolean capturedBlendFunc;

        private int prevProgram;
        private int prevVao;
        private int prevIndirectBuf;
        private int prevSsboBuf;
        private int prevSsbo0;
        private long prevSsbo0Start;
        private long prevSsbo0Size;
        private int prevSsbo1;
        private long prevSsbo1Start;
        private long prevSsbo1Size;
        private int prevActiveTex;
        private int prevTex0;
        private int prevTex1;
        private int prevTex2Array;
        private int prevTex3;
        private int prevTex4Buf;
        private int prevSampler0;
        private int prevSampler1;
        private int prevSampler2;
        private int prevSampler3;
        private int prevSampler4;
        private int prevDrawFbo;
        private int prevReadFbo;
        private int prevVpX;
        private int prevVpY;
        private int prevVpW;
        private int prevVpH;
        private int prevDepthFunc;
        private boolean prevDepthTest;
        private boolean prevDepthMask;
        private boolean prevColorMaskR;
        private boolean prevColorMaskG;
        private boolean prevColorMaskB;
        private boolean prevColorMaskA;
        private boolean prevCull;
        private boolean prevScissor;
        private boolean prevStencil;
        private boolean prevFramebufferSrgb;
        private boolean prevBlend;
        private int prevBlendEqRgb;
        private int prevBlendEqAlpha;
        private int prevBlendSrcRgb;
        private int prevBlendDstRgb;
        private int prevBlendSrcAlpha;
        private int prevBlendDstAlpha;

        private void capture(boolean captureMdi, boolean captureUnit3, boolean captureBlendFunc) {
            this.capturedMdi = captureMdi;
            this.capturedUnit3 = captureUnit3;
            this.capturedBlendFunc = captureBlendFunc;

            prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            if (captureMdi) {
                prevIndirectBuf = GL11.glGetInteger(GL40.GL_DRAW_INDIRECT_BUFFER_BINDING);
                prevSsboBuf = GL11.glGetInteger(GL43.GL_SHADER_STORAGE_BUFFER_BINDING);
                prevSsbo0 = GL30.glGetIntegeri(GL43.GL_SHADER_STORAGE_BUFFER_BINDING, 0);
                prevSsbo0Start = GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_START, 0);
                prevSsbo0Size = GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_SIZE, 0);
                prevSsbo1 = GL30.glGetIntegeri(GL43.GL_SHADER_STORAGE_BUFFER_BINDING, 1);
                prevSsbo1Start = GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_START, 1);
                prevSsbo1Size = GL32.glGetInteger64i(GL43.GL_SHADER_STORAGE_BUFFER_SIZE, 1);
            }
            prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);

            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            prevSampler0 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            prevTex1 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            prevSampler1 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            prevTex2Array = GL11.glGetInteger(GL30.GL_TEXTURE_BINDING_2D_ARRAY);
            prevSampler2 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
            if (captureUnit3) {
                GL13.glActiveTexture(GL13.GL_TEXTURE3);
                prevTex3 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                prevSampler3 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
            }
            if (!captureMdi) {
                GL13.glActiveTexture(GL13.GL_TEXTURE4);
                prevTex4Buf = GL11.glGetInteger(GL31.GL_TEXTURE_BINDING_BUFFER);
                prevSampler4 = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
            }
            GL13.glActiveTexture(prevActiveTex);

            prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer vp = stack.mallocInt(4);
                GL11.glGetIntegerv(GL11.GL_VIEWPORT, vp);
                prevVpX = vp.get(0);
                prevVpY = vp.get(1);
                prevVpW = vp.get(2);
                prevVpH = vp.get(3);
                ByteBuffer cm = stack.malloc(4);
                GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, cm);
                prevColorMaskR = cm.get(0) != 0;
                prevColorMaskG = cm.get(1) != 0;
                prevColorMaskB = cm.get(2) != 0;
                prevColorMaskA = cm.get(3) != 0;
            }
            prevDepthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
            prevDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
            prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
            prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
            prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
            prevStencil = GL11.glIsEnabled(GL11.GL_STENCIL_TEST);
            prevFramebufferSrgb = GL11.glIsEnabled(GL30.GL_FRAMEBUFFER_SRGB);
            prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
            if (captureBlendFunc) {
                prevBlendEqRgb = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB);
                prevBlendEqAlpha = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA);
                prevBlendSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
                prevBlendDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
                prevBlendSrcAlpha = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
                prevBlendDstAlpha = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
            }
        }

        private void restore() {
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL11.glViewport(prevVpX, prevVpY, prevVpW, prevVpH);
            GL30.glBindVertexArray(prevVao);
            if (capturedMdi) {
                GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, prevIndirectBuf);
                restoreSsboSlot(0, prevSsbo0, prevSsbo0Start, prevSsbo0Size);
                restoreSsboSlot(1, prevSsbo1, prevSsbo1Start, prevSsbo1Size);
                GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, prevSsboBuf);
            } else {
                GL33.glBindSampler(4, prevSampler4);
                GL13.glActiveTexture(GL13.GL_TEXTURE4);
                GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, prevTex4Buf);
            }
            GL20.glUseProgram(prevProgram);

            if (capturedUnit3) {
                GL33.glBindSampler(3, prevSampler3);
                GL13.glActiveTexture(GL13.GL_TEXTURE3);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex3);
            }
            GL33.glBindSampler(2, prevSampler2);
            GL33.glBindSampler(1, prevSampler1);
            GL33.glBindSampler(0, prevSampler0);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, prevTex2Array);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex1);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            GL13.glActiveTexture(prevActiveTex);

            GL11.glColorMask(prevColorMaskR, prevColorMaskG, prevColorMaskB, prevColorMaskA);
            GL11.glDepthFunc(prevDepthFunc);
            GL11.glDepthMask(prevDepthMask);
            if (prevDepthTest) {
                GL11.glEnable(GL11.GL_DEPTH_TEST);
            } else {
                GL11.glDisable(GL11.GL_DEPTH_TEST);
            }
            if (prevCull) {
                GL11.glEnable(GL11.GL_CULL_FACE);
            } else {
                GL11.glDisable(GL11.GL_CULL_FACE);
            }
            if (prevScissor) {
                GL11.glEnable(GL11.GL_SCISSOR_TEST);
            } else {
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
            }
            if (prevStencil) {
                GL11.glEnable(GL11.GL_STENCIL_TEST);
            } else {
                GL11.glDisable(GL11.GL_STENCIL_TEST);
            }
            if (prevFramebufferSrgb) {
                GL11.glEnable(GL30.GL_FRAMEBUFFER_SRGB);
            } else {
                GL11.glDisable(GL30.GL_FRAMEBUFFER_SRGB);
            }
            if (capturedBlendFunc) {
                GL20.glBlendEquationSeparate(prevBlendEqRgb, prevBlendEqAlpha);
                GL14.glBlendFuncSeparate(prevBlendSrcRgb, prevBlendDstRgb, prevBlendSrcAlpha, prevBlendDstAlpha);
            }
            if (prevBlend) {
                GL11.glEnable(GL11.GL_BLEND);
            } else {
                GL11.glDisable(GL11.GL_BLEND);
            }
        }

        private static void restoreSsboSlot(int index, int buf, long start, long size) {
            if (buf != 0 && size > 0L) {
                GL30.glBindBufferRange(GL43.GL_SHADER_STORAGE_BUFFER, index, buf, start, size);
            } else {
                GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, index, buf);
            }
        }
    }
}
