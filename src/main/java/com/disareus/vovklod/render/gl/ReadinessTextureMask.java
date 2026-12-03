package com.disareus.vovklod.render.gl;

import com.disareus.vovklod.core.readiness.ChunkReadinessTracker;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.IntBuffer;

/**
 * {@code 128x128} toroidal {@code GL_R32UI} readiness texture synchronized from {@link ChunkReadinessTracker}.
 */
public final class ReadinessTextureMask implements AutoCloseable {
    private static final int FULL_UPLOAD_DIRTY_THRESHOLD = 32;

    private final int textureId;
    private final IntBuffer fullUploadBuf;
    private boolean syncedOnce;
    private boolean closed;

    public ReadinessTextureMask() {
        int prevTex2D = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        this.textureId = GL11.glGenTextures();
        this.fullUploadBuf = MemoryUtil.memAllocInt(ChunkReadinessTracker.WINDOW_SIDE * ChunkReadinessTracker.WINDOW_SIDE);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, textureId);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
        GL11.glTexImage2D(
                GL11.GL_TEXTURE_2D,
                0,
                GL30.GL_R32UI,
                ChunkReadinessTracker.WINDOW_SIDE,
                ChunkReadinessTracker.WINDOW_SIDE,
                0,
                GL30.GL_RED_INTEGER,
                GL11.GL_UNSIGNED_INT,
                (IntBuffer) null);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex2D);
    }

    public int textureId() {
        return textureId;
    }

    /**
     * Uploads either a single 64 KB full {@code 128x128} mask or incremental {@code 1x1} dirty texels on the render thread.
     */
    public void syncFrom(ChunkReadinessTracker tracker) {
        if (closed || tracker == null) {
            return;
        }
        boolean forceFull = !syncedOnce;
        if (!forceFull && !tracker.hasPendingUpdates()) {
            return;
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, textureId);
        int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        int prevRowLength = GL11.glGetInteger(GL12.GL_UNPACK_ROW_LENGTH);
        int prevSkipRows = GL11.glGetInteger(GL12.GL_UNPACK_SKIP_ROWS);
        int prevSkipPixels = GL11.glGetInteger(GL12.GL_UNPACK_SKIP_PIXELS);
        int prevUnpackPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
        GL11.glPixelStorei(GL12.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_ROWS, 0);
        GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_PIXELS, 0);
        try {
            // Uploading 64 KB in one call is far faster than issuing 33..256 individual 1x1 glTexSubImage2D calls
            if (forceFull || tracker.pendingDirtyCount() > FULL_UPLOAD_DIRTY_THRESHOLD || tracker.consumeFullUploadRequired()) {
                tracker.copyFullMasksAndClearPending(fullUploadBuf);
                GL11.glTexSubImage2D(
                        GL11.GL_TEXTURE_2D,
                        0,
                        0,
                        0,
                        ChunkReadinessTracker.WINDOW_SIDE,
                        ChunkReadinessTracker.WINDOW_SIDE,
                        GL30.GL_RED_INTEGER,
                        GL11.GL_UNSIGNED_INT,
                        fullUploadBuf);
                syncedOnce = true;
                return;
            }

            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer oneTexel = stack.mallocInt(1);
                tracker.drainDirtyTexels((tx, tz, bitmask) -> {
                    oneTexel.put(0, bitmask);
                    GL11.glTexSubImage2D(
                            GL11.GL_TEXTURE_2D,
                            0,
                            tx,
                            tz,
                            1,
                            1,
                            GL30.GL_RED_INTEGER,
                            GL11.GL_UNSIGNED_INT,
                            oneTexel);
                });
            }
        } finally {
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
            GL11.glPixelStorei(GL12.GL_UNPACK_ROW_LENGTH, prevRowLength);
            GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_ROWS, prevSkipRows);
            GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevUnpackPbo);
        }
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            GL11.glDeleteTextures(textureId);
            MemoryUtil.memFree(fullUploadBuf);
        }
    }
}
