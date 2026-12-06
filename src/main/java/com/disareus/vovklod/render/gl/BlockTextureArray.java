package com.disareus.vovklod.render.gl;

import com.disareus.vovklod.render.color.ClientColorLookup;
import org.lwjgl.opengl.EXTTextureFilterAnisotropic;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * {@link AutoCloseable} OpenGL {@code GL_TEXTURE_2D_ARRAY} storing {@code 16x16} block face textures with
 * gamma-correct linear-light mipmaps ({@code 16x16..1x1}) and up to {@code 16x} anisotropic filtering.
 */
public final class BlockTextureArray implements AutoCloseable {
    private static final int MAX_MIP_LEVEL = 4; // 16 -> 8 -> 4 -> 2 -> 1
    private static final int LINEAR_LUT_MAX = 4095;
    private static final float[] SRGB_TO_LINEAR = buildSrgbToLinearLut();
    private static final byte[] LINEAR_TO_SRGB = buildLinearToSrgbLut();

    private final int textureId;
    private long uploadedVersion = -1L;
    private boolean closed;

    private static float[] buildSrgbToLinearLut() {
        float[] lut = new float[256];
        for (int i = 0; i < 256; i++) {
            lut[i] = (float) Math.pow(i / 255.0, 2.2);
        }
        return lut;
    }

    private static byte[] buildLinearToSrgbLut() {
        byte[] lut = new byte[LINEAR_LUT_MAX + 1];
        for (int i = 0; i <= LINEAR_LUT_MAX; i++) {
            double lin = i / (double) LINEAR_LUT_MAX;
            lut[i] = (byte) Math.min(255, Math.max(0, (int) Math.round(Math.pow(lin, 1.0 / 2.2) * 255.0)));
        }
        return lut;
    }

    private static byte linearToSrgbByte(float lin) {
        if (lin <= 0.0f) {
            return 0;
        }
        if (lin >= 1.0f) {
            return (byte) 0xFF;
        }
        int idx = (int) (lin * LINEAR_LUT_MAX + 0.5f);
        return LINEAR_TO_SRGB[Math.min(LINEAR_LUT_MAX, Math.max(0, idx))];
    }

    /**
     * Pure-Java gamma-correct 2x2 box downsample for a {@code GL_TEXTURE_2D_ARRAY} mip level.
     * Averaging RGB in linear light eliminates OpenGL's classic 20-30% sRGB mipmap darkening on distant terrain!
     */
    public static byte[] downsampleMipLevelLinear(byte[] srcRgba, int srcSize, int layerCount) {
        int dstSize = Math.max(1, srcSize >>> 1);
        int srcLayerBytes = srcSize * srcSize * 4;
        int dstLayerBytes = dstSize * dstSize * 4;
        byte[] dst = new byte[layerCount * dstLayerBytes];
        float[] lut = SRGB_TO_LINEAR;

        for (int layer = 0; layer < layerCount; layer++) {
            int sBase = layer * srcLayerBytes;
            int dBase = layer * dstLayerBytes;
            for (int y = 0; y < dstSize; y++) {
                int sy0 = (y << 1) * srcSize;
                int sy1 = Math.min(srcSize - 1, (y << 1) + 1) * srcSize;
                int dRow = dBase + (y * dstSize) * 4;
                for (int x = 0; x < dstSize; x++) {
                    int sx0 = x << 1;
                    int sx1 = Math.min(srcSize - 1, sx0 + 1);
                    int p00 = sBase + (sy0 + sx0) * 4;
                    int p10 = sBase + (sy0 + sx1) * 4;
                    int p01 = sBase + (sy1 + sx0) * 4;
                    int p11 = sBase + (sy1 + sx1) * 4;

                    int a00 = srcRgba[p00 + 3] & 0xFF;
                    int a10 = srcRgba[p10 + 3] & 0xFF;
                    int a01 = srcRgba[p01 + 3] & 0xFF;
                    int a11 = srcRgba[p11 + 3] & 0xFF;
                    int aSum = a00 + a10 + a01 + a11;
                    int aAvg = (aSum + 2) >>> 2;

                    // Alpha-weighted linear-light averaging prevents transparent cutout margins (RGB=0, A=0)
                    // from bleeding dark black halos into flowers, grass blades, and leaves at mip levels 1..4!
                    float rLin;
                    float gLin;
                    float bLin;
                    if (aSum > 0 && aSum < 1020) {
                        float w00 = a00;
                        float w10 = a10;
                        float w01 = a01;
                        float w11 = a11;
                        float invW = 1.0f / (float) aSum;
                        rLin = (lut[srcRgba[p00] & 0xFF] * w00 + lut[srcRgba[p10] & 0xFF] * w10
                                + lut[srcRgba[p01] & 0xFF] * w01 + lut[srcRgba[p11] & 0xFF] * w11) * invW;
                        gLin = (lut[srcRgba[p00 + 1] & 0xFF] * w00 + lut[srcRgba[p10 + 1] & 0xFF] * w10
                                + lut[srcRgba[p01 + 1] & 0xFF] * w01 + lut[srcRgba[p11 + 1] & 0xFF] * w11) * invW;
                        bLin = (lut[srcRgba[p00 + 2] & 0xFF] * w00 + lut[srcRgba[p10 + 2] & 0xFF] * w10
                                + lut[srcRgba[p01 + 2] & 0xFF] * w01 + lut[srcRgba[p11 + 2] & 0xFF] * w11) * invW;
                    } else {
                        rLin = 0.25f * (lut[srcRgba[p00] & 0xFF] + lut[srcRgba[p10] & 0xFF]
                                + lut[srcRgba[p01] & 0xFF] + lut[srcRgba[p11] & 0xFF]);
                        gLin = 0.25f * (lut[srcRgba[p00 + 1] & 0xFF] + lut[srcRgba[p10 + 1] & 0xFF]
                                + lut[srcRgba[p01 + 1] & 0xFF] + lut[srcRgba[p11 + 1] & 0xFF]);
                        bLin = 0.25f * (lut[srcRgba[p00 + 2] & 0xFF] + lut[srcRgba[p10 + 2] & 0xFF]
                                + lut[srcRgba[p01 + 2] & 0xFF] + lut[srcRgba[p11 + 2] & 0xFF]);
                    }

                    int dOff = dRow + (x * 4);
                    dst[dOff] = linearToSrgbByte(rLin);
                    dst[dOff + 1] = linearToSrgbByte(gLin);
                    dst[dOff + 2] = linearToSrgbByte(bLin);
                    dst[dOff + 3] = (byte) aAvg;
                }
            }
        }
        return dst;
    }

    private int uploadedLayerCount = 1;

    public BlockTextureArray() {
        int prevArrayTex = GL11.glGetInteger(GL30.GL_TEXTURE_BINDING_2D_ARRAY);
        this.textureId = GL11.glGenTextures();
        GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, textureId);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
        // GL_LINEAR mag filter pairs with half-texel sharp pixel-art AA in lod_terrain.frag
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
        GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, prevArrayTex);
    }

    public int textureId() {
        return textureId;
    }

    public int uploadedLayerCount() {
        return uploadedLayerCount;
    }

    public void syncFrom(ClientColorLookup colorLookup) {
        if (closed || colorLookup == null) {
            return;
        }
        ClientColorLookup.TextureAtlasSnapshot snap = colorLookup.atlasSnapshot();
        if (snap == null || snap.version() == uploadedVersion || snap.layerCount() <= 0) {
            return;
        }

        int maxGpuLayers = Math.max(1, GL11.glGetInteger(GL30.GL_MAX_ARRAY_TEXTURE_LAYERS));
        int uploadLayers = Math.min(snap.layerCount(), maxGpuLayers);
        int byteCount = uploadLayers * ClientColorLookup.TEX_SIZE * ClientColorLookup.TEX_SIZE * 4;

        int prevArrayTex = GL11.glGetInteger(GL30.GL_TEXTURE_BINDING_2D_ARRAY);
        int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        int prevRowLength = GL11.glGetInteger(GL12.GL_UNPACK_ROW_LENGTH);
        int prevSkipRows = GL11.glGetInteger(GL12.GL_UNPACK_SKIP_ROWS);
        int prevSkipPixels = GL11.glGetInteger(GL12.GL_UNPACK_SKIP_PIXELS);
        int prevImageHeight = GL11.glGetInteger(GL12.GL_UNPACK_IMAGE_HEIGHT);
        int prevSkipImages = GL11.glGetInteger(GL12.GL_UNPACK_SKIP_IMAGES);
        int prevUnpackPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
        GL11.glPixelStorei(GL12.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_ROWS, 0);
        GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_PIXELS, 0);
        GL11.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, 0);
        GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, 0);

        ByteBuffer directBuf = MemoryUtil.memAlloc(byteCount);
        try {
            GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, textureId);
            GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL12.GL_TEXTURE_MAX_LEVEL, MAX_MIP_LEVEL);

            // Upload level 0 and gamma-correct linear-space mip levels 1..4 (eliminates dark sRGB mipmaps on distant terrain!)
            byte[] levelData = snap.packedRgba();
            int levelSize = ClientColorLookup.TEX_SIZE;
            for (int level = 0; level <= MAX_MIP_LEVEL; level++) {
                int levelBytes = uploadLayers * levelSize * levelSize * 4;
                directBuf.clear();
                directBuf.put(levelData, 0, levelBytes);
                directBuf.flip();
                GL12.glTexImage3D(
                        GL30.GL_TEXTURE_2D_ARRAY,
                        level,
                        GL11.GL_RGBA8,
                        levelSize,
                        levelSize,
                        uploadLayers,
                        0,
                        GL11.GL_RGBA,
                        GL11.GL_UNSIGNED_BYTE,
                        directBuf);
                if (level < MAX_MIP_LEVEL) {
                    levelData = downsampleMipLevelLinear(levelData, levelSize, uploadLayers);
                    levelSize = Math.max(1, levelSize >>> 1);
                }
            }

            GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
            GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
            GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
            if (GL.getCapabilities().GL_EXT_texture_filter_anisotropic) {
                float maxAniso = GL11.glGetFloat(EXTTextureFilterAnisotropic.GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT);
                GL11.glTexParameterf(
                        GL30.GL_TEXTURE_2D_ARRAY,
                        EXTTextureFilterAnisotropic.GL_TEXTURE_MAX_ANISOTROPY_EXT,
                        Math.min(16.0f, Math.max(1.0f, maxAniso)));
            }
            uploadedLayerCount = uploadLayers;
            uploadedVersion = snap.version();
        } finally {
            MemoryUtil.memFree(directBuf);
            GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, prevArrayTex);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
            GL11.glPixelStorei(GL12.GL_UNPACK_ROW_LENGTH, prevRowLength);
            GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_ROWS, prevSkipRows);
            GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
            GL11.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, prevImageHeight);
            GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, prevSkipImages);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevUnpackPbo);
        }
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            GL11.glDeleteTextures(textureId);
        }
    }
}
