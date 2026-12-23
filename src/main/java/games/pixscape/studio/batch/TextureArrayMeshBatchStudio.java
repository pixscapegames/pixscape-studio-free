package games.pixscape.studio.batch;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.*;
import com.badlogic.gdx.graphics.VertexAttributes.Usage;
import com.badlogic.gdx.graphics.glutils.ShaderProgram;
import com.badlogic.gdx.math.Matrix4;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.IntIntMap;
import games.pixscape.runtime.component.ShaderFloatParam;
import games.pixscape.runtime.render.batch.MetricsBatch;
import games.pixscape.runtime.render.batch.ShaderParameterLayout;
import games.pixscape.runtime.render.batch.ShaderParameterRows;
import games.pixscape.runtime.render.batch.ShaderParameterTexture;
import games.pixscape.runtime.render.batch.performance.RenderStats;
import games.pixscape.runtime.service.AtlasRuntimeService;


/**
 * Batch based on a single TextureArray (sampler2DArray in the shader).
 * <p>
 * Attributes must match the ShaderMode.TEXTURE_ARRAY shader:
 * 0: a_position  (vec2)  -> float2
 * 1: a_texCoord0 (vec2)  -> float2
 * 2: a_color     (vec4)  -> PACKED RGBA8888 (Usage.ColorPacked) - shader-side this remains vec4 0..1
 * 3: a_layer     (float) -> float
 * <p>
 * CPU format (float[]):
 * pos2 + uv2 + colorPacked1 + layer1 + paramId1 + region4 = 11 floats / vertex
 */
public final class TextureArrayMeshBatchStudio implements MetricsBatch {

    // pos2 + uv2 + colorPacked1 + layer1 + paramId1 + region4 = 11 floats
    private static final int VERT_STRIDE = 11;
    private static final int REGION_RESOLVE_CACHE_CAPACITY = 64;

    private final Mesh mesh;
    private final float[] verts;
    private final int maxQuads;

    private int vertCount = 0;
    private int quadCount = 0;

    // current color (packed RGBA8888 in float bits, like SpriteBatch)
    private float colorPacked = Color.WHITE.toFloatBits(), color2 = colorPacked, color3 = colorPacked, color4 = colorPacked;

    /**
     * Current shader used for TextureArray quads.
     */
    private ShaderProgram shader;

    // Uniform-location cache (avoids string lookups and setUniformMatrix during flush)
    private int uProjTransLoc = -1;
    private int uArrayLoc = -1;
    private int uEntityParamsLoc = -1;
    private boolean parameterUniformDirty = true;
    private final ShaderParameterRows parameterRows = new ShaderParameterRows(ShaderParameterRows.DEFAULT_CAPACITY);
    private final ShaderParameterTexture parameterTexture;
    private ShaderParameterLayout parameterLayout = ShaderParameterLayout.EMPTY;

    private final Matrix4 combined = new Matrix4();
    private RenderStats stats;
    private boolean drawing = false;

    // Flags to avoid unnecessary state changes
    private boolean projDirty = true;              // u_projTrans must be sent again?
    private boolean textureArrayBound = false;     // texture array already bound on TU0 for this begin/end?
    private boolean arrayUniformDirty = true;      // u_array must be sent again for the current shader?

    // --- TextureArray + mapping handle(TextureRegistry) -> layer ---
    private TextureArray textureArray;
    private AtlasRuntimeService.TextureArrayBundle bundle;
    private IntIntMap handle2layer;
    private final RegionResolveCache regionResolveCache =
            new RegionResolveCache(REGION_RESOLVE_CACHE_CAPACITY);

    public TextureArrayMeshBatchStudio(int maxQuads) {
        if (maxQuads < 1 || maxQuads > 16383) {
            throw new IllegalArgumentException("Quad capacity must be between 1 and 16383: " + maxQuads);
        }
        this.maxQuads = maxQuads;
        int maxVerts = this.maxQuads * 4;
        int maxIndices = this.maxQuads * 6;

        // Mesh: a_position (2), a_texCoord0 (2), a_color (packed), a_layer (1)
        this.mesh = new Mesh(
                false,  // dynamic vertices
                true,   // static indices
                maxVerts, maxIndices,
                new VertexAttributes(
                        new VertexAttribute(Usage.Position, 2, "a_position"),
                        new VertexAttribute(Usage.TextureCoordinates, 2, "a_texCoord0"),
                        VertexAttribute.ColorPacked(),
                        new VertexAttribute(Usage.Generic, 1, "a_layer"),
                        new VertexAttribute(Usage.Generic, 1, "a_paramId"),
                        new VertexAttribute(Usage.Generic, 4, "a_surfaceRegion")
                )
        );

        // Indices (quads -> 2 triangles)
        short[] idx = new short[maxIndices];
        int id = 0, v = 0;
        for (int q = 0; q < this.maxQuads; q++) {
            idx[id++] = (short) (v);
            idx[id++] = (short) (v + 1);
            idx[id++] = (short) (v + 2);
            idx[id++] = (short) (v + 2);
            idx[id++] = (short) (v + 3);
            idx[id++] = (short) (v);
            v += 4;
        }
        mesh.setIndices(idx);

        this.verts = new float[maxVerts * VERT_STRIDE];
        this.parameterTexture = ShaderParameterTexture.hasLiveContext()
                ? new ShaderParameterTexture(parameterRows.capacity()) : null;
    }

    // --------------------------------------------------------------------
    // MetricsBatch
    // --------------------------------------------------------------------

    @Override
    public void begin(Matrix4 combined, RenderStats stats) {
        this.stats = stats;
        this.drawing = true;

        this.combined.set(combined);
        this.projDirty = true;  // projection may differ on each begin()
        this.textureArrayBound = false; // GL state can be changed between passes
        this.arrayUniformDirty = true;
        this.parameterUniformDirty = true;
        this.parameterLayout = ShaderParameterLayout.EMPTY;
        this.parameterRows.setLayout(parameterLayout);
        this.regionResolveCache.clear();
        this.regionResolveCache.clearStats();
        syncRegionResolveCacheStats(stats);

        // Prepare shader + uniforms + TA binding once, not on each flush
        prepareDrawState(stats);
    }

    @Override
    public void end(RenderStats stats) {
        if (quadCount > 0 && stats != null) stats.flushEnd++;
        flush(stats);
        this.stats = null;
        this.drawing = false;

        // Do not rely on GL state after end()
        this.textureArrayBound = false;
        this.arrayUniformDirty = true;
        this.projDirty = true;
    }

    @Override
    public void abort() {
        vertCount = 0;
        quadCount = 0;
        shader = null;
        stats = null;
        drawing = false;
        parameterLayout = ShaderParameterLayout.EMPTY;
        parameterRows.setLayout(parameterLayout);
        uProjTransLoc = uArrayLoc = uEntityParamsLoc = -1;
        projDirty = arrayUniformDirty = parameterUniformDirty = true;
        textureArrayBound = false;
        regionResolveCache.clear();
        Gdx.gl.glActiveTexture(GL20.GL_TEXTURE0);
        Gdx.gl.glDepthMask(true);
        Gdx.gl.glDisable(GL20.GL_BLEND);
    }

    @Override
    public void close() {
        mesh.dispose();
        if (parameterTexture != null) parameterTexture.close();
    }

    @Override
    public void setShader(ShaderProgram sh, RenderStats stats) {
        if (sh == null) throw new IllegalArgumentException("TextureArrayMeshBatchStudio.setShader(null) called");
        if (sh == shader) return;

        if (quadCount > 0 && stats != null) stats.flushStateChanges++;
        flush(stats);
        shader = sh;

        // Cache uniform locations (not required, but useful and clean)
        cacheUniformLocations(shader);

        // New shader: u_projTrans and u_array are per-program and must be resent.
        projDirty = true;
        arrayUniformDirty = true;
        parameterUniformDirty = true;

        // If begin/end is active, configure the new program immediately.
        if (drawing) {
            prepareDrawState(stats);
        }

        if (stats != null) stats.shaderSwitches++;
    }

    @Override
    public void setParameterLayout(ShaderParameterLayout layout, RenderStats stats) {
        ShaderParameterLayout next = layout == null ? ShaderParameterLayout.EMPTY : layout;
        if (next == parameterLayout) return;
        if (quadCount > 0 && stats != null) stats.flushStateChanges++;
        flush(stats);
        parameterLayout = next;
        parameterRows.setLayout(next);
    }

    @Override
    public void setEntityParameters(Array<ShaderFloatParam> parameters, RenderStats stats) {
        if (parameterRows.setEntityParameters(parameters) < 0) {
            if (stats != null) stats.flushParameterCapacity++;
            boolean hadQuads = quadCount > 0;
            flush(stats);
            if (!hadQuads) parameterRows.afterFlush();
            if (parameterRows.setEntityParameters(parameters) < 0) {
                throw new IllegalStateException("Parameter row could not be added after a flush");
            }
        }
    }

    @Override
    public void setBlendMode(boolean enabled, int src, int dst, RenderStats stats) {
        setBlendMode(enabled, src, dst, src, dst, stats);
    }

    @Override
    public void setBlendMode(boolean enabled, int src, int dst, int srcAlpha, int dstAlpha, RenderStats stats) {
        if (enabled) {
            Gdx.gl.glEnable(GL20.GL_BLEND);
            Gdx.gl.glBlendFuncSeparate(src, dst, srcAlpha, dstAlpha);
        } else {
            Gdx.gl.glDisable(GL20.GL_BLEND);
        }
    }

    @Override
    public void setColor(float r, float g, float b, float a) {
        colorPacked = color2 = color3 = color4 = Color.toFloatBits(r, g, b, a);
    }

    @Override
    public void setPackedColor(float packed) {
        colorPacked = color2 = color3 = color4 = packed;
    }

    @Override
    public void setPackedColors(float c1, float c2, float c3, float c4) {
        colorPacked = c1;
        color2 = c2;
        color3 = c3;
        color4 = c4;
    }

    @Override
    public void draw(int textureHandle,
                     float x1, float y1, float x2, float y2,
                     float x3, float y3, float x4, float y4,
                     float u, float v, float u2, float v2,
                     RenderStats stats) {
        draw(textureHandle, x1, y1, x2, y2, x3, y3, x4, y4, u, v, u2, v2, u, v2, u, v, u2, v, u2, v2, stats);
    }

    @Override
    public void draw(int textureHandle,
                     float x1, float y1, float x2, float y2,
                     float x3, float y3, float x4, float y4,
                     float u, float v, float u2, float v2,
                     float blU, float blV, float tlU, float tlV, float trU, float trV, float brU, float brV, RenderStats stats) {

        if (!hasBundle() || shader == null) return;

        int layer = resolveLayer(textureHandle, stats);
        if (layer < 0) return;

        drawTextureArrayQuad(textureHandle, layer,
                x1, y1, x2, y2, x3, y3, x4, y4,
                u, v, u2, v2,
                blU, blV, tlU, tlV, trU, trV, brU, brV, stats);
    }

    @Override
    public void flush(RenderStats s) {
        if (quadCount == 0 || shader == null || !hasBundle()) return;

        int flushedQuadCount = quadCount;
        int flushedVertexCount = vertCount;

        // Upload vertices
        mesh.setVertices(verts, 0, vertCount * VERT_STRIDE);

        // IMPORTANT: do NOT reset u_projTrans here
        // => prepareDrawState will send u_projTrans only if projDirty = true
        prepareDrawState(s);

        if (uEntityParamsLoc >= 0) {
            if (parameterTexture == null)
                throw new IllegalStateException("Parameter texture was not created with a GL30 context");
            parameterTexture.upload(parameterRows);
        }

        mesh.render(shader, GL20.GL_TRIANGLES, 0, quadCount * 6);

        if (s != null) {
            s.flushes++;
            s.drawCalls++;
            s.flushedQuads += flushedQuadCount;
            s.flushedVertices += flushedVertexCount;
            s.bufferUploads++;
            s.bufferUploadBytes += (long) flushedVertexCount * VERT_STRIDE * 4;
            s.uploadedVertices += flushedVertexCount;
            s.drawnIndices += (long) flushedQuadCount * 6;
        }

        vertCount = 0;
        quadCount = 0;
        parameterRows.afterFlush();
    }

    @Override
    public void setTextureArrayBundle(AtlasRuntimeService.TextureArrayBundle bundle) {
        if (bundle == this.bundle) {
            return;
        }

        // Safety: flush if the bundle changes mid-batch
        // (use current stats if begin() was called)
        if (drawing && quadCount > 0) flush(this.stats);

        if (bundle == null) {
            this.bundle = null;
            this.textureArray = null;
            this.handle2layer = null;
            this.regionResolveCache.clear();

            this.textureArrayBound = false;
            this.arrayUniformDirty = true;
            return;
        }

        this.bundle = bundle;
        this.textureArray = bundle.textureArray;
        this.handle2layer = bundle.handle2layer;
        this.regionResolveCache.clear();

        // New texture array => force binding on the next draw/flush
        this.textureArrayBound = false;
        this.arrayUniformDirty = true;
    }

    private boolean hasBundle() {
        return textureArray != null && handle2layer != null;
    }

    public boolean hasTextureHandle(int textureHandle) {
        return hasBundle() && resolveLayer(textureHandle, stats) >= 0;
    }

    private int resolveLayer(int textureHandle, RenderStats stats) {
        int layer = regionResolveCache.resolveLayer(textureHandle, handle2layer);
        syncRegionResolveCacheStats(stats);
        return layer;
    }

    private void syncRegionResolveCacheStats(RenderStats stats) {
        if (stats == null) return;
        stats.regionResolveCacheHits = regionResolveCache.hitCount();
        stats.regionResolveCacheMisses = regionResolveCache.missCount();
    }

    // --------------------------------------------------------------------
    // Internals: state + TextureArray path
    // --------------------------------------------------------------------

    private void cacheUniformLocations(ShaderProgram sh) {
        // These uniforms exist in the shaders, but keep it safe
        // (for shader variants, -1 => do not set)
        this.uProjTransLoc = sh.getUniformLocation("u_projTrans");
        this.uArrayLoc = sh.getUniformLocation("u_array");
        this.uEntityParamsLoc = sh.getUniformLocation("u_entityParams");
    }

    /**
     * Ensures shader + uniforms + texture array are ready.
     */
    private void prepareDrawState(RenderStats stats) {
        if (shader == null || !hasBundle()) return;

        shader.bind();
        if (stats != null) stats.shaderBinds++;

        if (uProjTransLoc < 0 || uArrayLoc < 0) {
            // if setShader was called before shader.getUniformLocation was available (rare),
            // Refresh the cache after rebuilding the texture array.
            cacheUniformLocations(shader);
        }

        // u_projTrans : only when dirty (not on every flush)
        if (projDirty && uProjTransLoc >= 0) {
            shader.setUniformMatrix(uProjTransLoc, combined);
            projDirty = false;
            if (stats != null) stats.projectionUploads++;
        }

        // TextureArray bind: do it once per begin/end unless the bundle changes.
        if (!textureArrayBound) {
            textureArray.bind(0);
            textureArrayBound = true;

            if (stats != null) stats.textureBinds++;

            // keep TU0 active to keep state clean
            Gdx.gl.glActiveTexture(GL20.GL_TEXTURE0);
        } else if (stats != null) {
            stats.textureArrayBindSkips++;
        }

        // u_array is per shader program; changing shader does not require rebinding the texture array.
        if (arrayUniformDirty) {
            if (uArrayLoc >= 0) shader.setUniformi(uArrayLoc, 0);
            arrayUniformDirty = false;
        }
        if (parameterUniformDirty) {
            if (uEntityParamsLoc >= 0) shader.setUniformi(uEntityParamsLoc, ShaderParameterTexture.TEXTURE_UNIT);
            parameterUniformDirty = false;
        }
    }

    private void drawTextureArrayQuad(int textureHandle,
                                      int layer,
                                      float x1, float y1, float x2, float y2,
                                      float x3, float y3, float x4, float y4,
                                      float u, float v, float u2, float v2,
                                      float blU, float blV, float tlU, float tlV, float trU, float trV, float brU, float brV, RenderStats stats) {
        if (quadCount >= maxQuads) {
            if (stats != null) stats.flushCapacity++;
            flush(stats);
        }

        float fl = (float) layer;
        float paramId = parameterRows.currentId();

        int o = vertCount * VERT_STRIDE;

        // BL
        verts[o++] = x1;
        verts[o++] = y1;
        verts[o++] = blU;
        verts[o++] = blV;
        verts[o++] = colorPacked;
        verts[o++] = fl;
        verts[o++] = paramId;
        verts[o++] = Math.min(u, u2);
        verts[o++] = Math.min(v, v2);
        verts[o++] = Math.max(u, u2);
        verts[o++] = Math.max(v, v2);

        // TL
        verts[o++] = x2;
        verts[o++] = y2;
        verts[o++] = tlU;
        verts[o++] = tlV;
        verts[o++] = color2;
        verts[o++] = fl;
        verts[o++] = paramId;
        verts[o++] = Math.min(u, u2);
        verts[o++] = Math.min(v, v2);
        verts[o++] = Math.max(u, u2);
        verts[o++] = Math.max(v, v2);

        // TR
        verts[o++] = x3;
        verts[o++] = y3;
        verts[o++] = trU;
        verts[o++] = trV;
        verts[o++] = color3;
        verts[o++] = fl;
        verts[o++] = paramId;
        verts[o++] = Math.min(u, u2);
        verts[o++] = Math.min(v, v2);
        verts[o++] = Math.max(u, u2);
        verts[o++] = Math.max(v, v2);

        // BR
        verts[o++] = x4;
        verts[o++] = y4;
        verts[o++] = brU;
        verts[o++] = brV;
        verts[o++] = color4;
        verts[o++] = fl;
        verts[o++] = paramId;
        verts[o++] = Math.min(u, u2);
        verts[o++] = Math.min(v, v2);
        verts[o++] = Math.max(u, u2);
        verts[o++] = Math.max(v, v2);

        vertCount += 4;
        quadCount += 1;
        if (stats != null) stats.submittedQuads++;
    }

    public AtlasRuntimeService.TextureArrayBundle getBundle() {
        return bundle;
    }

    public long getRegionResolveCacheHits() {
        return regionResolveCache.hitCount();
    }

    public long getRegionResolveCacheMisses() {
        return regionResolveCache.missCount();
    }

    public void resetRegionResolveCacheStats() {
        regionResolveCache.clearStats();
    }

}
