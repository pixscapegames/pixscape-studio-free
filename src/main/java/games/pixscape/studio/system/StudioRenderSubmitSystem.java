package games.pixscape.studio.system;

import com.artemis.BaseSystem;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.OrthographicCamera;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.glutils.ShaderProgram;
import games.pixscape.runtime.system.CullingSystem;
import games.pixscape.runtime.render.WorldRenderView;
import games.pixscape.runtime.component.ShaderParamsComponent;
import games.pixscape.runtime.profiling.ProfiledSystem;
import games.pixscape.runtime.profiling.SystemProfilePhases;
import games.pixscape.runtime.profiling.SystemProfiler;
import games.pixscape.runtime.profiling.SystemProfilers;
import games.pixscape.runtime.render.*;
import games.pixscape.runtime.render.batch.MetricsBatch;
import games.pixscape.runtime.render.batch.performance.RenderStats;
import games.pixscape.runtime.render.batch.performance.RenderStatsSink;
import games.pixscape.runtime.service.AtlasRuntimeService;
import games.pixscape.runtime.service.ShaderRegistry;
import games.pixscape.runtime.service.TextureRegistry;
import games.pixscape.studio.batch.MeshBatchStudio;
import games.pixscape.studio.batch.TextureArrayMeshBatchStudio;
import games.pixscape.studio.configuration.SceneMeta;

public final class StudioRenderSubmitSystem extends BaseSystem implements ProfiledSystem, AmbientContributionRenderer.MaterialReplay {
    private static final int MAX_REPEAT_DRAWS_PER_SLOT = 1024;
    private static final float AXIS_EPSILON = 0.0001f;

    private final LayerStateSOA layerState;
    private final FrameRenderQueue frameQueue;
    private final OrthographicCamera cam;
    private final MetricsBatch metricsBatch;
    private final MeshBatchStudio standaloneBatch;
    private final RenderStats stats;
    private final RenderStatsSink statsSink;
    private WorldLightComposition composition;
    private AmbientContributionRenderer ambientContribution;
    private games.pixscape.runtime.render.lighting.LightingRenderer lighting;
    private StudioForwardLightingRenderer forward;
    private DynamicEntityRenderState dynamicDomain;
    private TiledRenderState tiledDomain;
    private LightParameterBinding lightParameters;
    private boolean frameSubmissionAllowed;
    private float time = 0f;
    private boolean preferForward, forwardEffective;
    private boolean useNormalMaps = true, preparedNormalMaps;
    private int preparedSurfaceRevision = -1;
    private int batchRegistryRevision = -1;
    private final DirectWorldPass direct = new DirectWorldPass();
    private final games.pixscape.runtime.system.LightingGeometrySystem.ShadowPreparation framePreparation = this::prepareLightingFrame;
    private SceneMeta sceneSettings;
    private Runnable afterWorldDraw;

    public StudioRenderSubmitSystem setAfterWorldDraw(Runnable draw) {
        afterWorldDraw = draw;
        return this;
    }

    public StudioRenderSubmitSystem setSceneSettings(SceneMeta scene) {
        if (sceneSettings != scene) preparedSurfaceRevision = -1;
        sceneSettings = scene;
        if (scene != null) {
            frameQueue.setLightingEnabled(scene.lightingEnabled);
            if (tiledDomain != null) tiledDomain.lightingEnabled = scene.lightingEnabled;
        }
        return this;
    }

    public StudioRenderSubmitSystem setRenderDomains(DynamicEntityRenderState dynamic, TiledRenderState tiled) {
        dynamicDomain = dynamic;
        tiledDomain = tiled;
        if (tiled != null && sceneSettings != null) tiled.lightingEnabled = sceneSettings.lightingEnabled;
        return this;
    }

    private SystemProfiler profiler = SystemProfilers.DISABLED;
    private final int[] repeatRange = new int[4];


    public StudioRenderSubmitSystem(LayerStateSOA layerState,
                                    FrameRenderQueue frameQueue,
                                    OrthographicCamera cam,
                                    MetricsBatch batch,
                                    RenderStats stats,
                                    RenderStatsSink statsSink) {
        this(layerState, frameQueue, cam, batch, stats, statsSink, false);
    }

    public StudioRenderSubmitSystem(LayerStateSOA layerState, FrameRenderQueue frameQueue, OrthographicCamera cam,
                                    MetricsBatch batch, RenderStats stats, RenderStatsSink statsSink, boolean forwardLighting) {
        this.preferForward = forwardLighting;
        this.layerState = layerState;
        this.frameQueue = frameQueue;
        this.cam = cam;
        this.metricsBatch = batch;
        this.stats = stats;
        this.statsSink = statsSink;
        this.standaloneBatch = new MeshBatchStudio(2048);
    }

    private WorldRenderView repeatView = new WorldRenderView();
    private boolean sharedView;

    @Override
    protected void initialize() {
        CullingSystem culling = world.getSystem(CullingSystem.class);
        if (culling != null) {
            repeatView = culling.frameView();
            sharedView = true;
        }
        var geometry = world.getSystem(games.pixscape.runtime.system.LightingGeometrySystem.class);
    }

    @Override
    protected boolean checkProcessing() {
        return frameSubmissionAllowed;
    }

    @Override
    protected void begin() {
        time += world.getDelta();
        cam.update();
    }

    @Override
    protected void processSystem() {
        if (profiler.enabled()) {
            long startNs = profiler.begin(SystemProfilePhases.STUDIO_RENDER_SUBMIT);
            try {
                render();
            } finally {
                profiler.end(SystemProfilePhases.STUDIO_RENDER_SUBMIT, startNs);
            }
        } else {
            render();
        }
    }

    @Override
    protected void end() {
        statsSink.accumulate(stats, Gdx.graphics.getDeltaTime());
        if (afterWorldDraw != null) {
            afterWorldDraw.run();
        }
    }

    /**
     * Existing setup/viewport boundary. Off performs no lighting preparation.
     */
    public void prepareComposition() {
        if (batchRegistryRevision != ShaderRegistry.surfaceRevision()) {
            metricsBatch.abort();
            standaloneBatch.abort();
            batchRegistryRevision = ShaderRegistry.surfaceRevision();
        }
        SceneMeta meta = sceneSettings;
        prepareRendererSelection(meta == null ? preferForward : meta.forwardLighting, meta == null || meta.useNormalMaps);
    }

    /**
     * Command validation uses the requested preference without publishing scene metadata.
     */
    public void prepareRendererSelection(boolean requested, boolean normals) {
        prepareRendererSelection(requested, normals, false);
    }

    private void prepareRendererSelection(boolean requested, boolean normals, boolean activation) {
        boolean oldPreference = preferForward, oldNormals = useNormalMaps;
        preferForward = requested;
        useNormalMaps = normals;
        if (!frameQueue.lightingEnabled) return;
        try {
            boolean rebuild = lighting == null || oldPreference != requested || preparedSurfaceRevision != ShaderRegistry.surfaceRevision() || preparedNormalMaps != useNormalMaps;
            if (rebuild || activation) {
                boolean selected = preferForward && games.pixscape.runtime.render.lighting.ActiveLights.count(world) > 0;
                if (rebuild || selected != forwardEffective) replaceLightingResources(selected);
            }
            prepareSelectedResources();
        } catch (RuntimeException | Error failure) {
            preferForward = oldPreference;
            useNormalMaps = oldNormals;
            throw failure;
        }
    }

    /**
     * Command-time preparation; scene metadata is published only by the history command.
     */
    public void setLightingEnabled(boolean enabled) {
        if (enabled == frameQueue.lightingEnabled) return;
        boolean before = frameQueue.lightingEnabled;
        try {
            frameQueue.setLightingEnabled(enabled);
            if (tiledDomain != null) tiledDomain.lightingEnabled = enabled;
            if (enabled) {
                games.pixscape.runtime.system.RenderTiledSyncSystem tiled = world.getSystem(games.pixscape.runtime.system.RenderTiledSyncSystem.class);
                if (tiled != null) {
                    tiled.invalidateLighting();
                    tiled.prepareRuntimeAvailability();
                }
                games.pixscape.runtime.system.LightingGeometrySystem geometry = world.getSystem(games.pixscape.runtime.system.LightingGeometrySystem.class);
                if (geometry != null) geometry.prepareRuntimeAvailability();
                prepareRendererSelection(sceneSettings == null ? preferForward : sceneSettings.forwardLighting, sceneSettings == null || sceneSettings.useNormalMaps, true);
            }
        } catch (RuntimeException | Error failure) {
            frameQueue.setLightingEnabled(before);
            if (tiledDomain != null) tiledDomain.lightingEnabled = before;
            throw failure;
        }
    }

    public boolean isLightingEnabled() {
        return frameQueue.lightingEnabled;
    }

    public boolean isForwardEffective() {
        return frameQueue.lightingEnabled && forwardEffective;
    }

    private void replaceLightingResources(boolean selectForward) {
        WorldLightComposition nextComposition = selectForward ? null : new WorldLightComposition();
        games.pixscape.runtime.render.lighting.LightingRenderer nextLighting = metricsBatch instanceof TextureArrayMeshBatchStudio
                ? new games.pixscape.runtime.render.lighting.LightingRenderer(((TextureArrayMeshBatchStudio) metricsBatch)::getBundle, true)
                : new games.pixscape.runtime.render.lighting.LightingRenderer();
        AmbientContributionRenderer nextAmbient = selectForward ? null : new AmbientContributionRenderer(nextLighting);
        StudioForwardLightingRenderer nextForward = selectForward ? new StudioForwardLightingRenderer() : null;
        direct.begin();
        try {
            nextLighting.setUseNormalMaps(useNormalMaps);
            if (selectForward) {
                if (!(metricsBatch instanceof TextureArrayMeshBatchStudio))
                    throw new IllegalArgumentException("Forward lighting requires the color texture-array batch");
                nextForward.setRenderDomains(dynamicDomain, tiledDomain);
                nextForward.setUseNormalMaps(useNormalMaps);
                nextForward.prepare(world, ((TextureArrayMeshBatchStudio) metricsBatch).getBundle());
                nextLighting.prepareShadows(world);
            } else {
                nextComposition.prepare();
                nextAmbient.prepare();
                nextLighting.prepare(world, nextComposition);
            }
        } catch (RuntimeException | Error failure) {
            nextLighting.dispose();
            if (nextForward != null) nextForward.dispose();
            if (nextComposition != null) nextComposition.dispose();
            if (nextAmbient != null) nextAmbient.dispose();
            games.pixscape.runtime.system.LightingGeometrySystem geometry = world.getSystem(games.pixscape.runtime.system.LightingGeometrySystem.class);
            if (geometry != null) geometry.setShadowPreparation(lighting == null ? null : framePreparation);
            throw failure;
        } finally {
            direct.end();
        }
        disposeLightingResources();
        composition = nextComposition;
        ambientContribution = nextAmbient;
        lighting = nextLighting;
        forward = nextForward;
        forwardEffective = selectForward;
        preparedNormalMaps = useNormalMaps;
        preparedSurfaceRevision = ShaderRegistry.surfaceRevision();
        if (lightParameters == null) lightParameters = new LightParameterBinding(world);
        games.pixscape.runtime.system.LightingGeometrySystem geometry = world.getSystem(games.pixscape.runtime.system.LightingGeometrySystem.class);
        if (geometry != null) geometry.setShadowPreparation(framePreparation);
    }

    private void prepareSelectedResources() {
        if (forwardEffective) {
            forward.prepare(world, ((TextureArrayMeshBatchStudio) metricsBatch).getBundle());
            lighting.prepareShadows(world);
        } else {
            composition.prepare();
            ambientContribution.prepare();
            lighting.prepare(world, composition);
        }
        games.pixscape.runtime.system.LightingGeometrySystem geometry = world.getSystem(games.pixscape.runtime.system.LightingGeometrySystem.class);
        if (geometry != null) geometry.setShadowPreparation(framePreparation);
    }

    /**
     * Uses the already published light set; no second World traversal per frame.
     */
    private void prepareLightingFrame(games.pixscape.runtime.render.lighting.LightingFrame frame) {
        boolean selected = preferForward && frame.lights.size > 0;
        if (selected != forwardEffective) replaceLightingResources(selected);
        lighting.prepareFrame(frame);
    }

    private void disposeLightingResources() {
        if (ambientContribution != null) ambientContribution.dispose();
        if (lighting != null) lighting.dispose();
        if (composition != null) composition.dispose();
        if (forward != null) forward.dispose();
    }

    public games.pixscape.runtime.render.lighting.ForwardLightingRenderer forwardRenderer() {
        return forward;
    }

    public games.pixscape.runtime.render.lighting.LightingRenderer lightingRenderer() {
        return lighting;
    }

    /**
     * Scoped by WorldCanvas only around its draw-time World processing.
     */
    public void beginFrameSubmission() {
        frameSubmissionAllowed = true;
    }

    public void endFrameSubmission() {
        frameSubmissionAllowed = false;
    }

    @Override
    protected void dispose() {
        disposeLightingResources();
        standaloneBatch.close();
    }

    private void render() {
        frameSubmissionAllowed = false; // At most one submission inside the canvas scope.
        if (!frameQueue.lightingEnabled) {
            stats.forwardLighting = false;
            direct.begin();
            try {
                renderPass(LightCompositionPass.DIRECT, 0);
            } catch (RuntimeException | Error failure) {
                metricsBatch.abort(failure);
                standaloneBatch.abort(failure);
                throw failure;
            } finally {
                direct.end();
            }
            return;
        }
        frameQueue.lighting.time = time;
        stats.forwardLighting = forwardEffective;
        if (forwardEffective) {
            SceneMeta meta = sceneSettings;
            forward.render(frameQueue, layerState, cam, lighting, meta == null ? 1 : meta.ambientMulR, meta == null ? 1 : meta.ambientMulG, meta == null ? 1 : meta.ambientMulB, stats);
            return;
        }
        Throwable failure = null;
        try {
            lighting.currentPublication();
            ambientContribution.beginFrame(frameQueue);
            composition.beginOriginal();
            if (frameQueue.lighting.timer != null) frameQueue.lighting.timer.begin(0);
            int drawsBefore = stats.drawCalls;
            renderPass(LightCompositionPass.ORIGINAL, 0);
            stats.colorDraws += stats.drawCalls - drawsBefore;
            if (frameQueue.lighting.timer != null) frameQueue.lighting.timer.end(0);
            lighting.render(frameQueue, layerState, cam, composition, stats);
            drawsBefore = stats.drawCalls;
            if (frameQueue.lighting.diagnostic == 0)
                ambientContribution.render(frameQueue, cam, composition, stats, this);
            stats.ambientDraws += stats.drawCalls - drawsBefore;
            if (frameQueue.lighting.timer != null) frameQueue.lighting.timer.begin(4);
            SceneMeta meta = sceneSettings;
            boolean normal = frameQueue.lighting.diagnostic == 0;
            composition.compose(normal ? (meta != null ? meta.ambientMulR : 1f) : 0,
                    normal ? (meta != null ? meta.ambientMulG : 1f) : 0, normal ? (meta != null ? meta.ambientMulB : 1f) : 0, stats);
            if (frameQueue.lighting.timer != null) frameQueue.lighting.timer.end(4);
        } catch (RuntimeException | Error error) {
            failure = error;
            metricsBatch.abort(error);
            standaloneBatch.abort(error);
            ambientContribution.abort();
            lighting.abort();
            throw error;
        } finally {
            composition.end(failure);
        }
    }

    private void renderPass(int pass, int first) {
        renderPass(pass, first, frameQueue.size);
    }

    @Override
    public void replayAmbientMaterials(int first, int end) {
        renderPass(LightCompositionPass.AMBIENT, first, end);
    }

    private void renderPass(int pass, int first, int end) {
        cam.update();
        if (!sharedView) {
            repeatView.capture(cam);
        }

        AtlasRuntimeService.TextureArrayBundle activeBundle = null;
        if (metricsBatch instanceof TextureArrayMeshBatchStudio taBatch) {
            activeBundle = taBatch.getBundle();
        }

        int size = end;
        final boolean hasLayerMeta = layerState.maxLayerIndex() >= 0;
        final ShaderProgram standardAtlasShader = ShaderRegistry.get(ShaderMode.TEXTURE_ARRAY.defaultShaderName());

        boolean atlasOpen = false;
        boolean standaloneOpen = false;

        ShaderProgram curShader = null;
        int curShaderIdx = -1;
        int curBlendId = Integer.MIN_VALUE;
        float curPackedColor = Float.NaN;
        ShaderProgram standaloneShader = null;

        for (int i = first; i < size; i++) {
            boolean light = frameQueue.light[i] != 0;
            if (LightCompositionPass.skip(pass, light, frameQueue.blend[i])) continue;
            int layerIdx = frameQueue.layerIndex[i];
            if (hasLayerMeta) {
                if (layerIdx < 0 || layerIdx >= layerState.enabled.length) continue;
                if (layerIdx > layerState.maxLayerIndex() || !layerState.enabled[layerIdx]) continue;
            }

            final int texHandle = frameQueue.textureHandle[i];
            if (texHandle == 0) continue;

            boolean inAtlas = activeBundle != null && activeBundle.handle2layer.containsKey(texHandle);

            // Keep admission for E without breaking a compatible original-image batch.
            if (pass == LightCompositionPass.ORIGINAL && AmbientContributionRenderer.isIdentityOriginal(frameQueue, i)) {
                ShaderProgram standard = inAtlas ? standardAtlasShader : ShaderRegistry.get(ShaderMode.TEXTURE_2D.defaultShaderName());
                ShaderProgram actual = inAtlas ? ShaderRegistry.getByIdx(frameQueue.shader[i]) : standard;
                if (actual == null) actual = standard;
                if (standard != null && actual == standard && (inAtlas || TextureRegistry.getByHandle(texHandle) != null)) {
                    AmbientContributionRenderer.admit(frameQueue, i, actual, standard);
                    continue;
                }
            }

            if (inAtlas) {
                if (standaloneOpen) {
                    standaloneBatch.end(stats);
                    standaloneOpen = false;
                }

                if (!atlasOpen) {
                    metricsBatch.begin(cam.combined, stats);
                    atlasOpen = true;
                    curShaderIdx = -1;
                    curShader = null;
                    curBlendId = Integer.MIN_VALUE;
                    curPackedColor = Float.NaN;
                }

                final int shaderIdx = frameQueue.shader[i];
                if (shaderIdx != curShaderIdx) {
                    curShaderIdx = shaderIdx;
                    ShaderProgram sh = ShaderRegistry.getByIdx(shaderIdx);
                    if (sh == null) {
                        sh = standardAtlasShader;
                    }

                    if (sh != curShader) {
                        metricsBatch.setShader(sh, stats);
                        curShader = sh;

                        if (curShader != null) {
                            setUniform1f(curShader, "u_time", time);
                            setUniformLayerOffset(curShader);
                            setUniformAmbientMul(curShader);
                        }
                    }
                    metricsBatch.setParameterLayout(ShaderRegistry.getParameterLayout(shaderIdx), stats);
                    curBlendId = Integer.MIN_VALUE;
                }

                final int blendId = frameQueue.blend[i];
                if (pass == LightCompositionPass.ORIGINAL)
                    AmbientContributionRenderer.admit(frameQueue, i, curShader, standardAtlasShader);
                int materialPass = AmbientContributionRenderer.materialPass(pass, frameQueue, i);
                if (LightCompositionPass.skip(materialPass, light, blendId)) continue;
                int blendKey = blendId + (light ? 16 : 0) + materialPass * 32;
                if (blendKey != curBlendId) {
                    int flushesBeforeBlend = stats.flushes;
                    metricsBatch.flush(stats);
                    if (stats.flushes > flushesBeforeBlend) stats.flushStateChanges++;
                    LightCompositionPass.apply(materialPass, light, blendId, metricsBatch, curShader, stats);
                    curBlendId = blendKey;
                }

                curPackedColor = AmbientContributionRenderer.applyColors(metricsBatch, frameQueue, i, pass, curPackedColor);

                ShaderParamsComponent params = entityParameters(i);
                metricsBatch.setEntityParameters(light ? lightParameters.bind(frameQueue.sourceEntity[i],
                        ShaderRegistry.getParameterLayout(shaderIdx), params == null ? null : params.floats)
                        : params == null ? null : params.floats, stats);

                byte repeat = frameQueue.repeatFlags[i];
                if ((repeat & RenderRepeatFlags.ANY) == 0) {
                    drawAtlasEntry(i, texHandle);
                } else {
                    drawRepeatedAtlasEntry(i, texHandle, repeat);
                }
                continue;
            }

            if (atlasOpen) {
                metricsBatch.end(stats);
                atlasOpen = false;
            }

            Texture tex = TextureRegistry.getByHandle(texHandle);
            if (tex == null) continue;
            // An unpacked texture uses the temporary 2D preview shader until atlas repack.
            // Its material shader and parameter table become active on the atlas path above.

            final int blendId = frameQueue.blend[i];
            if (!standaloneOpen) {
                standaloneBatch.begin(cam.combined, stats);
                curBlendId = Integer.MIN_VALUE;
                standaloneShader = ShaderRegistry.get(ShaderMode.TEXTURE_2D.defaultShaderName());
                if (standaloneShader == null) {
                    throw new IllegalStateException("Missing standalone shader: "
                            + ShaderMode.TEXTURE_2D.defaultShaderName());
                }

                standaloneBatch.setShader(standaloneShader, stats);
                setUniformAmbientMul(standaloneShader);
                standaloneOpen = true;
            }

            if (pass == LightCompositionPass.ORIGINAL)
                AmbientContributionRenderer.admit(frameQueue, i, standaloneShader, standaloneShader);
            int materialPass = AmbientContributionRenderer.materialPass(pass, frameQueue, i);
            if (LightCompositionPass.skip(materialPass, light, blendId)) continue;
            int blendKey = blendId + (light ? 16 : 0) + materialPass * 32;
            if (blendKey != curBlendId) {
                standaloneBatch.flush(stats);
                LightCompositionPass.apply(materialPass, light, blendId, standaloneBatch, standaloneShader, stats);
                curBlendId = blendKey;
            }

            AmbientContributionRenderer.applyColors(standaloneBatch, frameQueue, i, pass, Float.NaN);

            byte repeat = frameQueue.repeatFlags[i];
            if ((repeat & RenderRepeatFlags.ANY) == 0) {
                drawStandaloneEntry(i, tex);
            } else {
                drawRepeatedStandaloneEntry(i, tex, repeat);
            }
        }

        if (atlasOpen) {
            metricsBatch.end(stats);
        }

        if (standaloneOpen) {
            standaloneBatch.end(stats);
        }
    }

    private void drawAtlasEntry(int index, int texHandle) {
        drawAtlasEntry(index, texHandle, 0f, 0f);
    }

    private void drawAtlasEntry(int index, int texHandle, float dx, float dy) {
        metricsBatch.draw(
                texHandle,
                frameQueue.x1[index] + dx, frameQueue.drawY(index, 0) + dy,
                frameQueue.x2[index] + dx, frameQueue.drawY(index, 1) + dy,
                frameQueue.x3[index] + dx, frameQueue.drawY(index, 2) + dy,
                frameQueue.x4[index] + dx, frameQueue.drawY(index, 3) + dy,
                frameQueue.u1[index], frameQueue.atlasTopV(index),
                frameQueue.u2[index], frameQueue.atlasBottomV(index),
                frameQueue.drawU(index, 0), frameQueue.drawV(index, 0), frameQueue.drawU(index, 1), frameQueue.drawV(index, 1),
                frameQueue.drawU(index, 2), frameQueue.drawV(index, 2), frameQueue.drawU(index, 3), frameQueue.drawV(index, 3),
                stats
        );

        stats.drawnQuads++;
    }

    private void drawRepeatedAtlasEntry(int index, int texHandle, byte repeat) {
        if (!prepareRepeatRange(index, repeat)) {
            return;
        }

        float stepX = repeatedStepX(index);
        float stepY = repeatedStepY(index);

        for (int iy = repeatRange[2]; iy <= repeatRange[3]; iy++) {
            float dy = iy * stepY;

            for (int ix = repeatRange[0]; ix <= repeatRange[1]; ix++) {
                float dx = ix * stepX;
                if (frameQueue.hasVfxUvs(index)) {
                    drawAtlasEntry(index, texHandle, dx, dy);
                    continue;
                }

                metricsBatch.draw(
                        texHandle,
                        frameQueue.x1[index] + dx, frameQueue.y1[index] + dy,
                        frameQueue.x2[index] + dx, frameQueue.y2[index] + dy,
                        frameQueue.x3[index] + dx, frameQueue.y3[index] + dy,
                        frameQueue.x4[index] + dx, frameQueue.y4[index] + dy,
                        frameQueue.u1[index], frameQueue.atlasTopV(index),
                        frameQueue.u2[index], frameQueue.atlasBottomV(index),
                        stats
                );

                stats.drawnQuads++;
            }
        }
    }

    private void drawStandaloneEntry(int index, Texture tex) {
        drawStandaloneEntry(index, tex, 0f, 0f);
    }

    private void drawStandaloneEntry(int index, Texture tex, float dx, float dy) {
        standaloneBatch.drawTex(
                tex,
                frameQueue.x1[index] + dx, frameQueue.drawY(index, 0) + dy,
                frameQueue.x2[index] + dx, frameQueue.drawY(index, 1) + dy,
                frameQueue.x3[index] + dx, frameQueue.drawY(index, 2) + dy,
                frameQueue.x4[index] + dx, frameQueue.drawY(index, 3) + dy,
                frameQueue.u1[index], frameQueue.atlasTopV(index),
                frameQueue.u2[index], frameQueue.atlasBottomV(index),
                frameQueue.drawU(index, 0), frameQueue.drawV(index, 0), frameQueue.drawU(index, 1), frameQueue.drawV(index, 1),
                frameQueue.drawU(index, 2), frameQueue.drawV(index, 2), frameQueue.drawU(index, 3), frameQueue.drawV(index, 3),
                stats
        );

        stats.drawnQuads++;
    }

    private void drawRepeatedStandaloneEntry(int index, Texture tex, byte repeat) {
        if (!prepareRepeatRange(index, repeat)) {
            return;
        }

        float stepX = repeatedStepX(index);
        float stepY = repeatedStepY(index);

        for (int iy = repeatRange[2]; iy <= repeatRange[3]; iy++) {
            float dy = iy * stepY;

            for (int ix = repeatRange[0]; ix <= repeatRange[1]; ix++) {
                float dx = ix * stepX;
                if (frameQueue.hasVfxUvs(index)) {
                    drawStandaloneEntry(index, tex, dx, dy);
                    continue;
                }

                standaloneBatch.drawTex(
                        tex,
                        frameQueue.x1[index] + dx, frameQueue.y1[index] + dy,
                        frameQueue.x2[index] + dx, frameQueue.y2[index] + dy,
                        frameQueue.x3[index] + dx, frameQueue.y3[index] + dy,
                        frameQueue.x4[index] + dx, frameQueue.y4[index] + dy,
                        frameQueue.u1[index], frameQueue.atlasTopV(index),
                        frameQueue.u2[index], frameQueue.atlasBottomV(index),
                        stats
                );

                stats.drawnQuads++;
            }
        }
    }

    private boolean prepareRepeatRange(int index, byte repeat) {
        float x1 = frameQueue.x1[index];
        float y1 = frameQueue.y1[index];
        float x2 = frameQueue.x2[index];
        float y2 = frameQueue.y2[index];
        float x3 = frameQueue.x3[index];
        float y3 = frameQueue.y3[index];
        float x4 = frameQueue.x4[index];
        float y4 = frameQueue.y4[index];

        if (!isAxisAligned(x1, y1, x2, y2, x3, y3, x4, y4)) {
            setBaseRepeatRange();
            return true;
        }

        float baseMinX = min4(x1, x2, x3, x4);
        float baseMaxX = max4(x1, x2, x3, x4);
        float baseMinY = min4(y1, y2, y3, y4);
        float baseMaxY = max4(y1, y2, y3, y4);

        float stepX = baseMaxX - baseMinX;
        float stepY = baseMaxY - baseMinY;

        if (((repeat & RenderRepeatFlags.REPEAT_X) != 0 && stepX <= 0f)
                || ((repeat & RenderRepeatFlags.REPEAT_Y) != 0 && stepY <= 0f)) {
            setBaseRepeatRange();
            return true;
        }

        if (!repeatView.bounded) {
            setBaseRepeatRange();
            return true;
        }
        float viewportMinX = repeatView.minX;
        float viewportMaxX = repeatView.maxX;
        float viewportMinY = repeatView.minY;
        float viewportMaxY = repeatView.maxY;

        return calculateVisibleRange(
                viewportMinX,
                viewportMaxX,
                viewportMinY,
                viewportMaxY,
                baseMinX,
                baseMaxX,
                baseMinY,
                baseMaxY,
                repeat,
                MAX_REPEAT_DRAWS_PER_SLOT,
                repeatRange
        );
    }

    private void setBaseRepeatRange() {
        repeatRange[0] = 0;
        repeatRange[1] = 0;
        repeatRange[2] = 0;
        repeatRange[3] = 0;
    }

    private float repeatedStepX(int index) {
        return max4(frameQueue.x1[index], frameQueue.x2[index], frameQueue.x3[index], frameQueue.x4[index])
                - min4(frameQueue.x1[index], frameQueue.x2[index], frameQueue.x3[index], frameQueue.x4[index]);
    }

    private float repeatedStepY(int index) {
        return max4(frameQueue.y1[index], frameQueue.y2[index], frameQueue.y3[index], frameQueue.y4[index])
                - min4(frameQueue.y1[index], frameQueue.y2[index], frameQueue.y3[index], frameQueue.y4[index]);
    }

    private static boolean calculateVisibleRange(float viewportMinX,
                                                 float viewportMaxX,
                                                 float viewportMinY,
                                                 float viewportMaxY,
                                                 float baseMinX,
                                                 float baseMaxX,
                                                 float baseMinY,
                                                 float baseMaxY,
                                                 byte repeatFlags,
                                                 int maxDraws,
                                                 int[] outRange) {
        boolean repeatX = (repeatFlags & RenderRepeatFlags.REPEAT_X) != 0;
        boolean repeatY = (repeatFlags & RenderRepeatFlags.REPEAT_Y) != 0;

        if (!repeatX && !overlaps(baseMinX, baseMaxX, viewportMinX, viewportMaxX)) {
            return false;
        }
        if (!repeatY && !overlaps(baseMinY, baseMaxY, viewportMinY, viewportMaxY)) {
            return false;
        }

        float stepX = baseMaxX - baseMinX;
        float stepY = baseMaxY - baseMinY;

        if ((repeatX && stepX <= 0f) || (repeatY && stepY <= 0f)) {
            return false;
        }

        int minIx = repeatX ? floorToInt((viewportMinX - baseMaxX) / stepX) : 0;
        int maxIx = repeatX ? floorToInt((viewportMaxX - baseMinX) / stepX) : 0;
        int minIy = repeatY ? floorToInt((viewportMinY - baseMaxY) / stepY) : 0;
        int maxIy = repeatY ? floorToInt((viewportMaxY - baseMinY) / stepY) : 0;

        if (maxIx < minIx || maxIy < minIy) {
            return false;
        }

        long xCount = (long) maxIx - minIx + 1L;
        long yCount = (long) maxIy - minIy + 1L;
        long total = xCount * yCount;

        if (maxDraws > 0 && total > maxDraws) {
            if (repeatX && repeatY) {
                if (xCount >= maxDraws) {
                    maxIx = minIx + maxDraws - 1;
                    maxIy = minIy;
                } else {
                    long cappedY = Math.max(1L, maxDraws / xCount);
                    maxIy = minIy + (int) cappedY - 1;
                }
            } else if (repeatX) {
                maxIx = minIx + maxDraws - 1;
            } else if (repeatY) {
                maxIy = minIy + maxDraws - 1;
            }
        }

        outRange[0] = minIx;
        outRange[1] = maxIx;
        outRange[2] = minIy;
        outRange[3] = maxIy;
        return true;
    }

    private static boolean isAxisAligned(float x1, float y1,
                                         float x2, float y2,
                                         float x3, float y3,
                                         float x4, float y4) {
        return nearlyEqual(x1, x2)
                && nearlyEqual(x3, x4)
                && nearlyEqual(y1, y4)
                && nearlyEqual(y2, y3);
    }

    private static boolean nearlyEqual(float a, float b) {
        return Math.abs(a - b) <= AXIS_EPSILON;
    }

    private static float min4(float a, float b, float c, float d) {
        return Math.min(Math.min(a, b), Math.min(c, d));
    }

    private static float max4(float a, float b, float c, float d) {
        return Math.max(Math.max(a, b), Math.max(c, d));
    }

    private static int floorToInt(float value) {
        return (int) Math.floor(value);
    }

    private static boolean overlaps(float minA, float maxA, float minB, float maxB) {
        return !(maxA < minB || minA > maxB);
    }

    private void setUniformAmbientMul(ShaderProgram shader) {
        if (shader == null || !shader.hasUniform("u_ambientMul")) return;
        shader.setUniformf("u_ambientMul", 1f, 1f, 1f);
    }

    private ShaderParamsComponent entityParameters(int index) {
        return frameQueue.shaderParameters[index];
    }

    private void setUniform1f(ShaderProgram shader, String name, float value) {
        if (shader != null && shader.hasUniform(name)) shader.setUniformf(name, value);
    }

    private void setUniformLayerOffset(ShaderProgram shader) {
        if (shader != null && shader.hasUniform("u_layerOffset")) {
            shader.setUniformf("u_layerOffset", 0f, 0f);
        }
    }

    @Override
    public void setSystemProfiler(SystemProfiler profiler) {
        this.profiler = SystemProfilers.orDisabled(profiler);
    }
}
