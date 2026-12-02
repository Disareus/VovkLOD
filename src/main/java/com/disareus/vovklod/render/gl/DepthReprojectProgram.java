package com.disareus.vovklod.render.gl;

import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * {@link AutoCloseable} fullscreen-triangle shader reprojecting vanilla depth into LOD depth space so
 * {@code lod_terrain.frag} runs with zero {@code discard} and 100% hardware Early-Z / Hi-Z rejection.
 */
public final class DepthReprojectProgram implements AutoCloseable {
    private static final String VERT_PATH = "/assets/vovklod/shaders/lod_depth_reproject.vert";
    private static final String FRAG_PATH = "/assets/vovklod/shaders/lod_depth_reproject.frag";

    public final int programId;
    public final int emptyVao;
    public final int uVanillaDepthTex;
    public final int uVanillaLinParams;
    public final int uLodProjParams;

    private boolean closed;

    public DepthReprojectProgram() {
        int vert = compileShader(GL20.GL_VERTEX_SHADER, loadResource(VERT_PATH), VERT_PATH);
        int frag = 0;
        int prog = 0;
        try {
            frag = compileShader(GL20.GL_FRAGMENT_SHADER, loadResource(FRAG_PATH), FRAG_PATH);
            prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, vert);
            GL20.glAttachShader(prog, frag);
            GL20.glLinkProgram(prog);
            if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == 0) {
                throw new IllegalStateException("Failed linking depth reproject shader: " + GL20.glGetProgramInfoLog(prog));
            }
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

        this.programId = prog;
        this.emptyVao = GL30.glGenVertexArrays();
        this.uVanillaDepthTex = GL20.glGetUniformLocation(prog, "u_VanillaDepthTex");
        this.uVanillaLinParams = GL20.glGetUniformLocation(prog, "u_VanillaLinParams");
        this.uLodProjParams = GL20.glGetUniformLocation(prog, "u_LodProjParams");

        int prevProg = GL20.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        GL20.glUseProgram(prog);
        if (this.uVanillaDepthTex >= 0) {
            GL20.glUniform1i(this.uVanillaDepthTex, 1);
        }
        GL20.glUseProgram(prevProg);
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            GL20.glDeleteProgram(programId);
            GL30.glDeleteVertexArrays(emptyVao);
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
        try (InputStream is = DepthReprojectProgram.class.getResourceAsStream(path)) {
            if (is == null) {
                throw new IllegalStateException("Missing shader resource: " + path);
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed reading shader resource " + path, ex);
        }
    }
}
