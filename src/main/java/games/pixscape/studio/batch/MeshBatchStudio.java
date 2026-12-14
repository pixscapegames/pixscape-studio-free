package games.pixscape.studio.batch;

import games.pixscape.runtime.render.batch.VertexColors;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.*;
import com.badlogic.gdx.graphics.glutils.ShaderProgram;
import com.badlogic.gdx.math.Matrix4;
import games.pixscape.runtime.render.batch.MetricsBatch;
import games.pixscape.runtime.render.batch.performance.RenderStats;
import games.pixscape.runtime.service.AtlasRuntimeService;
import games.pixscape.runtime.service.TextureRegistry;

public final class MeshBatchStudio implements MetricsBatch {

    private static final int VERT_STRIDE_FLOATS = 8;  // pos2 + uv2 + color4
    private static final int VERT_STRIDE_BYTES = VERT_STRIDE_FLOATS * 4;

    private final int maxQuads;

    private final Mesh mesh;
    private final float[] verts;   // CPU staging

    private int vertCount = 0;     // floats used
    private int quadCount = 0;     // quads staged

    private ShaderProgram shader = null;
    private Texture texture = null;
    private final VertexColors colors = new VertexColors();

    private boolean blendingEnabled = false;
    private int blendSrc = GL20.GL_SRC_ALPHA;
    private int blendDst = GL20.GL_ONE_MINUS_SRC_ALPHA;
    private int blendSrcAlpha = GL20.GL_SRC_ALPHA, blendDstAlpha = GL20.GL_ONE_MINUS_SRC_ALPHA;

    private final Matrix4 combined = new Matrix4();

    public MeshBatchStudio(int maxQuads) {
        this.maxQuads = Math.max(64, maxQuads);
        int maxVerts = this.maxQuads * 4;
        int maxIndices = this.maxQuads * 6;

        mesh = new Mesh(
                false,                // isStatic
                maxVerts,
                maxIndices,
                new VertexAttribute(VertexAttributes.Usage.Position, 2, "a_position"),
                new VertexAttribute(VertexAttributes.Usage.TextureCoordinates, 2, "a_texCoord0"),
                new VertexAttribute(VertexAttributes.Usage.ColorUnpacked, 4, "a_color")
        );

        verts = new float[maxVerts * VERT_STRIDE_FLOATS];
        // static IBO
        short[] indices = new short[maxIndices];

        // [0,1,2, 2,3,0] * N
        int idx = 0;
        short base = 0;
        for (int q = 0; q < maxQuads; q++) {
            indices[idx++] = base;
            indices[idx++] = (short) (base + 1);
            indices[idx++] = (short) (base + 2);
            indices[idx++] = (short) (base + 2);
            indices[idx++] = (short) (base + 3);
            indices[idx++] = base;
            base += 4;
        }
        mesh.setIndices(indices);
    }

    @Override
    public void setColor(float r, float g, float b, float a) {
        colors.set(r, g, b, a);
    }

    @Override
    public void setPackedColor(float packed) {
        int bits = com.badlogic.gdx.utils.NumberUtils.floatToRawIntBits(packed);
        colors.set((bits & 255) / 255f, ((bits >>> 8) & 255) / 255f,
                ((bits >>> 16) & 255) / 255f, (bits >>> 24) / 255f);
    }

    @Override
    public void setPackedColors(float c1, float c2, float c3, float c4) {
        colors.packed(0, c1);
        colors.packed(1, c2);
        colors.packed(2, c3);
        colors.packed(3, c4);
    }

    @Override
    public void begin(Matrix4 combined, RenderStats stats) {
        this.combined.set(combined);
        vertCount = 0;
        quadCount = 0;
        // states set via setShader/setBlendMode on demand
    }

    @Override
    public void setShader(ShaderProgram shader, RenderStats stats) {
        if (shader != this.shader) {
            flush(stats);
            this.shader = shader;
            if (stats != null) stats.shaderSwitches++;
        }
    }

    @Override
    public void setBlendMode(boolean enabled, int src, int dst, RenderStats stats) {
        setBlendMode(enabled, src, dst, src, dst, stats);
    }

    @Override
    public void setBlendMode(boolean enabled, int src, int dst, int srcAlpha, int dstAlpha, RenderStats stats) {
        if (enabled != blendingEnabled || src != blendSrc || dst != blendDst
                || srcAlpha != blendSrcAlpha || dstAlpha != blendDstAlpha) {
            flush(stats);
            blendingEnabled = enabled;
            blendSrc = src;
            blendDst = dst;
            blendSrcAlpha = srcAlpha;
            blendDstAlpha = dstAlpha;
            if (stats != null) stats.blendModeSwitches++;
        }
    }

    public void drawTex(Texture tex,
                        float x1, float y1, float x2, float y2, float x3, float y3, float x4, float y4,
                        float u, float v, float u2, float v2,
                        RenderStats stats) {
        drawTex(tex, x1, y1, x2, y2, x3, y3, x4, y4, u, v, u2, v2, u, v2, u, v, u2, v, u2, v2, stats);
    }

    public void drawTex(Texture tex,
                        float x1, float y1, float x2, float y2, float x3, float y3, float x4, float y4,
                        float u, float v, float u2, float v2,
                        float blU, float blV, float tlU, float tlV, float trU, float trV, float brU, float brV, RenderStats stats) {
        if (tex != texture) {
            flush(stats);
            texture = tex;
            if (stats != null && texture != null) stats.textureBinds++;
        }
        if (quadCount >= maxQuads) flush(stats);

        int o = vertCount;

        // BL -> (u, v2)
        verts[o++] = x1;
        verts[o++] = y1;
        verts[o++] = blU;
        verts[o++] = blV;
        o = colors.write(verts, o, 0);

        // TL -> (u, v)
        verts[o++] = x2;
        verts[o++] = y2;
        verts[o++] = tlU;
        verts[o++] = tlV;
        o = colors.write(verts, o, 1);

        // TR -> (u2, v)
        verts[o++] = x3;
        verts[o++] = y3;
        verts[o++] = trU;
        verts[o++] = trV;
        o = colors.write(verts, o, 2);

        // BR -> (u2, v2)
        verts[o++] = x4;
        verts[o++] = y4;
        verts[o++] = brU;
        verts[o++] = brV;
        o = colors.write(verts, o, 3);

        vertCount = o;
        quadCount++;
    }

    @Override
    public void draw(int textureHandle,
                     float x1, float y1, float x2, float y2, float x3, float y3, float x4, float y4,
                     float u, float v, float u2, float v2,
                     RenderStats stats) {
        draw(textureHandle, x1, y1, x2, y2, x3, y3, x4, y4, u, v, u2, v2, u, v2, u, v, u2, v, u2, v2, stats);
    }

    @Override
    public void draw(int textureHandle,
                     float x1, float y1, float x2, float y2, float x3, float y3, float x4, float y4,
                     float u, float v, float u2, float v2,
                     float blU, float blV, float tlU, float tlV, float trU, float trV, float brU, float brV, RenderStats stats) {
        Texture tex = TextureRegistry.getByHandle(textureHandle);
        drawTex(tex, x1, y1, x2, y2, x3, y3, x4, y4, u, v, u2, v2, blU, blV, tlU, tlV, trU, trV, brU, brV, stats);
    }

    @Override
    public void flush(RenderStats stats) {
        if (quadCount == 0) return;
        if (shader == null || texture == null) {
            vertCount = 0;
            quadCount = 0;
            return;
        }

        mesh.setVertices(verts, 0, vertCount);

        if (blendingEnabled) {
            Gdx.gl.glEnable(GL20.GL_BLEND);
            Gdx.gl.glBlendFuncSeparate(blendSrc, blendDst, blendSrcAlpha, blendDstAlpha);
        } else {
            Gdx.gl.glDisable(GL20.GL_BLEND);
        }

        texture.bind(0);
        if (stats != null) stats.textureBinds++;

        shader.bind();
        if (stats != null) stats.shaderBinds++;
        shader.setUniformMatrix("u_projTrans", combined);
        shader.setUniformi("u_texture", 0);

        mesh.render(shader, GL20.GL_TRIANGLES, 0, quadCount * 6);

        if (stats != null) {
            stats.flushes++;
            stats.drawCalls++;
            stats.bufferUploads++;
            stats.bufferUploadBytes += (long) vertCount * 4;
            stats.uploadedVertices += vertCount / VERT_STRIDE_FLOATS;
            stats.drawnIndices += quadCount * 6;
        }

        vertCount = 0;
        quadCount = 0;
    }

    @Override
    public void end(RenderStats stats) {
        flush(stats);
    }


    @Override
    public void abort() {
        vertCount = 0;
        quadCount = 0;
        shader = null;
        texture = null;
        colors.set(1f, 1f, 1f, 1f);
        blendingEnabled = false;
        Gdx.gl.glActiveTexture(GL20.GL_TEXTURE0);
        Gdx.gl.glDepthMask(true);
        Gdx.gl.glDisable(GL20.GL_BLEND);
    }

    @Override
    public void close() {
        mesh.dispose();
    }

    @Override
    public void setTextureArrayBundle(AtlasRuntimeService.TextureArrayBundle bundle) {
        // this batch does not depend on a TextureArray, ignore
    }
}
