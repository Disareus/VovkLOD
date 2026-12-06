package com.disareus.vovklod.render.gl;

import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GLCapabilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * {@link AutoCloseable} specialized GL 3.30+ / GL 4.3+ MDI shader program suite for VovKLod terrain rendering.
 *
 * <p>Compiles dedicated zero-branch variants for opaque vs. water passes and vanilla vs. Iris modes so each
 * pass runs with minimal VGPR register pressure and maximum GPU wave occupancy.
 */
public final class LodShaderProgram implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("VovKLod");
    private static final String VERT_PATH = "/assets/vovklod/shaders/lod_terrain.vert";
    private static final String FRAG_PATH = "/assets/vovklod/shaders/lod_terrain.frag";

    public static final class Variant {
        public final int programId;
        public final int uMinBuildHeight;
        public final int uTileRelOrigin;
        public final int uTileChunkOrigin;
        public final int uReadinessOrigin;
        public final int uMaskParams;
        public final int uLodViewProj;
        public final int uSkyLightTint;
        public final int uSunDir;
        public final int uLightingParams;
        public final int uFogColor;
        public final int uFogParams;
        public final int uRenderParams;
        public final int uDebugOverlay;
        public final int uTimeSec;
        public final int uWaterParams;
        public final int uInvViewportSize;
        public final int uIrisExposure;
        public final int uIrisSunColor;

        private Variant(int prog) {
            this.programId = prog;
            this.uMinBuildHeight = GL20.glGetUniformLocation(prog, "u_MinBuildHeight");
            this.uTileRelOrigin = GL20.glGetUniformLocation(prog, "u_TileRelOrigin");
            this.uTileChunkOrigin = GL20.glGetUniformLocation(prog, "u_TileChunkOrigin");
            this.uReadinessOrigin = GL20.glGetUniformLocation(prog, "u_ReadinessOrigin");
            this.uMaskParams = GL20.glGetUniformLocation(prog, "u_MaskParams");
            this.uLodViewProj = GL20.glGetUniformLocation(prog, "u_LodViewProj");
            this.uSkyLightTint = GL20.glGetUniformLocation(prog, "u_SkyLightTint");
            this.uSunDir = GL20.glGetUniformLocation(prog, "u_SunDir");
            this.uLightingParams = GL20.glGetUniformLocation(prog, "u_LightingParams");
            this.uFogColor = GL20.glGetUniformLocation(prog, "u_FogColor");
            this.uFogParams = GL20.glGetUniformLocation(prog, "u_FogParams");
            this.uRenderParams = GL20.glGetUniformLocation(prog, "u_RenderParams");
            this.uDebugOverlay = GL20.glGetUniformLocation(prog, "u_DebugOverlay");
            this.uTimeSec = GL20.glGetUniformLocation(prog, "u_TimeSec");
            this.uWaterParams = GL20.glGetUniformLocation(prog, "u_WaterParams");
            this.uInvViewportSize = GL20.glGetUniformLocation(prog, "u_InvViewportSize");
            this.uIrisExposure = GL20.glGetUniformLocation(prog, "u_IrisExposure");
            this.uIrisSunColor = GL20.glGetUniformLocation(prog, "u_IrisSunColor");

            // Bind constant sampler texture units ONCE on program link (unit 0=readiness, 2=blockTexArray, 3=irisSky)
            int prevProg = GL20.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            GL20.glUseProgram(prog);
            int uReadinessTex = GL20.glGetUniformLocation(prog, "u_ReadinessTex");
            if (uReadinessTex >= 0) {
                GL20.glUniform1i(uReadinessTex, 0);
            }
            int uBlockTexArray = GL20.glGetUniformLocation(prog, "u_BlockTexArray");
            if (uBlockTexArray >= 0) {
                GL20.glUniform1i(uBlockTexArray, 2);
            }
            int uIrisSkyTex = GL20.glGetUniformLocation(prog, "u_IrisSkyTex");
            if (uIrisSkyTex >= 0) {
                GL20.glUniform1i(uIrisSkyTex, 3);
            }
            int uQuadTexBuf = GL20.glGetUniformLocation(prog, "u_QuadTexBuf");
            if (uQuadTexBuf >= 0) {
                GL20.glUniform1i(uQuadTexBuf, 4);
            }
            GL20.glUseProgram(prevProg);
        }

        public void use() {
            GL20.glUseProgram(programId);
        }
    }

    private final String rawVert;
    private final String rawFrag;
    private final String vertHeaderPrefix;
    private final String fragHeaderPrefix;
    public final boolean mdiEnabled;

    private Variant opaqueVanilla;
    private Variant cutoutVanilla;
    private Variant waterVanilla;
    private Variant opaqueIris;
    private Variant cutoutIris;
    private Variant waterIris;
    private boolean closed;

    public LodShaderProgram() {
        GLCapabilities caps = GL.getCapabilities();
        boolean useGl46 = caps.OpenGL46;
        boolean useArbMdi = !useGl46 && caps.OpenGL43 && caps.GL_ARB_shader_draw_parameters;
        boolean wantMdi = useGl46 || useArbMdi;
        boolean wantEarlyZ = caps.OpenGL42;

        this.rawVert = loadResource(VERT_PATH);
        this.rawFrag = loadResource(FRAG_PATH);

        Variant initialOpaque = null;
        String chosenVertPrefix = "#version 330 core\n";
        String chosenFragPrefix = wantEarlyZ
                ? "#version 420 core\n#define VOVKLOD_EARLY_Z 1\n"
                : "#version 330 core\n";
        boolean activeMdi = false;

        if (wantMdi) {
            String mdiPrefix = useGl46
                    ? "#version 460 core\n#define VOVKLOD_MDI 1\n#define VOVKLOD_DRAW_ID gl_DrawID\n"
                    : "#version 430 core\n#extension GL_ARB_shader_draw_parameters : require\n#define VOVKLOD_MDI 1\n#define VOVKLOD_DRAW_ID gl_DrawIDARB\n";
            try {
                initialOpaque = buildVariant(rawVert, rawFrag, mdiPrefix, chosenFragPrefix, false, false, false);
                chosenVertPrefix = mdiPrefix;
                activeMdi = true;
            } catch (RuntimeException ex) {
                LOGGER.warn("VovKLod MDI shader compilation failed, falling back to GL3.3 BaseVertex Arena: {}", ex.getMessage());
            }
        }
        if (initialOpaque == null && wantEarlyZ) {
            try {
                initialOpaque = buildVariant(rawVert, rawFrag, chosenVertPrefix, chosenFragPrefix, false, false, false);
            } catch (RuntimeException ex) {
                LOGGER.warn("VovKLod Early-Z shader compilation failed, falling back to GL3.30 fragment shader: {}", ex.getMessage());
                chosenFragPrefix = "#version 330 core\n";
            }
        }
        if (initialOpaque == null) {
            chosenFragPrefix = "#version 330 core\n";
            initialOpaque = buildVariant(rawVert, rawFrag, chosenVertPrefix, chosenFragPrefix, false, false, false);
            activeMdi = false;
        }

        this.vertHeaderPrefix = chosenVertPrefix;
        this.fragHeaderPrefix = chosenFragPrefix;
        this.mdiEnabled = activeMdi;
        this.opaqueVanilla = initialOpaque;
        // Precompile cutoutVanilla & waterVanilla at startup to eliminate mid-gameplay hitch
        this.cutoutVanilla = buildVariant(rawVert, rawFrag, vertHeaderPrefix, fragHeaderPrefix, false, true, false);
        this.waterVanilla = buildVariant(rawVert, rawFrag, vertHeaderPrefix, fragHeaderPrefix, true, false, false);
        LOGGER.info("VovKLod terrain renderer initialized: mode={}, earlyZ={}",
                activeMdi ? "GL4.3+ Multi-Draw Arrays Indirect (16B uvec4 Quad Pulling SSBO, Horizon Occlusion)" : "GL3.3 16B uvec4 Quad Pulling TBO (Horizon Occlusion)",
                chosenFragPrefix.contains("VOVKLOD_EARLY_Z"));
    }

    public boolean isMdiEnabled() {
        return mdiEnabled;
    }

    public Variant variant(boolean waterPass, boolean irisActive) {
        return variant(waterPass, false, irisActive);
    }

    public Variant variant(boolean waterPass, boolean cutoutPass, boolean irisActive) {
        if (closed) {
            throw new IllegalStateException("LodShaderProgram has been closed");
        }
        if (irisActive) {
            if (waterPass) {
                if (waterIris == null) {
                    waterIris = buildVariant(rawVert, rawFrag, vertHeaderPrefix, fragHeaderPrefix, true, false, true);
                }
                return waterIris;
            }
            if (cutoutPass) {
                if (cutoutIris == null) {
                    cutoutIris = buildVariant(rawVert, rawFrag, vertHeaderPrefix, fragHeaderPrefix, false, true, true);
                }
                return cutoutIris;
            }
            if (opaqueIris == null) {
                opaqueIris = buildVariant(rawVert, rawFrag, vertHeaderPrefix, fragHeaderPrefix, false, false, true);
            }
            return opaqueIris;
        }
        if (waterPass) {
            if (waterVanilla == null) {
                waterVanilla = buildVariant(rawVert, rawFrag, vertHeaderPrefix, fragHeaderPrefix, true, false, false);
            }
            return waterVanilla;
        }
        if (cutoutPass) {
            if (cutoutVanilla == null) {
                cutoutVanilla = buildVariant(rawVert, rawFrag, vertHeaderPrefix, fragHeaderPrefix, false, true, false);
            }
            return cutoutVanilla;
        }
        return opaqueVanilla;
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            deleteVariant(opaqueVanilla);
            deleteVariant(cutoutVanilla);
            deleteVariant(waterVanilla);
            deleteVariant(opaqueIris);
            deleteVariant(cutoutIris);
            deleteVariant(waterIris);
            opaqueVanilla = null;
            cutoutVanilla = null;
            waterVanilla = null;
            opaqueIris = null;
            cutoutIris = null;
            waterIris = null;
        }
    }

    private static void deleteVariant(Variant v) {
        if (v != null && v.programId != 0) {
            GL20.glDeleteProgram(v.programId);
        }
    }

    private static Variant buildVariant(
            String rawVert,
            String rawFrag,
            String vertPrefix,
            String fragPrefix,
            boolean waterPass,
            boolean cutoutPass,
            boolean irisActive) {
        String defines = "#define VOVKLOD_PASS_WATER " + (waterPass ? "1" : "0") + "\n"
                + "#define VOVKLOD_PASS_CUTOUT " + (cutoutPass ? "1" : "0") + "\n"
                + "#define VOVKLOD_IRIS " + (irisActive ? "1" : "0") + "\n";
        String patchedVert = rawVert.replaceFirst("#version\\s+330\\s+core\\s*", vertPrefix + defines);
        String patchedFrag = rawFrag.replaceFirst("#version\\s+330\\s+core\\s*", fragPrefix + defines);
        int prog = compileAndLink(patchedVert, patchedFrag);
        return new Variant(prog);
    }

    private static int compileAndLink(String vertSrc, String fragSrc) {
        int vert = compileShader(GL20.GL_VERTEX_SHADER, vertSrc, VERT_PATH);
        int frag = 0;
        int prog = 0;
        try {
            frag = compileShader(GL20.GL_FRAGMENT_SHADER, fragSrc, FRAG_PATH);
            prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, vert);
            GL20.glAttachShader(prog, frag);
            GL20.glLinkProgram(prog);

            if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == 0) {
                String log = GL20.glGetProgramInfoLog(prog);
                throw new IllegalStateException("Failed linking VovKLod shader program: " + log);
            }
            return prog;
        } catch (RuntimeException ex) {
            if (prog != 0) {
                GL20.glDeleteProgram(prog);
            }
            throw ex;
        } finally {
            GL20.glDeleteShader(vert);
            if (frag != 0) {
                GL20.glDeleteShader(frag);
            }
        }
    }

    private static int compileShader(int type, String source, String name) {
        int id = GL20.glCreateShader(type);
        GL20.glShaderSource(id, source);
        GL20.glCompileShader(id);
        if (GL20.glGetShaderi(id, GL20.GL_COMPILE_STATUS) == 0) {
            String log = GL20.glGetShaderInfoLog(id);
            GL20.glDeleteShader(id);
            throw new IllegalStateException("Failed compiling shader " + name + ": " + log);
        }
        return id;
    }

    private static String loadResource(String path) {
        try (InputStream is = LodShaderProgram.class.getResourceAsStream(path)) {
            if (is == null) {
                throw new IllegalStateException("Missing shader resource: " + path);
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed reading shader resource " + path, ex);
        }
    }
}
