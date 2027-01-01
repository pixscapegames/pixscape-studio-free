package games.pixscape.studio.ui.main;

import games.pixscape.studio.service.physics.ScenePhysicsSettingsService;
import games.pixscape.runtime.configuration.AtlasFilter;
import games.pixscape.studio.service.StandaloneTextureCache;
import com.artemis.BaseSystem;
import com.artemis.Aspect;
import com.artemis.ComponentMapper;
import com.artemis.World;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Cursor;
import com.badlogic.gdx.graphics.OrthographicCamera;
import com.badlogic.gdx.graphics.g2d.SpriteBatch;
import com.badlogic.gdx.math.Matrix4;
import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.InputListener;
import com.badlogic.gdx.scenes.scene2d.Stage;
import com.badlogic.gdx.scenes.scene2d.ui.TextField;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.IntSet;
import com.badlogic.gdx.utils.viewport.ScreenViewport;
import com.badlogic.gdx.utils.viewport.Viewport;
import com.kotcrab.vis.ui.widget.VisDialog;
import com.kotcrab.vis.ui.widget.VisTextField;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.ParticleEmitterComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.runtime.loading.WorldBootstrapResult;
import games.pixscape.runtime.loading.WorldConfigFactory;
import games.pixscape.runtime.profiling.FrameSystemProfiler;
import games.pixscape.runtime.profiling.ProfiledSystem;
import games.pixscape.runtime.render.*;
import games.pixscape.runtime.render.batch.GLCaps;
import games.pixscape.runtime.render.batch.MetricsBatch;
import games.pixscape.runtime.render.batch.performance.RenderStats;
import games.pixscape.runtime.render.batch.performance.RenderStatsSink;
import games.pixscape.runtime.service.*;
import games.pixscape.runtime.system.Box2dSyncSystem;
import games.pixscape.runtime.system.RenderParticleSyncSystem;
import games.pixscape.runtime.tiled.TileTransformFlags;
import games.pixscape.runtime.tiled.TiledLayerData;
import games.pixscape.runtime.tiled.TiledProjection;
import games.pixscape.runtime.tiled.profile.RuntimeTilesetProfiles;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.batch.BatchFactoryStudio;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.debug.StudioFrameProfiler;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.helper.CameraPan;
import games.pixscape.studio.helper.RenderRebindHelper;
import games.pixscape.studio.helper.StudioDrawContext;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.input.InputState;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.ops.EditorOps;
import games.pixscape.studio.ops.EditorOpsImpl;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.*;
import games.pixscape.studio.service.asset.StudioAnimationAssets;
import games.pixscape.studio.service.asset.StudioAnimationPreviewRefresher;
import games.pixscape.studio.service.asset.StudioAssetVisualResolver;
import games.pixscape.studio.service.atlas.AtlasStudioService;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationResult;
import games.pixscape.studio.service.gameobject.GameObjectAssetService;
import games.pixscape.studio.service.physics.PhysicsSelectionReconciler;
import games.pixscape.studio.service.physics.PhysicsSelectionService;
import games.pixscape.studio.service.physics.PolygonDrawSession;
import games.pixscape.studio.service.spatial.SpatialBlockSelectionService;
import games.pixscape.studio.service.spatial.SpatialTileSelectionService;
import games.pixscape.studio.service.tiled.*;
import games.pixscape.studio.system.*;
import games.pixscape.studio.ui.asset.dnd.DragContext;
import games.pixscape.studio.ui.asset.dnd.DragCursors;
import games.pixscape.studio.ui.asset.dnd.DragPayload;
import games.pixscape.studio.ui.contextmenu.StudioContextMenu;
import games.pixscape.studio.ui.modal.Dialogs;
import games.pixscape.studio.ui.modal.StudioDialog;
import games.pixscape.studio.ui.widget.TextInputWidget;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;
import space.earlygrey.shapedrawer.ShapeDrawer;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntFunction;

public class WorldCanvas implements SpatialPreviewInvariantBoundary.FrameProcessor,
        SpatialPreviewInvariantBoundary.FailureListener {

    private final StudioApplicationAdapter app;
    private MetricsBatch metricsBatch;
    private GpuSnapshotManager gpuSnapshotManager;
    private SceneEditorContext sceneEditorContext;
    private final Map<SceneEditorContext, SceneBinding> sceneBindings = new IdentityHashMap<>();
    private final java.util.Set<SceneEditorContext> importedRebindPending =
            java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean resourceImportBusy;

    public void showCompositionDiagnostic(String message) {
        if (message != null && !message.isBlank()) {
            Dialogs.showOKDialog(app.getUiStage(), "Game Object composition", message);
        }
    }

    public void setResourceImportBusy(boolean busy) {
        resourceImportBusy = busy;
    }

    private final Stage gridStage;
    private final games.pixscape.studio.ui.widget.ActorSpatialRectangleCanvasEditor actorShadowRectangleEditor;
    private final OrthographicCamera camera;
    final CanvasView view;
    private final OrthographicCamera box2dCamera;
    // Render state
    private DynamicEntityRenderState dynamicEntityState;
    private LayerStateSOA layerState;
    private FrameRenderQueue frameQueue;
    private VfxRenderState vfxState;
    private TiledRenderState tiledState;
    private StudioDisplayOffsetResolver displayOffsetResolver;

    // Drawer
    private final ShapeDrawer drawer;
    private final StudioDrawContext worldDrawCtx;

    // Services
    private final StudioFrameProfiler frameProfiler;
    private final FrameSystemProfiler systemProfiler;
    private final SpatialPreviewInvariantBoundary spatialInvariantBoundary = new SpatialPreviewInvariantBoundary();
    private ZOrderRuntimeService zOrderRuntimeService;
    private PhysicsService physicsService;
    private final StudioEditingModeService studioEditingModeService;
    private final AtlasStudioService atlasStudioService;
    private final StudioAssetVisualResolver assetVisualResolver;
    private final AnimationRegistry animationRegistry;
    private StudioAnimationPreviewRefresher animationPreviewRefresher;
    private final ShaderService shaderService;
    private AlignService alignService;
    // Unlike the World-bound service this belongs to the project, outside SceneBinding.
    private SceneClipboard sceneClipboard = new SceneClipboard();
    private ClipboardService clipboardService;

    public void resetSceneClipboard() {
        sceneClipboard = new SceneClipboard();
    }
    private PolygonDrawSession polygonDrawSession;
    private String defaultShaderName;
    private GameObjectAssetService gameObjectAssetService;
    private KeyboardNudgeService keyboardNudgeService;

    // tiled
    private TiledPaintService tiledPaintService;
    private TiledToolService tiledToolService;
    private TiledAllocatorService tiledAllocatorService;
    private TiledFallbackSystem tiledFallbackSystem;
    private AnimationFallbackSystem animationFallbackSystem;
    private StudioParticleFallbackSystem studioParticleFallbackSystem;
    private ParticleRuntimeAvailabilityRefreshRequest particleAvailabilityRefresh;
    private TiledGhostPreviewSystem tiledGhostPreviewSystem;
    private TiledPreviewService tiledPreviewService;
    private TiledMutationController tiledMutationController;
    private RuntimeTilesetProfiles studioTilesetProfiles;
    private final TileAnimationRegistry tileAnimationRegistry;
    // tiled rect
    private boolean rectActive = false;
    private int rectMapEntityId = -1;
    private int rectStartGX;
    private int rectStartGY;

    // Undo redo
    // Artemis completes batched deletions after systems run, so structural history needs one later pass.
    private boolean selectionReconciliationPending;

    // Operations
    private EditorOps editorOps;
    private EditorOps.AtlasInputsChangedListener atlasInputsChangedListener;

    // Mouse handling
    private StudioContextMenu contextMenu;
    private final InputState inputState;
    private final CoordSpaces coordSpaces;
    private final Matrix4 tmp = new Matrix4();
    private boolean pointerInside = false;
    private boolean panning;
    private int panPointer = -1;
    private final HudDeleteKeyGate hudDeleteKeyGate = new HudDeleteKeyGate();
    private final Vector2 previousPanScreen = new Vector2();
    private final Vector2 currentPanScreen = new Vector2();
    private final Vector2 previousPanWorld = new Vector2();
    private final Vector2 currentPanWorld = new Vector2();
    private final Vector2 tmpWorldPos = new Vector2();
    private final Vector2 tmpBeforeScroll = new Vector2();
    private final Vector2 tmpAfterScroll = new Vector2();
    private final Vector2 tmpUiStageCoords = new Vector2();
    private Cursor currentCursor;
    private boolean currentCursorForbidden;
    private boolean tiledCursorValid;
    private int tiledCursorGX;
    private int tiledCursorGY;
    private final TiledCursorResolver.Result tiledCursorResult = new TiledCursorResolver.Result();


    // Box2D (lazy init + enable/disable system)
    private Box2dWorldService box2dWorldService;
    private Box2dSyncSystem box2dSyncSystem;
    private GizmoSystem gizmoSystem;
    private TiledObjectOverlaySystem tiledObjectOverlaySystem;
    private final GridActor gridActor;
    private boolean lastPhysicsEnabled = false;
    private float lastPpm = Float.NaN;
    private float lastGx = Float.NaN;
    private float lastGy = Float.NaN;
    private boolean lastDoSleep = true;
    private boolean physicsEnabled;


    public WorldCanvas(StudioApplicationAdapter app,
                       ShapeDrawer sharedDrawer,
                       SceneEditorContext sceneEditorContext,
                       StudioEditingModeService studioEditingModeService) {
        this.app = app;
        this.drawer = sharedDrawer;
        this.sceneEditorContext = Objects.requireNonNull(sceneEditorContext, "sceneEditorContext");
        this.studioEditingModeService = Objects.requireNonNull(
                studioEditingModeService, "studioEditingModeService");
        this.studioEditingModeService.setActiveSceneSubmodeSink(mode -> {
            SceneEditorContext activeContext = getAttachedSceneContext();
            if (activeContext != null) activeContext.rememberSceneSubmode(mode);
        });
        camera = new OrthographicCamera();
        box2dCamera = new OrthographicCamera();
        gridStage = new Stage(new ScreenViewport(camera), app.getUiStage().getBatch());
        view = new CanvasView(gridStage.getViewport(), app::currentCanvasCenter,
                pose -> applyView(pose.x(), pose.y(), pose.zoom()));
        worldDrawCtx = new StudioDrawContext(
                (SpriteBatch) app.getUiStage().getBatch(),
                drawer,
                camera,
                gridStage.getViewport());
        coordSpaces = new CoordSpaces(camera, gridStage.getViewport(), gridStage, app.getUiStage());
        gridActor = new GridActor(worldDrawCtx);
        gridActor.setFreeMode();
        gridStage.addActor(gridActor);

        inputState = new InputState();
        actorShadowRectangleEditor = new games.pixscape.studio.ui.widget.ActorSpatialRectangleCanvasEditor(
                this, this::ordinaryEditingAllowed);
        app.getUiStage().addActor(actorShadowRectangleEditor);
        frameProfiler = StudioFrameProfiler.fromSystemProperties();
        systemProfiler = frameProfiler.createSystemProfiler();
        frameProfiler.setSystemProfiler(systemProfiler);
        atlasStudioService = new AtlasStudioService(this);
        assetVisualResolver = new StudioAssetVisualResolver(
                atlasStudioService,
                id -> null,
                StudioAssetVisualResolver.projectStandaloneAccess()
        );
        atlasStudioService.setAssetVisualResolver(assetVisualResolver);
        animationRegistry = new AnimationRegistry();
        shaderService = new ShaderService(app);
        tileAnimationRegistry = new TileAnimationRegistry();

        bindParticleControlChanges();
        addGridStageInputListener();
        handleShortcuts();
        bindPhysicsDebugEvents();
        bindEditorModeChanged();
        bindTiledMutationContextChanges();

        createWorld(sceneEditorContext,
                ProjectConfig.getInstance() != null
                        ? ProjectConfig.getInstance().getCurrentSceneMeta() : null);
        sceneBindings.put(sceneEditorContext, SceneBinding.capture(this));
        sceneEditorContext.attached();
        centerCamera();
    }

    private World world() {
        return requireBoundContext().world();
    }

    private HistoryManager historyManager() {
        return sceneEditorContext.historyManager();
    }

    private SelectionService selectionService() {
        return sceneEditorContext.selectionService();
    }

    private LayerService layerService() {
        return sceneEditorContext.layerService();
    }

    private IdentityRegistry identityRegistry() {
        return sceneEditorContext.identityRegistry();
    }

    private PhysicsSelectionService physicsSelectionService() {
        return sceneEditorContext.physicsSelectionService();
    }

    private PhysicsSelectionReconciler physicsSelectionReconciler() {
        return sceneEditorContext.physicsSelectionReconciler();
    }

    private SpatialBlockSelectionService spatialBlockSelectionService() {
        return sceneEditorContext.spatialBlockSelectionService();
    }

    private SpatialTileSelectionService spatialTileSelectionService() {
        return sceneEditorContext.spatialTileSelectionService();
    }

    private SceneEditorContext requireAttachedContext() {
        if (sceneEditorContext == null || !sceneEditorContext.isActive()) {
            throw new IllegalStateException("WorldCanvas has no active Scene context attached.");
        }
        return sceneEditorContext;
    }

    private SceneEditorContext requireBoundContext() {
        if (sceneEditorContext == null || !sceneEditorContext.isInitialized()) {
            throw new IllegalStateException("WorldCanvas has no live Scene context bound.");
        }
        return sceneEditorContext;
    }

    /**
     * Creates a fully live but suspended Scene context without publishing a document tab.
     */
    public SceneEditorContext createSceneContext(String canonicalSceneIdentity, SceneMeta sceneMeta) {
        return createEditorContext(canonicalSceneIdentity, sceneMeta, EditorDocumentType.SCENE);
    }

    public SceneEditorContext createEditorContext(String canonicalSceneIdentity, SceneMeta sceneMeta,
                                                 EditorDocumentType documentType) {
        SceneEditorContext previous = sceneEditorContext;
        SceneBinding previousBinding = previous != null ? SceneBinding.capture(this) : null;
        if (previous != null) sceneBindings.put(previous, previousBinding);

        SceneEditorContext candidate = new SceneEditorContext(
                canonicalSceneIdentity, studioEditingModeService, documentType);
        try {
            createWorld(candidate, sceneMeta);
            candidate.captureView(0f, 0f, 1f);
            sceneBindings.put(candidate, SceneBinding.capture(this));
            candidate.detached();
            if (previous != null) {
                SceneBinding.apply(this, previousBinding);
                sceneEditorContext = previous;
            } else {
                sceneEditorContext = null;
            }
            return candidate;
        } catch (RuntimeException ex) {
            if (candidate.isInitialized()) candidate.dispose();
            if (previous != null) {
                SceneBinding.apply(this, previousBinding);
                sceneEditorContext = previous;
            } else {
                sceneEditorContext = null;
            }
            throw ex;
        }
    }

    /**
     * Attaches the one Scene allowed to render, process, and receive world input.
     */
    public void attach(SceneEditorContext context) {
        validateAttachment(context);
        if (sceneEditorContext == context && context.isActive()) return;
        SceneBinding binding = sceneBindings.get(context);
        detach();
        SceneBinding.apply(this, binding);
        sceneEditorContext = context;
        if (contextMenu != null) contextMenu.bindSceneContext(this);
        if (gpuSnapshotManager != null && context.documentType() == EditorDocumentType.SCENE
                && context.sceneIdentity() != null) {
            gpuSnapshotManager.bindActiveSnapshot(context.sceneIdentity());
        }
        restoreView(context);
        context.attached();
        synchronizeAtlasPublication(context);
        if (importedRebindPending.remove(context))
            RenderRebindHelper.rebindAfterAtlasChange(this, context.sceneIdentity(), assetVisualResolver);
        configureViewForAttachedSelection();
    }

    /**
     * Validates an activation before the document manager or canvas changes state.
     */
    public void validateAttachment(SceneEditorContext context) {
        Objects.requireNonNull(context, "context");
        if (context.isDisposed() || !context.isInitialized()) {
            throw new IllegalStateException("Cannot attach an unavailable Scene context.");
        }
        if (!sceneBindings.containsKey(context)) {
            throw new IllegalStateException("Scene context has no WorldCanvas binding.");
        }
    }

    /**
     * Suspends the active Scene without clearing, serializing, or disposing it.
     */
    public SceneEditorContext detach() {
        view.invalidate();
        SceneEditorContext detached = sceneEditorContext;
        if (detached == null) return null;
        if (detached.isActive()) {
            captureView(detached);
            sceneBindings.put(detached, SceneBinding.capture(this));
            detached.detached();
        }
        cancelPointerInteraction();
        sceneEditorContext = null;
        if (gpuSnapshotManager != null) {
            gpuSnapshotManager.unbindActiveSnapshot();
        }
        return detached;
    }

    /**
     * Releases canvas-side resources before the document disposes its World.
     */
    public void releaseSceneContext(SceneEditorContext context) {
        if (context == null) return;
        if (sceneEditorContext == context) detach();
        SceneBinding binding = sceneBindings.remove(context);
        importedRebindPending.remove(context);
        if (binding != null && binding.box2dWorldService != null) {
            binding.box2dWorldService.dispose();
            binding.box2dWorldService = null;
        }
        if (gpuSnapshotManager != null && context.documentType() == EditorDocumentType.SCENE
                && context.sceneIdentity() != null) {
            gpuSnapshotManager.releaseScene(context.sceneIdentity());
        }
    }

    public SceneEditorContext getAttachedSceneContext() {
        return sceneEditorContext != null && sceneEditorContext.isActive()
                ? sceneEditorContext : null;
    }

    public boolean isAttached(SceneEditorContext context) {
        return context != null && context == getAttachedSceneContext();
    }

    /** Cold request-time ownership lookup. Asset documents never own a Scene publication. */
    public SceneEditorContext findAtlasOwner(String sceneTag) {
        SceneEditorContext owner = null;
        for (SceneEditorContext context : sceneBindings.keySet()) {
            if (!context.isDisposed() && context.documentType() == EditorDocumentType.SCENE
                    && Objects.equals(sceneTag, context.sceneIdentity())) {
                if (owner != null) {
                    throw new IllegalStateException("Multiple Scene contexts own atlas: " + sceneTag);
                }
                owner = context;
            }
        }
        return owner;
    }

    public boolean ownsSceneContext(SceneEditorContext context) {
        return context != null && !context.isDisposed() && sceneBindings.containsKey(context);
    }

    /** Publication/activation boundary only; an unchanged tab costs one revision comparison. */
    public void synchronizeAtlasPublication(SceneEditorContext context) {
        if (!isAttached(context) || context.documentType() != EditorDocumentType.SCENE) {
            return;
        }
        String tag = context.sceneIdentity();
        int revision = atlasStudioService.publicationRevision(tag);
        // Revisions survive unload, including when a new project reuses this tag.
        if (revision <= context.appliedAtlasPublicationRevision() || atlasStudioService.getAtlas(tag) == null) {
            return;
        }
        context.synchronizeAtlasPublication(revision, () -> {
            RenderRebindHelper.rebindAfterPreparedSnapshot(this, tag, assetVisualResolver);
            var tiled = context.world().getMapper(TiledLayerComponent.class);
            var entities = context.world().getAspectSubscriptionManager()
                    .get(Aspect.all(TiledLayerComponent.class)).getEntities();
            for (int i = 0; i < entities.size(); i++) {
                var layer = tiled.get(entities.get(i));
                if (layer.data != null) {
                    layer.data.markAllChunksContentDirty();
                }
            }
            requestTiledFallbackValidation();
            rebindParticleAtlas(tag);
        });
    }

    private void captureView(SceneEditorContext context) {
        context.captureView(camera.position.x, camera.position.y, camera.zoom);
    }

    private void restoreView(SceneEditorContext context) {
        if (context.hasViewState()) {
            applyView(context.cameraX(), context.cameraY(), context.cameraZoom());
        } else {
            syncView();
        }
    }

    private void configureViewForAttachedSelection() {
        if (selectionService().isTiledMapEditingTargetActive()) configureTileMode();
        else configureEntityMode();
        publishTiledCursor(false, 0, 0);
    }

    private void cancelPointerInteraction() {
        var objectEditor = getTiledObjectEditor();
        if (objectEditor != null) {
            objectEditor.cancel();
        }
        actorShadowRectangleEditor.cancel();
        if (sceneEditorContext != null && sceneEditorContext.isInitialized()) {
            PickingSystem picking = world().getSystem(PickingSystem.class);
            if (picking != null) {
                picking.cancelLightValueGesture();
                picking.cancelTiledTranslationGesture();
                picking.cancelFixtureResize();
                picking.clearHoverState();
            }
        }
        gridStage.cancelTouchFocus();
        panning = false;
        panPointer = -1;
        pointerInside = false;
        rectActive = false;
        rectMapEntityId = -1;
        inputState.clearAll();
        clearCursorIfAny();
    }

    private void createWorld(SceneEditorContext targetContext, SceneMeta targetSceneMeta) {
        targetContext.collectActiveUiSubscriptions(() -> assembleWorld(targetContext, targetSceneMeta));
    }

    private void assembleWorld(SceneEditorContext targetContext, SceneMeta targetSceneMeta) {
        sceneEditorContext = Objects.requireNonNull(targetContext, "targetContext");
        ProjectConfig cfg = ProjectConfig.getInstance();
        box2dWorldService = null;
        box2dSyncSystem = null;
        rectActive = false;
        rectMapEntityId = -1;
        selectionReconciliationPending = false;
        lastPhysicsEnabled = false;
        lastPpm = Float.NaN;
        lastGx = Float.NaN;
        lastGy = Float.NaN;
        lastDoSleep = true;
        physicsEnabled = false;

        dynamicEntityState = new DynamicEntityRenderState();
        layerState = new LayerStateSOA();
        DrawList drawList = new DrawList();
        frameQueue = new FrameRenderQueue(false);
        vfxState = new VfxRenderState();
        tiledState = new TiledRenderState();
        tiledAllocatorService = new TiledAllocatorService(tileAnimationRegistry);
        polygonDrawSession = new PolygonDrawSession();
        particleAvailabilityRefresh = new ParticleRuntimeAvailabilityRefreshRequest();

        GLCaps caps = GLCaps.detect();

        if (metricsBatch == null) {
            BatchFactoryStudio.Result r = BatchFactoryStudio.create(atlasStudioService, caps);
            metricsBatch = r.batch;
            defaultShaderName = r.defaultShaderName;
            gpuSnapshotManager = new GpuSnapshotManager(atlasStudioService, metricsBatch);
        }
        markSnapshotDirtyIfSceneLoaded("world-created");

        RenderStats stats = new RenderStats();
        RenderStatsSink statsSink = new RenderStatsSink(0.5f);

        new RenderContext(dynamicEntityState, layerState, drawList, frameQueue, vfxState, tiledState, metricsBatch, caps);

        layerState.setCapacity(32);
        SceneMeta sceneMeta = targetSceneMeta;

        int defaultShaderIdx = ShaderRegistry.indexOf(defaultShaderName);


        LightIconOverlaySystem lightIconOverlaySystem =
                new LightIconOverlaySystem(worldDrawCtx, camera);

        tiledPreviewService = new TiledPreviewService();
        tiledObjectOverlaySystem = new TiledObjectOverlaySystem(worldDrawCtx);

        // NEW: inject PhysicsSelectionService
        gizmoSystem = new GizmoSystem(
                worldDrawCtx,
                inputState,
                coordSpaces,
                tiledState,
                physicsSelectionService(),
                spatialBlockSelectionService(),
                spatialTileSelectionService(),
                tiledPreviewService,
                polygonDrawSession
        );

        PickingSystem pickingSystem = new PickingSystem(
                camera,
                coordSpaces,
                inputState,
                historyManager(),
                historyManager().historyIds(),
                app.getUiStage(),
                tiledState,
                physicsSelectionService(),
                physicsSelectionReconciler(),
                spatialBlockSelectionService(),
                spatialTileSelectionService(),
                polygonDrawSession
        );

        FileHandle effectsRoot = resolveEffectsRoot(cfg);
        FileHandle particleImagesRoot = resolveImagesRoot(cfg);

        final AssetMetaDatabase assetMetaDatabaseForFallback = loadAssetMetaDatabaseIfAvailable(cfg);
        assetVisualResolver.setAssetMetaLookup(assetMetaDatabaseForFallback::findById);
        reloadAnimationRegistry(assetMetaDatabaseForFallback);
        animationPreviewRefresher = new StudioAnimationPreviewRefresher(
                dynamicEntityState,
                assetVisualResolver,
                assetMetaDatabaseForFallback::findById
        );
        studioTilesetProfiles = StudioTilesetProfileResolver.buildRuntimeProfiles(assetMetaDatabaseForFallback);

        WorldBootstrapResult bootstrap =
                WorldConfigFactory.buildWorld(
                        camera,
                        dynamicEntityState,
                        layerState,
                        drawList,
                        frameQueue,
                        vfxState,
                        tiledState,
                        stats,
                        defaultShaderIdx,
                        atlasStudioService,
                        effectsRoot,
                        () -> new StudioRenderSubmitSystem(
                                layerState,
                                frameQueue,
                                camera,
                                metricsBatch,
                                stats,
                                statsSink,
                                sceneMeta != null && sceneMeta.forwardLighting
                        ).setSceneSettings(sceneMeta).setRenderDomains(dynamicEntityState, tiledState)
                                .setAfterWorldDraw(() -> drawGrid(true)),
                        sceneMeta,
                        0,
                        tileAnimationRegistry,
                        animationRegistry,
                        studioTilesetProfiles,
                        systemProfiler,
                        new IdentityLayerDisplayOffsetResolver(),

                        // pre-render: Studio fallback systems before draw-list build
                        pre_render -> {
                            assert assetMetaDatabaseForFallback != null;
                            pre_render.with(
                                    profiled(animationFallbackSystem = new AnimationFallbackSystem(
                                            dynamicEntityState,
                                            assetVisualResolver,
                                            assetMetaDatabaseForFallback::findById
                                    )),
                                    profiled(tiledFallbackSystem = new TiledFallbackSystem(
                                            tiledState,
                                            assetVisualResolver,
                                            assetMetaDatabaseForFallback::findById,
                                            tileAnimationRegistry
                                    )),
                                    profiled(studioParticleFallbackSystem = new StudioParticleFallbackSystem(
                                            vfxState,
                                            camera,
                                            atlasStudioService,
                                            effectsRoot,
                                            particleImagesRoot,
                                            defaultShaderIdx
                                    ))
                            );
                        },

                        // post-render: UI/editor overlays and interaction systems
                        post_render -> post_render.with(
                                profiled(tiledGhostPreviewSystem = new TiledGhostPreviewSystem(
                                        worldDrawCtx,
                                        assetVisualResolver,
                                        tiledPreviewService,
                                        assetMetaDatabaseForFallback::findById,
                                        tileAnimationRegistry
                                )),
                                profiled(new UiRefreshDispatchSystem()),
                                lightIconOverlaySystem,
                                tiledObjectOverlaySystem,
                                pickingSystem,
                                gizmoSystem
                        )
                );

        World assembledWorld = bootstrap.getWorld();
        targetContext.initializeWorld(
                assembledWorld, tiledAllocatorService, sceneMeta);
        targetContext.historyManager().configureSceneLighting(assembledWorld, sceneMeta, accept -> {
            games.pixscape.studio.ui.modal.StudioDialog dialog = new games.pixscape.studio.ui.modal.StudioDialog("Forward rendering") {
                @Override
                protected void result(Object result) {
                    if (Boolean.TRUE.equals(result) && !targetContext.isDisposed()) accept.run();
                }
            };
            dialog.text("Forward rendering supports at most one active light. Switch to Legacy to activate another light.");
            dialog.button("Switch to Legacy", true);
            dialog.button("Cancel", false);
            dialog.show(app.getUiStage());
        });
        displayOffsetResolver = new StudioDisplayOffsetResolver(
                world(), dynamicEntityState, layerState, camera);
        animationPreviewRefresher.bindWorld(world());
        targetContext.entityProperties().bindAnimationAssets(animationPreviewRefresher::assetMeta,
                animationPreviewRefresher::refreshSelectedFrame);
        if (studioParticleFallbackSystem != null) {
            studioParticleFallbackSystem.setRuntimeParticleSystem(
                    world().getSystem(RenderParticleSyncSystem.class));
        }
        physicsSelectionReconciler().bindWorld(world());
        tiledMutationController = new TiledMutationController(
                world(), historyManager(), () -> app != null ? app.getSceneService() : null);

        tiledPaintService = new TiledPaintService();
        tiledToolService = new TiledToolService();

        box2dSyncSystem = world().getSystem(Box2dSyncSystem.class);
        if (box2dSyncSystem != null) {
            box2dSyncSystem.setEnabled(false);
            box2dSyncSystem.setStepEnabled(false);
        }

        // Services
        keyboardNudgeService = new KeyboardNudgeService(world(), historyManager(), selectionService());
        gizmoSystem.setSelectionService(selectionService());
        gizmoSystem.setCanvasVisuals(dynamicEntityState, this::ordinaryEditingAllowed);
        physicsService = new PhysicsService(world(), box2dWorldService, sceneMeta);
        targetContext.bindScenePhysics(new PhysicsBinding(targetContext), physicsService);
        alignService = new AlignService(this);

        clipboardService = new ClipboardService(this, identityRegistry(),
                targetContext.documentType() == EditorDocumentType.SCENE ? sceneClipboard : new SceneClipboard());

        gameObjectAssetService = new GameObjectAssetService(
                world(), historyManager(), identityRegistry(),
                entityId -> requestParticleRuntimeAvailabilityRefreshIfParticleEntity(targetContext, entityId),
                entityId -> {
                    if (entityId >= 0) targetContext.selectionService().selectOnly(entityId);
                    else targetContext.selectionService().clearSelection();
                }, selectionService(), physicsService, () -> targetSceneMeta != null && targetSceneMeta.physicsEnabled,
                targetContext.documentType());

        var objectEditor = new games.pixscape.studio.service.tiled.TiledObjectEditor(world(), historyManager(),
                selectionService(), layerService(), studioEditingModeService, tiledToolService);
        pickingSystem.setTiledObjectEditor(objectEditor);
        gizmoSystem.setTiledObjectEditor(objectEditor);

        // Wiring
        pickingSystem.setSelectionService(selectionService());
        pickingSystem.setLayerService(layerService());
        pickingSystem.setPhysicsService(physicsService);
        pickingSystem.setDisplayOffsetResolver(displayOffsetResolver);

        lightIconOverlaySystem.setLayerService(layerService());
        lightIconOverlaySystem.setSelectionService(selectionService());
        lightIconOverlaySystem.setDisplayOffsetResolver(displayOffsetResolver);
        tiledObjectOverlaySystem.setLayerService(layerService());
        tiledObjectOverlaySystem.setSelectionService(selectionService());
        tiledObjectOverlaySystem.setDisplayOffsetResolver(displayOffsetResolver);

        gizmoSystem.setLayerService(layerService());
        gizmoSystem.setPhysicsService(physicsService);
        gizmoSystem.setDisplayOffsetResolver(displayOffsetResolver);
        gizmoSystem.setEditingModeService(studioEditingModeService);

        zOrderRuntimeService = new ZOrderRuntimeService(world());

        editorOps = new EditorOpsImpl(this, identityRegistry());
        if (app.getSceneService() != null) {
            ((EditorOpsImpl) editorOps).setSceneService(app.getSceneService());
        }

        if (contextMenu == null) {
            contextMenu = new StudioContextMenu(this, app.getUiStage());
            app.getUiStage().getRoot().addListener(contextMenu);
        }

        if (atlasInputsChangedListener != null) {
            editorOps.setAtlasInputsChangedListener(atlasInputsChangedListener);
        }

        physicsEnabled = sceneMeta != null && sceneMeta.physicsEnabled;
        if (physicsEnabled) {
            ensureBox2dFromMeta(sceneMeta);
        }
    }

    private <T extends BaseSystem> T profiled(T system) {
        if (system instanceof ProfiledSystem) {
            ((ProfiledSystem) system).setSystemProfiler(systemProfiler);
        }
        return system;
    }

    public void refreshProjectBoundServices() {
        refreshProjectBoundServices(false);
    }

    /** A newly published complete snapshot already covers the refreshed project roots. */
    public void refreshProjectBoundServices(boolean preparedSnapshotPublished) {
        ProjectConfig cfg = ProjectConfig.getInstance();

        FileHandle effectsRoot = resolveEffectsRoot(cfg);
        FileHandle imagesRoot = resolveImagesRoot(cfg);

        RenderParticleSyncSystem runtimeParticleSystem =
                world().getSystem(RenderParticleSyncSystem.class);

        if (runtimeParticleSystem != null) {
            runtimeParticleSystem.setEffectsRoot(effectsRoot);
        }

        if (studioParticleFallbackSystem != null) {
            studioParticleFallbackSystem.setEffectsRoot(effectsRoot);
            studioParticleFallbackSystem.setImagesRoot(imagesRoot);
        }

        refreshParticleRuntimeAvailability();

        if (gpuSnapshotManager != null && !preparedSnapshotPublished) {
            markSnapshotDirtyIfSceneLoaded("project-bound-services-refreshed");
        }
    }

    /**
     * Rebuilds authored and declared particle resources at an authoring publication boundary.
     */
    public void refreshParticleRuntimeAvailability() {
        RenderParticleSyncSystem runtimeParticleSystem =
                world().getSystem(RenderParticleSyncSystem.class);
        if (runtimeParticleSystem == null) return;

        runtimeParticleSystem.invalidateAllEffects();
        if (studioParticleFallbackSystem != null) {
            studioParticleFallbackSystem.invalidateAll();
        }

        prepareParticleRuntimeAvailability(runtimeParticleSystem, false);
    }

    private void rebindParticleAtlas(String tag) {
        var runtime = world().getSystem(RenderParticleSyncSystem.class);
        if (runtime == null) {
            return;
        }
        prepareParticleRuntimeAvailability(runtime, true);
        if (studioParticleFallbackSystem != null) {
            studioParticleFallbackSystem.publishAtlas(tag, runtime);
        }
    }

    /** New/history-restored emitters may enter the subscription after the publication barrier. */
    private void prepareCreatedParticleResources() {
        var runtime = world().getSystem(RenderParticleSyncSystem.class);
        if (runtime == null) {
            return;
        }
        prepareParticleRuntimeAvailability(runtime, false);
        String tag = currentSceneTag();
        if (studioParticleFallbackSystem != null && tag != null && atlasStudioService.getAtlas(tag) != null) {
            studioParticleFallbackSystem.publishAtlas(tag, runtime);
        }
    }

    private void prepareParticleRuntimeAvailability(RenderParticleSyncSystem runtimeParticleSystem,
                                                    boolean atlasPublication) {
        SceneMeta sceneMeta = sceneEditorContext != null ? sceneEditorContext.sceneMeta() : null;
        if (sceneMeta == null) return;

        Array<String> declaredEffectPaths = new Array<>();
        if (sceneMeta.runtimeAvailability != null
                && sceneMeta.runtimeAvailability.particleEffectPaths != null) {
            for (String effectPath : sceneMeta.runtimeAvailability.particleEffectPaths) {
                declaredEffectPaths.add(effectPath);
            }
        }
        String sceneTag = sceneEditorContext.sceneIdentity();
        if (atlasPublication) {
            runtimeParticleSystem.rebindAtlas(sceneTag, declaredEffectPaths);
        }
        runtimeParticleSystem.prepareRuntimeAvailability(
                sceneTag, declaredEffectPaths);
    }

    /**
     * Queues an authoring-only Runtime particle availability rebuild after the next ECS step.
     */
    public void requestParticleRuntimeAvailabilityRefresh() {
        particleAvailabilityRefresh.request();
    }

    /**
     * Queues a rebuild when a generic create/restore operation produced a particle entity.
     */
    public void requestParticleRuntimeAvailabilityRefreshIfParticleEntity(int entityId) {
        requestParticleRuntimeAvailabilityRefreshIfParticleEntity(getAttachedSceneContext(), entityId);
    }

    public void requestParticleRuntimeAvailabilityRefreshIfParticleEntity(SceneEditorContext context, int entityId) {
        if (context == null || context.isDisposed() || entityId < 0) return;
        if (context.world().getMapper(ParticleEmitterComponent.class).has(entityId)) {
            SceneBinding binding = sceneBindings.get(context);
            if (binding != null) binding.particleAvailabilityRefresh.request();
        }
    }

    private AssetMetaDatabase loadAssetMetaDatabaseIfAvailable(ProjectConfig cfg) {
        AssetMetaDatabase empty = new AssetMetaDatabase();

        if (cfg == null || cfg.projectFileName == null || cfg.projectFileName.isBlank()) {
            return empty;
        }

        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle metaFile = projectDir.child(StudioFs.FILE_ASSETS_JSON);

        if (!metaFile.exists()) {
            return empty;
        }

        return AssetMetaDatabase.load(metaFile);
    }

    public void bindAssetMetaLookup(IntFunction<AssetMeta> assetMetaLookup) {
        if (assetMetaLookup != null) {
            assetVisualResolver.setAssetMetaLookup(assetMetaLookup);
            if (animationPreviewRefresher != null) {
                animationPreviewRefresher.setAssetMetaLookup(assetMetaLookup);
            }
        }
        if (tiledFallbackSystem != null && assetMetaLookup != null) {
            tiledFallbackSystem.setAssetMetaLookup(assetMetaLookup);
        }
        if (animationFallbackSystem != null && assetMetaLookup != null) {
            animationFallbackSystem.setAssetMetaLookup(assetMetaLookup);
        }
        if (tiledGhostPreviewSystem != null && assetMetaLookup != null) {
            tiledGhostPreviewSystem.setAssetMetaLookup(assetMetaLookup);
        }
    }

    /**
     * Publishes one authoritative metadata database to every Studio consumer.
     */
    public void publishAssetMetaDatabase(AssetMetaDatabase assetMetaDatabase) {
        AssetMetaDatabase published = Objects.requireNonNull(
                assetMetaDatabase, "assetMetaDatabase");
        bindAssetMetaLookup(published::findById);
        reloadDerivedAssetMetadata(published);
        for (SceneBinding binding : sceneBindings.values()) {
            StudioTilesetProfileResolver.reloadRuntimeProfiles(binding.studioTilesetProfiles, published);
            if (binding.tiledFallbackSystem != null) {
                binding.tiledFallbackSystem.setAssetMetaLookup(published::findById);
                binding.tiledFallbackSystem.requestValidation();
            }
            if (binding.animationFallbackSystem != null)
                binding.animationFallbackSystem.setAssetMetaLookup(published::findById);
            if (binding.animationPreviewRefresher != null)
                binding.animationPreviewRefresher.setAssetMetaLookup(published::findById);
            if (binding.tiledGhostPreviewSystem != null)
                binding.tiledGhostPreviewSystem.setAssetMetaLookup(published::findById);
        }
    }

    public void importedAssetPixelsChanged(java.util.Set<Integer> changedIds) {
        app.getBottomBar().importedPixelsChanged();
        EventFlow.i().publish(new EventFlow.AssetVisualsChanged(changedIds));
        assetVisualResolver.invalidateImportedPixels(changedIds);
        requestTiledFallbackValidation();
        for (SceneBinding binding : sceneBindings.values())
            if (binding.tiledFallbackSystem != null) binding.tiledFallbackSystem.requestValidation();
        rebindImportedSceneResources();
    }

    public void rebindImportedSceneResources() {
        java.util.Set<String> tags = new java.util.HashSet<>();
        for (String tag : atlasStudioService.listTags()) tags.add(tag);
        rebindImportedSceneResources(tags);
    }

    public void rebindImportedSceneResources(java.util.Set<String> atlasTags) {
        for (SceneEditorContext context : sceneBindings.keySet()) {
            World world = context.world();
            var mapper = world.getMapper(TiledLayerComponent.class);
            var entities = world.getAspectSubscriptionManager().get(com.artemis.Aspect.all(TiledLayerComponent.class)).getEntities();
            for (int i = 0; i < entities.size(); i++) {
                TiledLayerComponent tiled = mapper.get(entities.get(i));
                if (tiled != null && tiled.data != null && atlasTags.contains(tiled.atlasTag))
                    tiled.data.markAllChunksContentDirty();
            }
        }
        importedRebindPending.addAll(sceneBindings.keySet());
        if (sceneEditorContext != null) {
            RenderRebindHelper.rebindAfterAtlasChange(this, sceneEditorContext.sceneIdentity(), assetVisualResolver);
            importedRebindPending.remove(sceneEditorContext);
        }
    }

    private void reloadDerivedAssetMetadata(AssetMetaDatabase assetMetaDatabase) {
        if (studioTilesetProfiles == null) {
            studioTilesetProfiles = RuntimeTilesetProfiles.empty();
        }
        StudioTilesetProfileResolver.reloadRuntimeProfiles(
                studioTilesetProfiles,
                assetMetaDatabase
        );
        reloadAnimationRegistry(assetMetaDatabase);
        requestTiledFallbackValidation();
    }

    private void reloadAnimationRegistry(AssetMetaDatabase assetMetaDatabase) {
        if (animationRegistry == null) return;
        StudioAnimationAssets.reloadRegistry(animationRegistry, assetMetaDatabase);
    }

    public void requestTiledFallbackValidation() {
        if (tiledFallbackSystem != null) {
            tiledFallbackSystem.requestValidation();
        }
    }

    public void invalidateAssetVisualMetadata() {
        assetVisualResolver.invalidateMetadata();
        requestTiledFallbackValidation();
    }

    public void invalidateStandaloneAssetVisuals() {
        assetVisualResolver.invalidateStandalone();
        requestTiledFallbackValidation();
    }

    private void bindParticleControlChanges() {
        EventFlow.i().subscribe(EventFlow.ParticleControlRequested.class, this::onParticleControl);
    }

    private void onParticleControl(EventFlow.ParticleControlRequested evt) {
        if (getAttachedSceneContext() == null) return;
        int e = evt.entityId();
        if (!world().getEntityManager().isActive(e)) return;

        ComponentMapper<ParticleEmitterComponent> mEmitter =
                world().getMapper(ParticleEmitterComponent.class);
        ParticleEmitterComponent comp = mEmitter.getSafe(e, null);
        if (comp == null) return;

        switch (evt.particleControlType()) {
            case PLAY -> {
                comp.playRequested = true;
                comp.paused = false;
            }
            case PAUSE -> {
                comp.paused = true;
            }
            case RESTART -> {
                comp.restartRequested = true;
                comp.paused = false;
            }
        }
    }

    private FileHandle resolveEffectsRoot(ProjectConfig cfg) {
        if (cfg == null || cfg.projectFileName == null || cfg.projectFileName.isBlank()) {
            return null;
        }
        return StudioFs.requireStudioProjectDir(cfg).child(StudioFs.DIR_ORIG_EFFECTS);
    }

    private FileHandle resolveImagesRoot(ProjectConfig cfg) {
        if (cfg == null || cfg.projectFileName == null || cfg.projectFileName.isBlank()) {
            return null;
        }
        return StudioFs.requireStudioProjectDir(cfg).child(StudioFs.DIR_ORIG_IMAGES);
    }

    /** Called once between batches after Project Settings has committed the new preference. */
    public void applySceneFilter(AtlasFilter.Pair filter) {
        atlasStudioService.setSceneFilters(filter);
        if (gpuSnapshotManager != null) {
            gpuSnapshotManager.applySceneFilter(filter);
        }
        StandaloneTextureCache.applySceneFilter(filter);
        for (var entry : sceneBindings.entrySet()) {
            var lighting = entry.getKey().world().getSystem(games.pixscape.runtime.system.LightingGeometrySystem.class);
            if (lighting != null) {
                lighting.refreshAuthoringNormalFilter();
            }
            SceneBinding binding = entry.getValue();
            if (binding.studioParticleFallbackSystem != null) {
                binding.studioParticleFallbackSystem.applySceneFilter(filter);
            }
        }
    }

    public void invalidateStudioParticleFallbacks() {
        if (studioParticleFallbackSystem != null) {
            studioParticleFallbackSystem.invalidateAll();
        }
    }

    private void bindEditorModeChanged() {
        EventFlow.i().subscribe(EventFlow.EntityChanged.class, ev -> spatialInvariantBoundary.invalidate());

        EventFlow.i().subscribe(EventFlow.EditorModeChanged.class, ev -> {

            boolean tile = ev.mode() == EventFlow.EditorMode.TILE;

            gizmoSystem.setEntityGizmoEnabled(!tile);
            if (!tile) {
                cancelTiledGesture();
                spatialTileSelectionService().clear();
            }

            ProjectConfig cfg = ProjectConfig.getInstance();
            if (cfg == null) return;

            SceneMeta meta = cfg.getCurrentSceneMeta();
            if (meta == null) return;

            if (tile) {
                configureTileMode();
            } else {
                configureEntityMode();
            }
        });
    }

    private void bindTiledMutationContextChanges() {
        EventFlow.i().subscribe(EventFlow.TiledToolChanged.class, ev -> cancelTiledGesture());
        EventFlow.i().subscribe(EventFlow.CurrentLayerChanged.class, ev -> cancelTiledGesture());
        EventFlow.i().subscribe(EventFlow.TiledMapEditingTargetChanged.class, ev -> cancelTiledGesture());
    }

    private void cancelTiledGesture() {
        if (tiledMutationController != null) tiledMutationController.reset();
        if (rectActive) {
            rectActive = false;
            rectMapEntityId = -1;
            if (gizmoSystem != null) gizmoSystem.hideRectPreview();
        }
        if (tiledPreviewService != null) tiledPreviewService.clear();
    }

    private void configureTileMode() {
        int mapEntity = selectionService().getTiledMapEditingTargetEntityId();
        TiledLayerComponent tiled = world().getMapper(TiledLayerComponent.class).getSafe(mapEntity, null);

        if (tiled != null && tiled.data != null) {
            TiledLayerData map = tiled.data;
            gridActor.setTiledMode(tiled.projection, tiled.tileWidth, tiled.tileHeight);

            if (tiled.projection == TiledProjection.ORTHO) {
                float minX = map.originX;
                float minY = map.originY;
                float maxX = minX + map.mapWidth * map.tileWidth;
                float maxY = minY + map.mapHeight * map.tileHeight;

                gridActor.setMapBounds(minX, minY, maxX, maxY);
            } else {
                gridActor.clearBounds();
            }

            gridActor.bindTo(map);
            gizmoSystem.enableTiledOverlay(tiled.tileWidth, tiled.tileHeight);
        } else {
            configureEntityMode();
        }
    }

    private void configureEntityMode() {
        gridActor.setFreeMode();
        gridActor.clearBounds();
        gridActor.unbind();
        gizmoSystem.disableTiledOverlay();
    }

    public void setAtlasInputsChangedListener(EditorOps.AtlasInputsChangedListener listener) {
        this.atlasInputsChangedListener = listener;
        if (editorOps != null) {
            editorOps.setAtlasInputsChangedListener(listener);
        }
    }


    // ---------------------------------------------------------------------
    // DnD from AssetsPanel / SceneAtlasPanel
    // ---------------------------------------------------------------------

    private void updateDndDrop() {
        final boolean active = DragContext.get().active();
        if (!active && currentCursor == null) return;

        final int mx = Gdx.input.getX();
        final int my = Gdx.input.getY();

        DragPayload peek = DragContext.get().peek();
        if (peek == null) {
            clearCursorIfAny();
            return;
        }

        boolean acceptHere = switch (peek.type) {
            case "particle", "anim-sheet", "atlas-region", "image-file", "gameObject", "tile-asset",
                 "tiled-animation", "hud-screen" -> true;
            default -> false;
        };

        final boolean overCanvas = isDropOverWorldCanvas(mx, my);
        DropAllowedResult dropAllowed = (overCanvas && acceptHere)
                ? validateAssetDropOnCurrentLayer(peek)
                : DropAllowedResult.forbidden();

        // --- Ghost cursor ---
        if (active && acceptHere && (overCanvas || "hud-screen".equals(peek.type))) {
            setDndCursor(peek, !dropAllowed.allowed);
        } else if (!active || !overCanvas || !acceptHere) {
            clearCursorIfAny();
        }

        // --- Consume the drop only if accepted here ---
        DragPayload p = acceptHere ? DragContext.get().consumeIfReleasedInside(overCanvas) : null;
        if (p != null) {
            if (!isDropOverWorldCanvas(mx, my)) {
                return;
            }

            if (!validateAssetDropOnCurrentLayer(p).allowed) {
                cleanupDndPayload(p);
                return;
            }

            switch (p.type) {
                case "particle" -> handleEffectDrop(p, mx, my);
                case "anim-sheet" -> handleAnimSheetDrop(p, mx, my);
                case "atlas-region" -> handleImageDrop(p, mx, my);
                case "image-file" -> handleImageFileDrop(p, mx, my);
                case "gameObject" -> handleGameObjectDrop(p, mx, my);
                case "tile-asset" -> handleTiledAssetDrop(p, mx, my);
                case "tiled-animation" -> handleTiledAnimationDrop(p, mx, my);
                case "hud-screen" -> app.dropHudScreenOnScene(p, getAttachedSceneContext());
            }
            cleanupDndPayload(p);
        }
    }

    public void cancelDndReleaseIfOutsideCanvas() {
        if (!DragContext.get().releasePending()) {
            return;
        }

        final int mx = Gdx.input.getX();
        final int my = Gdx.input.getY();
        if (isDropOverWorldCanvas(mx, my)) {
            return;
        }

        DragPayload payload = DragContext.get().consumeReleased();
        cleanupDndPayload(payload);
    }

    private boolean isDropOverWorldCanvas(int screenX, int screenY) {
        if (!isInsideSceneViewport(screenX, screenY)) return false;
        if (app == null || app.getUiStage() == null) {
            return true;
        }

        tmpUiStageCoords.set(screenX, screenY);
        app.getUiStage().screenToStageCoordinates(tmpUiStageCoords);

        Actor uiHit = app.getUiStage().hit(tmpUiStageCoords.x, tmpUiStageCoords.y, true);
        return uiHit == null;
    }

    private boolean isInsideSceneViewport(int screenX, int screenY) {
        Viewport viewport = gridStage.getViewport();
        return isInsideSceneViewport(
                viewport, Gdx.graphics.getHeight(), screenX, screenY);
    }

    static boolean isInsideSceneViewport(Viewport viewport,
                                         int logicalWindowHeight,
                                         int screenX,
                                         int screenY) {
        int top = logicalWindowHeight - viewport.getScreenY() - viewport.getScreenHeight();
        return screenX >= viewport.getScreenX()
                && screenX < viewport.getScreenX() + viewport.getScreenWidth()
                && screenY >= top
                && screenY < top + viewport.getScreenHeight();
    }

    private DropAllowedResult validateAssetDropOnCurrentLayer(DragPayload p) {
        if (p == null || p.type == null) return DropAllowedResult.forbidden();
        SceneEditorContext context = getAttachedSceneContext();
        if (context == null) return DropAllowedResult.forbidden();
        if ("hud-screen".equals(p.type)) {
            return app.canDropHudScreenOnScene(p, context)
                    ? DropAllowedResult.allowed() : DropAllowedResult.forbidden();
        }

        int activeLayerId = selectionService().getActivelayerId();
        if (activeLayerId < 0) return DropAllowedResult.forbidden();

        if (!isAssetPayloadAllowedForEditingContext(
                layerService().isLayerEntity(activeLayerId),
                selectionService().isTiledMapEditingTargetActive(), p.type)) {
            return DropAllowedResult.forbidden();
        }
        if (!"gameObject".equals(p.type)) return DropAllowedResult.allowed();

        LayerComponent targetLayer = world().getMapper(LayerComponent.class)
                .getSafe(activeLayerId, null);
        if (targetLayer == null) return DropAllowedResult.forbidden();
        GameObjectAsset asset = loadGameObjectAssetForDropValidation(p);
        if (asset == null) {
            return DropAllowedResult.forbidden();
        }
        return DropAllowedResult.allowed();
    }

    private GameObjectAsset loadGameObjectAssetForDropValidation(DragPayload payload) {
        if (gameObjectAssetService == null || payload.path == null || payload.path.trim().isEmpty()) {
            return null;
        }
        FileHandle file = Gdx.files.absolute(payload.path);
        if (!file.exists()) return null;
        try {
            return gameObjectAssetService.loadGameObjectAsset(file);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Layer capability and explicit Map editing target are independent axes.
     */
    static boolean isAssetPayloadAllowedForEditingContext(
            boolean layerTarget, boolean tiledMapTargetActive, String payloadType) {
        boolean tilePayload = "tile-asset".equals(payloadType)
                || "tiled-animation".equals(payloadType);
        if (tilePayload) return tiledMapTargetActive;
        return layerTarget;
    }



    private void cleanupDndPayload(DragPayload p) {
        if (p != null && p.ghostPixmap != null) {
            p.ghostPixmap.dispose();
            p.ghostPixmap = null;
        }

        if (currentCursor != null) {
            currentCursor.dispose();
            currentCursor = null;
        }
        currentCursorForbidden = false;

        Gdx.graphics.setSystemCursor(Cursor.SystemCursor.Arrow);
    }

    private void setDndCursor(DragPayload payload, boolean forbidden) {
        if (currentCursor != null && currentCursorForbidden == forbidden) {
            return;
        }

        clearCursorIfAny();

        currentCursor = forbidden
                ? DragCursors.makeForbiddenCursor()
                : DragCursors.makeGhostCursor(payload.ghostPixmap, 6, 6);

        currentCursorForbidden = forbidden;

        if (currentCursor != null) {
            Gdx.graphics.setCursor(currentCursor);
        }
    }

    private void ensureGhostCursorFromPayload() {
        if (currentCursor != null) currentCursor.dispose();
        var p = DragContext.get().peek();
        if (p != null && p.ghostPixmap != null) {
            currentCursor = DragCursors.makeGhostCursor(p.ghostPixmap, 6, 6);
            currentCursorForbidden = false;
            if (currentCursor != null) Gdx.graphics.setCursor(currentCursor);
        }
    }

    private void clearCursorIfAny() {
        boolean hadCursor = currentCursor != null;
        if (currentCursor != null) {
            currentCursor.dispose();
            currentCursor = null;
        }
        currentCursorForbidden = false;
        if (hadCursor) {
            Gdx.graphics.setSystemCursor(Cursor.SystemCursor.Arrow);
        }
    }

    private static final class DropAllowedResult {
        private final boolean allowed;

        private DropAllowedResult(boolean allowed) {
            this.allowed = allowed;
        }

        private static DropAllowedResult allowed() {
            return new DropAllowedResult(true);
        }

        private static DropAllowedResult forbidden() {
            return new DropAllowedResult(false);
        }
    }

    private void handleShortcuts() {
        app.getUiStage().addCaptureListener(new InputListener() {
            @Override
            public boolean keyDown(InputEvent event, int keycode) {
                if (app.getSceneService() != null && app.getSceneService().isOpeningProject()) {
                    event.stop();
                    return true;
                }

                // Detect whether the user is editing text (custom widgets included)
                Actor focus = event.getStage() != null ? event.getStage().getKeyboardFocus()
                        : app.getUiStage().getKeyboardFocus();
                boolean typing = isTextEditingFocus(focus);
                boolean ctrl = inputState.isCtrl();

                if (ctrl && keycode == Input.Keys.S && !inputState.isAlt()) {
                    if (typing || ProjectConfig.getInstance() == null) {
                        return false;
                    }
                    for (Actor actor : app.getUiStage().getActors()) {
                        if (actor instanceof com.badlogic.gdx.scenes.scene2d.ui.Window window
                            && window.isModal() && window.isVisible()) {
                            return false;
                        }
                    }
                    java.util.function.Consumer<Throwable> error = failure -> Dialogs.showOKDialog(
                        app.getUiStage(), "Save failed", PreviewLaunchSupport.userMessageFor(failure));
                    if (inputState.isShift()) {
                        app.saveAllWithProgress(null, error);
                    } else if (app.getEditorDocumentManager().activeDocument() != null) {
                        app.saveActiveDocumentWithProgress(null, error);
                    } else {
                        return false;
                    }
                    event.stop();
                    return true;
                }

                // The HUD test Stage owns the remaining keyboard shortcuts.
                // Studio dialogs/fields still have priority because uiStage dispatches them first.
                if (app.hudTestModeActive()) return false;

                if (actorShadowRectangleEditor.isDragging() && keycode == Input.Keys.ESCAPE) {
                    actorShadowRectangleEditor.cancel();
                    event.stop();
                    return true;
                }
                if (actorShadowRectangleEditor.isDragging() && ctrl
                        && (keycode == Input.Keys.Z || keycode == Input.Keys.W || keycode == Input.Keys.Y))
                    actorShadowRectangleEditor.cancel();

                if (HudDeleteKeyGate.isDeleteKey(keycode)) {
                    var animation = app.inspectedTileAnimationProperties();
                    if (animation != null && animation.ownsSequenceFocus(focus)) {
                        // Let the sequence handle its own Delete, even when no frames are selected.
                        return false;
                    }
                }
                if (hudDeleteKeyGate.keyDown(keycode,
                        () -> !typing && !ctrl && app.deleteFocusedHudNode(focus))) {
                    event.stop();
                    return true;
                }

                if (ctrl && (keycode == Input.Keys.Z || keycode == Input.Keys.W || keycode == Input.Keys.Y)) {
                    if (typing || app.historyShortcutBlocked()) {
                        return false;
                    }
                    if (keycode == Input.Keys.Y) {
                        app.redoActiveDocument();
                    } else {
                        app.undoActiveDocument();
                    }
                    return true;
                }

                if (!worldInputAllowed()) {
                    // A HUD Delete that was not handled above belongs to the focused widget/dialog.
                    if (HudDeleteKeyGate.isDeleteKey(keycode)) return false;
                    return !typing;
                }

                if (!typing && keycode == Input.Keys.ESCAPE && (rectActive || tiledMutationController.isActive())) {
                    cancelTiledGesture();
                    gizmoSystem.refreshOverlayMouse();
                    return true;
                }

                if (ctrl) {
                    if (!typing && keycode == Input.Keys.C) {
                        clipboardService.copySelection();
                        return true;
                    }

                    if (!typing && keycode == Input.Keys.X) {
                        clipboardService.cutSelection();
                        return true;
                    }

                    if (!typing && keycode == Input.Keys.V) {
                        clipboardService.paste();
                        return true;
                    }
                }

                if (!typing && !ctrl && KeyboardNudgeService.isArrowKey(keycode)) {
                    return keyboardNudgeService != null && keyboardNudgeService.keyDown(keycode);
                }

                // --- Delete : only when not editing a text field ---
                if (!typing && spatialBlockSelectionService().cornerProfile().active()
                        && (keycode == Input.Keys.FORWARD_DEL || keycode == Input.Keys.BACKSPACE)) return true;
                if (!typing) {
                    if (keycode == Input.Keys.FORWARD_DEL || keycode == Input.Keys.BACKSPACE) {

                        // 1) priority to selected spatial block
                        if (spatialBlockSelectionService().hasSelectedBlock()) {
                            editorOps.deleteSelectedSpatialBlock();
                            return true;
                        }

                        // 2) priority to selected shape
                        int focusedBodyEid = physicsSelectionService().getFocusedBodyEid();
                        int selectedFixtureId = physicsSelectionService().getSelectedPhysicsShapeId();
                        if (focusedBodyEid >= 0 && selectedFixtureId > 0) {
                            editorOps.deleteFixture(focusedBodyEid, selectedFixtureId);
                            return true;
                        }

                        // 3) priority to selected joint
                        int selectedJointEid = physicsSelectionService().getSelectedJointEid();
                        if (selectedJointEid >= 0) {
                            editorOps.deleteJoint(selectedJointEid);
                            return true;
                        }

                        // 4) an explicit active map is deleted as a map, never as its Layer.
                        int activeMapEid = selectionService().getTiledMapEditingTargetEntityId();
                        if (activeMapEid >= 0) {
                            editorOps.deleteTiledMap(activeMapEid);
                            return true;
                        }

                        // 5) otherwise entity deletion
                        IntArray sel = selectionService().getSelectionSnapshot();
                        if (sel.size > 0) {
                            editorOps.deleteEntities(sel);
                            selectionService().clearSelection();
                            return true;
                        }
                    }
                }

                return false;
            }

            @Override
            public boolean keyUp(InputEvent event, int keycode) {
                hudDeleteKeyGate.keyUp(keycode);
                if (!worldInputAllowed()) return !HudDeleteKeyGate.isDeleteKey(keycode);
                if (!KeyboardNudgeService.isArrowKey(keycode)) {
                    return false;
                }

                Actor focus = event.getStage() != null ? event.getStage().getKeyboardFocus()
                        : app.getUiStage().getKeyboardFocus();
                if ((keyboardNudgeService == null || !keyboardNudgeService.isActive()) && isTextEditingFocus(focus)) {
                    return false;
                }

                return keyboardNudgeService != null && keyboardNudgeService.keyUp(keycode);
            }
        });
    }

    static boolean isTextEditingFocus(Actor focus) {
        if (focus == null) return false;

        for (Actor a = focus; a != null; a = a.getParent()) {
            if (a instanceof TextInputWidget) return true;
            if (a instanceof TextField) return true;
            if (a instanceof VisTextField) return true;
        }
        return false;
    }

    private void addGridStageInputListener() {

        gridStage.addListener(new InputListener() {

            @Override
            public void enter(InputEvent event, float x, float y, int pointer, Actor fromActor) {
                if (!worldInputAllowed()) return;
                pointerInside = true;
                if (DragContext.get().active())
                    ensureGhostCursorFromPayload();
            }

            @Override
            public void exit(InputEvent event, float x, float y, int pointer, Actor toActor) {
                pointerInside = false;
                if (!DragContext.get().active())
                    clearCursorIfAny();
            }

            @Override
            public boolean touchDown(InputEvent event,
                                     float x,
                                     float y,
                                     int pointer,
                                     int button) {

                if (!worldInputAllowed()) return false;

                int rawX = Gdx.input.getX(pointer);
                int rawY = Gdx.input.getY(pointer);
                if (button == Input.Buttons.LEFT) {
                    app.resumeCanvasEditing();
                    inputState.touchDown(rawX, rawY, pointer, button);
                    PickingSystem picking = world().getSystem(PickingSystem.class);
                    // This stage shares the render camera. Use the queued event's world point:
                    // Gdx.input may already expose the final motion in this input batch.
                    if (pointer == 0 && picking != null
                            && (picking.tiledPointerDown(event.getStageX(), event.getStageY())
                            || picking.cornerProfilePointerDown(event.getStageX(), event.getStageY()))) {
                        return true;
                    }
                }

                if (button == Input.Buttons.MIDDLE) {
                    panning = true;
                    panPointer = pointer;
                    previousPanScreen.set(rawX, rawY);
                    return true;
                }

                boolean isTileMode = selectionService().isTiledMapEditingTargetActive();

                if (!isTileMode || button != Input.Buttons.LEFT) {
                    return button == Input.Buttons.LEFT;
                }

                if (!isTiledToolInputEnabled()) {
                    return true;
                }

                if (handleTiledOutsideMapClick()) {
                    return true;
                }

                if (handleRectDown()) {
                    return true;
                }

                if (handleBrushDown()) {
                    return true;
                }

                int mapEntityId = selectionService().getTiledMapEditingTargetEntityId();
                if (mapEntityId == -1) {
                    return true;
                }

                if (tiledToolService.is(TiledToolService.Mode.FILL)) {
                    performFill(mapEntityId);
                    return true;
                }

                return true;
            }

            @Override
            public void touchDragged(InputEvent event,
                                     float x,
                                     float y,
                                     int pointer) {

                if (!worldInputAllowed()) return;

                int rawX = Gdx.input.getX(pointer);
                int rawY = Gdx.input.getY(pointer);
                inputState.touchDragged(rawX, rawY, pointer);

                if (panning && pointer == panPointer) {
                    currentPanScreen.set(rawX, rawY);
                    panCameraBetweenScreenPoints(
                            gridStage.getViewport(),
                            camera,
                            previousPanScreen,
                            currentPanScreen,
                            previousPanWorld,
                            currentPanWorld);
                    previousPanScreen.set(currentPanScreen);
                    syncView();
                    return;
                }

                PickingSystem picking = world().getSystem(PickingSystem.class);
                if (picking != null && picking.isTiledTranslationCaptured()) {
                    return;
                }
                handleBrushDrag();
                handleRectDrag();
            }

            @Override
            public void touchUp(InputEvent event,
                                float x,
                                float y,
                                int pointer,
                                int button) {

                if (event.isTouchFocusCancel()) {
                    cancelTiledGesture();
                    PickingSystem picking = sceneEditorContext != null && sceneEditorContext.isInitialized()
                            ? world().getSystem(PickingSystem.class) : null;
                    if (picking != null) {
                        picking.cancelLightValueGesture();
                        picking.cancelTiledTranslationGesture();
                        picking.cancelFixtureResize();
                        picking.clearHoverState();
                        if (picking.getTiledObjectEditor() != null) {
                            picking.getTiledObjectEditor().cancel();
                        }
                    }
                    spatialBlockSelectionService().cornerProfile().cancelGesture();
                    inputState.clearAll();
                    return;
                }

                if (!worldInputAllowed()) return;

                int rawX = Gdx.input.getX(pointer);
                int rawY = Gdx.input.getY(pointer);
                if (button == Input.Buttons.LEFT) {
                    inputState.touchUp(rawX, rawY, pointer, button);
                }
                if (button == Input.Buttons.MIDDLE && pointer == panPointer) {
                    panning = false;
                    panPointer = -1;
                }

                if (tiledMutationController.isActive()) {
                    int mapEntityId = selectionService().getTiledMapEditingTargetEntityId();
                    if (isTiledToolInputEnabled()
                            && tiledMutationController.activeMapEntityId() == mapEntityId) {
                        consumeTiledMutationResult(tiledMutationController.commitStroke());
                    } else {
                        tiledMutationController.cancel();
                    }
                }
                if (isTiledToolInputEnabled() && tiledToolService.is(TiledToolService.Mode.ERASE)) {
                    gizmoSystem.refreshOverlayMouse();
                    enableTiledOverlayForSelectedMap();
                }

                handleRectUp();
            }

            @Override
            public boolean mouseMoved(InputEvent event, float x, float y) {
                if (!worldInputAllowed()) return false;
                inputState.mouseMoved(Gdx.input.getX(), Gdx.input.getY());
                return false;
            }

            @Override
            public boolean scrolled(InputEvent event,
                                    float x,
                                    float y,
                                    float amountX,
                                    float amountY) {

                if (!worldInputAllowed()) return true;
                int screenX = Gdx.input.getX();
                int screenY = Gdx.input.getY();
                if (!scrollSceneViewport(
                        gridStage.getViewport(),
                        camera,
                        Gdx.graphics.getHeight(),
                        screenX,
                        screenY,
                        amountY,
                        tmpBeforeScroll,
                        tmpAfterScroll)) return false;
                syncView();

                return true;
            }
        });
    }

    static boolean scrollSceneViewport(Viewport viewport,
                                       OrthographicCamera camera,
                                       int logicalWindowHeight,
                                       int screenX,
                                       int screenY,
                                       float amountY,
                                       Vector2 beforeScroll,
                                       Vector2 afterScroll) {
        if (!isInsideSceneViewport(
                viewport, logicalWindowHeight, screenX, screenY)) return false;

        beforeScroll.set(screenX, screenY);
        viewport.unproject(beforeScroll);
        float factor = amountY > 0f ? 1.1f : 0.9f;
        camera.zoom = Math.max(CanvasView.MIN_ZOOM,
                Math.min(CanvasView.MAX_ZOOM, camera.zoom * factor));
        camera.update();
        afterScroll.set(screenX, screenY);
        viewport.unproject(afterScroll);
        beforeScroll.sub(afterScroll);
        camera.position.add(beforeScroll.x, beforeScroll.y, 0f);
        camera.update();
        return true;
    }

    static void panCameraBetweenScreenPoints(Viewport viewport,
                                             OrthographicCamera camera,
                                             Vector2 previousScreen,
                                             Vector2 currentScreen,
                                             Vector2 previousWorld,
                                             Vector2 currentWorld) {
        previousWorld.set(previousScreen);
        currentWorld.set(currentScreen);
        viewport.unproject(previousWorld);
        viewport.unproject(currentWorld);
        CameraPan.translateBetweenWorldPoints(camera, previousWorld, currentWorld);
        camera.update();
    }

    private boolean handleTiledOutsideMapClick() {
        int mapEntityId = selectionService().getTiledMapEditingTargetEntityId();
        TiledLayerComponent tiled = world().getMapper(TiledLayerComponent.class).getSafe(mapEntityId, null);
        if (tiled == null || tiled.data == null) return false;

        computeTileUnderMouse(tiled, tmpWorldPos);
        if (tiledMapContainsWorldPoint(tiled.data, tmpWorldPos.x, tmpWorldPos.y)) return false;

        spatialTileSelectionService().clear();
        selectionService().clearSelection();
        tiledPreviewService.clear();
        return true;
    }

    static boolean tiledMapContainsWorldPoint(TiledLayerData map, float worldX, float worldY) {
        if (map == null) return false;
        int gx = map.worldToTileX(worldX, worldY);
        int gy = map.worldToTileY(worldX, worldY);
        return map.isInside(gx, gy);
    }

    private boolean handleBrushDown() {
        if (!isTiledToolInputEnabled()) {
            return false;
        }
        if (!tiledToolService.is(TiledToolService.Mode.BRUSH)
                && !tiledToolService.is(TiledToolService.Mode.ERASE)) {
            return false;
        }

        int mapEntityId = selectionService().getTiledMapEditingTargetEntityId();
        if (mapEntityId == -1) {
            return false;
        }

        tiledMutationController.beginStroke(mapEntityId);

        applyBrushAtMouse(mapEntityId);

        if (tiledToolService.is(TiledToolService.Mode.ERASE)) {
            gizmoSystem.disableTiledOverlay();
        }

        return true;
    }

    private void handleBrushDrag() {
        if (!tiledMutationController.isActive()) {
            return;
        }
        if (!isTiledToolInputEnabled()) {
            return;
        }
        if (!tiledToolService.is(TiledToolService.Mode.BRUSH)
                && !tiledToolService.is(TiledToolService.Mode.ERASE)) {
            return;
        }

        int mapEntityId = selectionService().getTiledMapEditingTargetEntityId();
        applyBrushAtMouse(mapEntityId);
    }

    private boolean handleRectDown() {
        if (!isTiledToolInputEnabled()) {
            return false;
        }
        if (!tiledToolService.is(TiledToolService.Mode.RECT)) {
            return false;
        }

        int mapEntityId = selectionService().getTiledMapEditingTargetEntityId();
        if (mapEntityId == -1) {
            return false;
        }

        TiledLayerComponent tiled = world().getMapper(TiledLayerComponent.class).getSafe(mapEntityId, null);

        if (tiled == null || tiled.data == null) {
            return false;
        }

        computeTileUnderMouse(tiled, tmpWorldPos);

        rectStartGX = tiled.data.worldToTileX(tmpWorldPos.x, tmpWorldPos.y);
        rectStartGY = tiled.data.worldToTileY(tmpWorldPos.x, tmpWorldPos.y);

        rectMapEntityId = mapEntityId;
        rectActive = true;
        return true;
    }

    private void handleRectDrag() {
        if (!rectActive) {
            return;
        }
        if (selectionService().getTiledMapEditingTargetEntityId() != rectMapEntityId) {
            cancelTiledGesture();
            return;
        }
        if (!isTiledToolInputEnabled()) {
            return;
        }

        TiledLayerComponent tiled =
                world().getMapper(TiledLayerComponent.class)
                        .getSafe(selectionService().getTiledMapEditingTargetEntityId(), null);

        if (tiled == null || tiled.data == null) {
            return;
        }

        computeTileUnderMouse(tiled, tmpWorldPos);

        int gx = tiled.data.worldToTileX(tmpWorldPos.x, tmpWorldPos.y);
        int gy = tiled.data.worldToTileY(tmpWorldPos.x, tmpWorldPos.y);

        int minGX = Math.min(rectStartGX, gx);
        int maxGX = Math.max(rectStartGX, gx);
        int minGY = Math.min(rectStartGY, gy);
        int maxGY = Math.max(rectStartGY, gy);

        if (tiled.data.projection == TiledProjection.ISO) {
            gizmoSystem.showTiledRectPreview(tiled.data, minGX, minGY, maxGX, maxGY);
        } else {
            float worldX0 = tiled.data.tileToWorldX(minGX, minGY);
            float worldY0 = tiled.data.tileToWorldY(minGX, minGY);

            float worldX1 = tiled.data.tileToWorldX(maxGX, maxGY) + tiled.data.tileWidth;
            float worldY1 = tiled.data.tileToWorldY(maxGX, maxGY) + tiled.data.tileHeight;

            gizmoSystem.showRectPreview(worldX0, worldY0, worldX1, worldY1);
        }
    }

    private void handleRectUp() {
        if (!rectActive) {
            return;
        }

        int startedMapEntityId = rectMapEntityId;
        rectActive = false;
        rectMapEntityId = -1;
        gizmoSystem.hideRectPreview();

        int mapEntityId = selectionService().getTiledMapEditingTargetEntityId();
        if (mapEntityId == -1 || mapEntityId != startedMapEntityId) {
            return;
        }

        TiledLayerComponent tiled =
                world().getMapper(TiledLayerComponent.class)
                        .getSafe(mapEntityId, null);

        if (tiled == null || tiled.data == null) {
            return;
        }

        computeTileUnderMouse(tiled, tmpWorldPos);

        int endGX = tiled.data.worldToTileX(tmpWorldPos.x, tmpWorldPos.y);
        int endGY = tiled.data.worldToTileY(tmpWorldPos.x, tmpWorldPos.y);

        int minX = Math.min(rectStartGX, endGX);
        int maxX = Math.max(rectStartGX, endGX);
        int minY = Math.min(rectStartGY, endGY);
        int maxY = Math.max(rectStartGY, endGY);

        int assetId;
        byte flags;

        if (tiledToolService.is(TiledToolService.Mode.ERASE)) {
            enableTiledOverlayForSelectedMap();
            assetId = 0;
            flags = TileTransformFlags.NONE;
        } else {
            if (!tiledPaintService.hasActiveTile()) {
                return;
            }
            assetId = tiledPaintService.getActiveTileAssetId();
            flags = tiledToolService.getActiveTransformFlags();
        }

        consumeTiledMutationResult(tiledMutationController.commitRectangle(
                mapEntityId, tiled, minX, minY, maxX, maxY, assetId, flags));
    }

    private void applyBrushAtMouse(int mapEntityId) {

        if (mapEntityId == -1)
            return;
        if (tiledMutationController.activeMapEntityId() != mapEntityId) {
            tiledMutationController.cancel();
            return;
        }

        TiledLayerComponent tiled =
                world().getMapper(TiledLayerComponent.class)
                        .getSafe(mapEntityId, null);

        if (tiled == null || tiled.data == null)
            return;

        coordSpaces.screenToWorldLogical(
                Gdx.input.getX(),
                Gdx.input.getY(),
                selectionService().getActiveLayerIndex(),
                layerService(),
                tmpWorldPos
        );

        int gx = tiled.data.worldToTileX(tmpWorldPos.x, tmpWorldPos.y);
        int gy = tiled.data.worldToTileY(tmpWorldPos.x, tmpWorldPos.y);

        if (!tiled.data.isInside(gx, gy))
            return;

        int assetId;
        byte flags;

        if (tiledToolService.is(TiledToolService.Mode.ERASE)) {
            assetId = 0;
            flags = TileTransformFlags.NONE;
        } else {
            if (!tiledPaintService.hasActiveTile())
                return;
            assetId = tiledPaintService.getActiveTileAssetId();
            flags = tiledToolService.getActiveTransformFlags();
        }

        tiledMutationController.updateStroke(tiled, gx, gy, assetId, flags);
    }

    private void performFill(int mapEntityId) {

        TiledLayerComponent tiled =
                world().getMapper(TiledLayerComponent.class)
                        .getSafe(mapEntityId, null);

        if (tiled == null || tiled.data == null)
            return;

        computeTileUnderMouse(tiled, tmpWorldPos);

        int startGX = tiled.data.worldToTileX(tmpWorldPos.x, tmpWorldPos.y);
        int startGY = tiled.data.worldToTileY(tmpWorldPos.x, tmpWorldPos.y);

        if (!tiled.data.isInside(startGX, startGY))
            return;

        int replacementId;
        byte replacementFlags;

        if (tiledToolService.is(TiledToolService.Mode.ERASE)) {
            replacementId = 0;
            replacementFlags = TileTransformFlags.NONE;
        } else {
            if (!tiledPaintService.hasActiveTile()) return;
            replacementId = tiledPaintService.getActiveTileAssetId();
            replacementFlags = tiledToolService.getActiveTransformFlags();
        }

        consumeTiledMutationResult(tiledMutationController.commitFill(
                mapEntityId, tiled, startGX, startGY, replacementId, replacementFlags));
    }

    private void consumeTiledMutationResult(TiledMutationController.Result result) {
        if (result.status() == TiledMutationController.Status.REJECTED) {
            showTiledSpatialRejection(result.mapEntityId(), result.rejection());
        }
    }

    void showTiledSpatialRejection(int mapEntityId, TiledSpatialMutationRejection rejection) {
        if (rejection == null) return;
        VisDialog dialog = new StudioDialog("Spatial authoring conflict") {
            @Override
            protected void result(Object object) {
                if (Boolean.TRUE.equals(object) && rejection.firstBlockId() > 0) {
                    spatialBlockSelectionService().selectBlock(mapEntityId, rejection.firstBlockId());
                }
            }
        };
        dialog.setModal(true);
        dialog.setMovable(false);
        dialog.text(rejection.userMessage());
        if (rejection.firstBlockId() > 0) dialog.button("Select affected wall", true);
        dialog.button("Cancel", false);
        dialog.show(app.getUiStage());
    }

    private void computeTileUnderMouse(TiledLayerComponent tiled, Vector2 out) {

        coordSpaces.screenToWorldLogical(
                Gdx.input.getX(),
                Gdx.input.getY(),
                selectionService().getActiveLayerIndex(),
                layerService(),
                out
        );
    }

    private final class PhysicsBinding implements ScenePhysicsSettingsService.Binding {
        private final SceneEditorContext owner;

        PhysicsBinding(SceneEditorContext owner) {
            this.owner = owner;
        }

        @Override
        public boolean ready() {
            return sceneEditorContext == owner && owner.isActive() && owner.sceneIdentity() != null
                    && owner.documentType() == EditorDocumentType.SCENE && app.automationReady(owner)
                    && !isPanning() && !owner.spatialTileSelectionService().isDragging()
                    && box2dSyncSystem != null && !box2dSyncSystem.isStepEnabled()
                    && (box2dWorldService == null || !box2dWorldService.isDisposed()
                    && box2dWorldService.world != null && !box2dWorldService.world.isLocked());
        }

        @Override
        public boolean representable(float ppm) {
            float width = camera.viewportWidth / ppm;
            float height = camera.viewportHeight / ppm;
            float area = width * height;
            return Float.isFinite(camera.position.x / ppm) && Float.isFinite(camera.position.y / ppm)
                    && width > 0 && height > 0 && Float.isFinite(area) && Float.isFinite(1f / area);
        }

        @Override
        public Object nativeWorld() {
            return box2dWorldService;
        }

        @Override
        public boolean empty() {
            return box2dWorldService == null || box2dWorldService.world.getBodyCount() == 0
                    && box2dWorldService.world.getJointCount() == 0 && box2dWorldService.world.getContactCount() == 0;
        }

        @Override
        public boolean matches(ScenePhysicsSettingsService.Settings value) {
            if (value.enabled() != physicsEnabled || physicsEnabled != lastPhysicsEnabled
                    || physicsEnabled != physicsService.isAvailable() || physicsEnabled != box2dSyncSystem.isEnabled()
                    || box2dSyncSystem.getBox2d() != box2dWorldService) {
                return false;
            }
            if (!physicsEnabled) {
                return box2dWorldService == null;
            }
            if (box2dWorldService == null || box2dWorldService.ppm != value.ppm()
                    || value.sleep() != box2dWorldService.isDoSleep()) {
                return false;
            }
            var gravity = box2dWorldService.world.getGravity();
            return gravity.x == value.x() && gravity.y == value.y() && lastPpm == value.ppm()
                    && lastGx == value.x() && lastGy == value.y() && lastDoSleep == value.sleep()
                    && box2dCamera.viewportWidth == camera.viewportWidth / value.ppm()
                    && box2dCamera.viewportHeight == camera.viewportHeight / value.ppm();
        }

        @Override
        public void synchronize() {
            var meta = owner.sceneMeta();
            if (meta.physicsEnabled) {
                ensureBox2dFromMeta(meta);
                physicsEnabled = true;
            } else {
                disableBox2dRuntimeSync();
                physicsEnabled = false;
            }
        }

        @Override
        public void changed(ScenePhysicsSettingsService.Settings before, ScenePhysicsSettingsService.Settings after) {
            var events = EventFlow.i();
            int tag = EventFlow.tag(owner);
            if (before.enabled() != after.enabled()) {
                events.publish(new EventFlow.ScenePhysicsEnabledChanged(after.enabled(), tag));
            }
            if (before.ppm() != after.ppm()) {
                events.publish(new EventFlow.ScenePhysicsPixelsPerMeterChanged(after.ppm(), tag));
            }
            if (before.x() != after.x() || before.y() != after.y()) {
                events.publish(new EventFlow.SceneGravityChanged(after.x(), after.y(), tag));
            }
        }
    }

    private void bindPhysicsDebugEvents() {

        EventFlow.i().subscribe(EventFlow.ScenePhysicsEnabledChanged.class, ev -> {
            if (sceneEditorContext == null || sceneEditorContext.sceneIdentity() == null) return;
            // Queued events may outlive an attachment or be superseded by Undo.
            physicsEnabled = sceneEditorContext.sceneMeta().physicsEnabled;

            if (!physicsEnabled) {
                disableBox2dRuntimeSync();
                return;
            }
            SceneMeta meta = sceneEditorContext != null ? sceneEditorContext.sceneMeta() : null;
            ensureBox2dFromMeta(meta);
        });

        EventFlow.i().subscribe(EventFlow.ScenePhysicsPixelsPerMeterChanged.class, ev -> {
            if (sceneEditorContext == null || sceneEditorContext.sceneIdentity() == null) return;
            SceneMeta meta = sceneEditorContext != null ? sceneEditorContext.sceneMeta() : null;
            if (physicsEnabled) {
                ensureBox2dFromMeta(meta);
            }
        });

        EventFlow.i().subscribe(EventFlow.CurrentSceneMeta.class, ev -> {
            if (sceneEditorContext == null || sceneEditorContext.sceneIdentity() == null) return;
            SceneMeta meta = sceneEditorContext != null ? sceneEditorContext.sceneMeta() : null;

            physicsEnabled = meta != null && meta.physicsEnabled;

            if (physicsEnabled) {
                ensureBox2dFromMeta(meta);
            } else {
                disableBox2dRuntimeSync();
            }
        });
    }

    private void disableBox2dRuntimeSync() {
        if (box2dWorldService != null && box2dWorldService.world != null
                && (box2dWorldService.world.getBodyCount() != 0 || box2dWorldService.world.getJointCount() != 0
                || box2dWorldService.world.isLocked())) {
            throw new IllegalStateException("Cannot detach a locked or populated Box2D world.");
        }
        if (box2dSyncSystem != null) {
            box2dSyncSystem.setEnabled(false);
            box2dSyncSystem.setStepEnabled(false);
            box2dSyncSystem.setBox2d(null);
        }
        if (physicsService != null) {
            physicsService.setBox2d(null);
        }
        if (box2dWorldService != null) {
            box2dWorldService.dispose();
            box2dWorldService = null;
        }
        lastPhysicsEnabled = false;
        lastPpm = lastGx = lastGy = Float.NaN;
        lastDoSleep = true;
    }

    public void disposeBox2dAfterPhysicsPurge() {
        disableBox2dRuntimeSync();
    }

    private void ensureBox2dFromMeta(SceneMeta meta) {
        if (meta == null || !meta.physicsEnabled) {
            return;
        }

        // --- scene settings ---
        final float ppm = meta.pixelsPerMeter;
        final float gx = meta.gravityX;
        final float gy = meta.gravityY;
        final boolean doSleep = meta.doSleep;

        final boolean firstInit = (box2dWorldService == null);

        final boolean ppmChanged = firstInit || ppm != lastPpm;
        final boolean gravChanged = firstInit || gx != lastGx || gy != lastGy;
        final boolean sleepChanged = firstInit || doSleep != lastDoSleep;

        // -------------------------------------------------
        // 1) Lazy init Box2D world
        // -------------------------------------------------
        if (firstInit) {
            box2dWorldService = new Box2dWorldService(
                    ppm,
                    new Vector2(gx, gy),
                    doSleep
            );
            applyPixelsPerMeter(
                    box2dWorldService, ppm);
            box2DcameraUpdate();
        }
        // -------------------------------------------------
        // 2) Update params if changed
        // -------------------------------------------------
        else {
            if (ppmChanged || box2dWorldService.ppm != ppm) {
                PhysicsService.rebuildPreparedBodyCaches(world(), ppm);
            }

            if (gravChanged || box2dWorldService.world.getGravity().x != gx
                    || box2dWorldService.world.getGravity().y != gy) {
                box2dWorldService.setGravity(gx, gy);
            }

            if (sleepChanged) {
                box2dWorldService.setDoSleep(doSleep);
            }

            if (ppmChanged || box2dWorldService.ppm != ppm) {
                applyPixelsPerMeter(
                        box2dWorldService, ppm);
                box2DcameraUpdate();
            }
        }

        if (physicsService != null) {
            physicsService.setBox2d(box2dWorldService);
        }

        if (box2dSyncSystem != null) {
            if (box2dSyncSystem.getBox2d() != box2dWorldService) {
                box2dSyncSystem.setBox2d(box2dWorldService);
            }
            box2dSyncSystem.setSceneMeta(meta);
            box2dSyncSystem.setEnabled(true);
            box2dSyncSystem.setStepEnabled(false);
        }

        // -------------------------------------------------
        // 3) Cache update
        // -------------------------------------------------
        lastPhysicsEnabled = true;
        lastPpm = ppm;
        lastGx = gx;
        lastGy = gy;
        lastDoSleep = doSleep;
    }

    static void applyPixelsPerMeter(
            Box2dWorldService box2d,
            float pixelsPerMeter) {
        if (box2d == null) {
            throw new IllegalStateException(
                    "Box2D service is required to apply pixelsPerMeter.");
        }
        box2d.setPpm(pixelsPerMeter);
    }

    private void box2DcameraUpdate() {
        if (box2dWorldService == null) return;

        float ppm = box2dWorldService.ppm;

        box2dCamera.position.set(
                camera.position.x / ppm,
                camera.position.y / ppm,
                0f
        );

        box2dCamera.zoom = camera.zoom;
        box2dCamera.viewportWidth = camera.viewportWidth / ppm;
        box2dCamera.viewportHeight = camera.viewportHeight / ppm;
        box2dCamera.update();
    }

    public void centerCamera() {
        focusCameraAt(0f, 0f);
    }

    /**
     * Focuses the active canvas without changing any authored entity transform.
     */
    public void focusCameraAt(float worldX, float worldY) {
        applyView(worldX, worldY, camera.zoom);
    }

    private void applyView(float x, float y, float zoom) {
        camera.position.set(x, y, 0);
        camera.zoom = zoom;
        camera.update();
        syncView();
    }

    private void syncView() {
        view.cameraChanged();
        box2DcameraUpdate();
        if (sceneEditorContext != null && sceneEditorContext.isActive()) {
            captureView(sceneEditorContext);
        }
        if (app.getBottomBar() != null) {
            app.getBottomBar().showView(camera);
        }
    }

    boolean isPanning() {
        return panning;
    }


    // ---------------------------------------------------------------------
    // DnD atlas-region -> packed sprite
    // ---------------------------------------------------------------------

    public void handleImageDrop(DragPayload p, float screenX, float screenY) {
        coordSpaces.screenToWorldLogical(screenX, screenY, selectionService().getActiveLayerIndex(), layerService(), tmpWorldPos);
        editorOps.createSpriteFromAtlas(p.atlasTag, p.regionPath, tmpWorldPos.x, tmpWorldPos.y, p.guid);
    }

    // ---------------------------------------------------------------------
    // DnD image-file -> sprite standalone
    // ---------------------------------------------------------------------

    public void handleImageFileDrop(DragPayload p, float screenX, float screenY) {
        coordSpaces.screenToWorldLogical(screenX, screenY, selectionService().getActiveLayerIndex(), layerService(), tmpWorldPos);
        app.placeAsset(() -> editorOps.createStandaloneSprite(p.path, tmpWorldPos.x, tmpWorldPos.y, p.guid));
    }


    public void handleEffectDrop(DragPayload p, float screenX, float screenY) {
        coordSpaces.screenToWorldLogical(screenX, screenY, selectionService().getActiveLayerIndex(), layerService(), tmpWorldPos);
        app.placeAsset(() -> editorOps.createParticleEffect(p.path, tmpWorldPos.x, tmpWorldPos.y, p.guid));
    }


    private void handleAnimSheetDrop(DragPayload p, float screenX, float screenY) {
        coordSpaces.screenToWorldLogical(screenX, screenY, selectionService().getActiveLayerIndex(), layerService(), tmpWorldPos);
        app.placeAsset(() -> editorOps.createAnimationSprite(p.path, tmpWorldPos.x, tmpWorldPos.y, p.guid));

    }

    private void handleTiledAssetDrop(DragPayload p, float screenX, float screenY) {
        placeDroppedTiledAsset(resolveTiledDropAssetId(p), screenX, screenY);
    }

    private void handleTiledAnimationDrop(DragPayload p, float screenX, float screenY) {
        placeDroppedTiledAsset(resolveTiledDropAssetId(p), screenX, screenY);
    }

    static int resolveTiledDropAssetId(DragPayload payload) {
        if (payload == null || payload.type == null) return -1;
        return switch (payload.type) {
            case "tile-asset" -> payload.assetId;
            case "tiled-animation" -> payload.tileAnimationId;
            default -> -1;
        };
    }

    /**
     * Drops one logical tile into the selected map through the normal history and validation
     * boundary. A tiled animation id is intentionally authored as the logical id: the tiled
     * runtime resolves its current frame for preview rendering.
     */
    private void placeDroppedTiledAsset(int assetId, float screenX, float screenY) {
        if (assetId <= 0) return;

        int mapEntityId = selectionService().getTiledMapEditingTargetEntityId();
        if (mapEntityId < 0) return;

        TiledLayerComponent tiled = world().getMapper(TiledLayerComponent.class)
                .getSafe(mapEntityId, null);
        if (tiled == null || tiled.data == null) return;

        coordSpaces.screenToWorldLogical(
                screenX,
                screenY,
                selectionService().getActiveLayerIndex(),
                layerService(),
                tmpWorldPos
        );
        int gx = tiled.data.worldToTileX(tmpWorldPos.x, tmpWorldPos.y);
        int gy = tiled.data.worldToTileY(tmpWorldPos.x, tmpWorldPos.y);
        if (!tiled.data.isInside(gx, gy)) return;

        app.resumeCanvasEditing();
        tiledPaintService.setActiveTileAssetId(assetId);
        consumeTiledMutationResult(tiledMutationController.commitRectangle(
                mapEntityId,
                tiled,
                gx,
                gy,
                gx,
                gy,
                assetId,
                TileTransformFlags.NONE
        ));
    }

    public void handleGameObjectDrop(DragPayload p, float screenX, float screenY) {
        if (p == null || p.path == null || p.path.trim().isEmpty()) {
            return;
        }

        coordSpaces.screenToWorldLogical(
                screenX,
                screenY,
                selectionService().getActiveLayerIndex(),
                layerService(),
                tmpWorldPos
        );

        FileHandle assetFile = Gdx.files.absolute(p.path);
        if (!assetFile.exists()) {
            Gdx.app.error("GameObjectDrop", "Game Object file does not exist: " + p.path);
            return;
        }

        var context = requireBoundContext();
        var selected = selectionService().getSelectionSnapshot();
        boolean into = selected.size == 1
                && (Gdx.input.isKeyPressed(Input.Keys.SHIFT_LEFT) || Gdx.input.isKeyPressed(Input.Keys.SHIFT_RIGHT))
                && world().getMapper(games.pixscape.runtime.component.GameObjectComponent.class).has(selected.first());
        GameObjectAsset asset;
        try {
            asset = gameObjectAssetService.loadGameObjectAsset(assetFile);
            if (into) {
                int attachment = context.attachCount();
                String tag = currentSceneTag();
                int layer = games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations
                        .layerIndex(world(), selected.first());
                coordSpaces.screenToWorldLogical(screenX, screenY, layer, layerService(), tmpWorldPos);
                var intent = gameObjectAssetService.prepareInstanceInto(assetFile, assetFile.name(), selected.first(),
                        tmpWorldPos.x, tmpWorldPos.y);
                games.pixscape.studio.ui.modal.LightingConversionDialog.insert(app.getUiStage(), intent, "instantiate",
                        () -> context == getSceneEditorContext() && context.isActive() && attachment == context.attachCount()
                                && selected.equals(selectionService().getSelectionSnapshot())
                                && getStudioEditingModeService().allowsWorldEditingActions(),
                        created -> finishGameObjectDrop(asset, tag, created));
                return;
            }
            SpatialActorAdmission.requireAssetDestination(
                    world(), asset, selectionService().getActiveLayerIndex(), requireBoundContext().documentType());
        } catch (RuntimeException ex) {
            showCompositionDiagnostic(ex.getMessage());
            Gdx.app.error("GameObjectDrop", "Failed to load Game Object: " + p.path, ex);
            return;
        }

        String sceneTag = currentSceneTag();

        EntityGraphInstantiationResult result;
        try {
            result = gameObjectAssetService.instantiateGameObject(
                    assetFile,
                    assetFile.name(),
                    selectionService().getActiveLayerIndex(),
                    tmpWorldPos.x,
                    tmpWorldPos.y
            );
        } catch (RuntimeException ex) {
            Gdx.app.error("GameObjectDrop", "Failed to instantiate Game Object: " + p.path, ex);
            return;
        }

        finishGameObjectDrop(asset, sceneTag, result);
    }

    boolean finishGameObjectDrop(GameObjectAsset asset, String sceneTag, EntityGraphInstantiationResult result) {
        if (sceneTag != null && !sceneTag.isBlank()) {
            // Register derived inputs only after the history transaction accepted the hierarchy.
            boolean atlasPackRequired = !result.createdIds().isEmpty()
                    && ensureGameObjectRenderAssetsInSceneAtlas(asset, sceneTag);
            forceCreatedEntitiesSceneAtlasTag(result.createdIds(), sceneTag);
            RenderRebindHelper.rebindEntitiesAfterAtlasChange(
                    this,
                    sceneTag,
                    assetVisualResolver,
                    result.createdIds(),
                    "game-object-render-assets-rebound"
            );

            if (atlasPackRequired) {
                atlasStudioService.requestAsyncPack(sceneTag);
            }
            return atlasStudioService.hasAsyncPackQueuedOrRunningFor(sceneTag);
        }
        return false;
    }

    boolean ensureGameObjectRenderAssetsInSceneAtlas(GameObjectAsset asset, String sceneTag) {
        SceneService sceneService = (app != null) ? app.getSceneService() : null;
        if (sceneService == null || sceneTag == null || sceneTag.isBlank()) {
            return false;
        }
        boolean packRequired = false;
        boolean packIdle = !atlasStudioService.hasAsyncPackQueuedOrRunningFor(sceneTag);
        IntSet assetIds = new IntSet();
        for (GameObjectAsset.GameObjectEntityData data : asset.entities) {
            if (data.assetRef != null && data.assetRef.assetId > 0) {
                assetIds.add(data.assetRef.assetId);
            }
            if (data.animation != null && data.animation.animationAssetIds != null) {
                for (int i = 0; i < data.animation.animationAssetIds.size; i++) {
                    int animationAssetId = data.animation.animationAssetIds.get(i);
                    if (animationAssetId > 0) assetIds.add(animationAssetId);
                }
            }
        }

        for (IntSet.IntSetIterator it = assetIds.iterator(); it.hasNext; ) {
            int assetId = it.next();
            packRequired |= sceneService.ensureSceneAtlasInputHasAsset(sceneTag, assetId);
            // Failed packs keep their inputs/requests. A new drop must retry missing bindings,
            // while repeated drops during debounce/packing must not restart identical work.
            packRequired |= packIdle && atlasStudioService.resolveBinding(assetId, sceneTag) == null;
        }
        return packRequired;
    }

    private void forceCreatedEntitiesSceneAtlasTag(IntArray createdIds, String sceneTag) {
        if (createdIds == null || createdIds.size == 0 || sceneTag == null || sceneTag.isBlank()) return;
        ComponentMapper<AssetRefComponent> mAssetRef = world().getMapper(AssetRefComponent.class);
        for (int i = 0; i < createdIds.size; i++) {
            int eid = createdIds.get(i);
            AssetRefComponent assetRef = mAssetRef.getSafe(eid, null);
            if (assetRef == null) continue;
            assetRef.atlasTag = sceneTag;
        }
    }

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    public void act(float dt) {
        if (resourceImportBusy) return;
        if (getAttachedSceneContext() == null) {
            atlasStudioService.updateAsyncPack();
            atlasStudioService.applyIfPackReady();
            gpuSnapshotManager.flushDeferredDisposals();
            return;
        }
        if (frameProfiler.isEnabled()) {
            actProfiled(dt);
            return;
        }

        world().setDelta(dt);
        gridStage.act(dt);
        if (keyboardNudgeService != null) {
            keyboardNudgeService.update(dt);
        }
        updateDndDrop();
        atlasStudioService.updateAsyncPack();
        atlasStudioService.applyIfPackReady();
        updateTiledPreview();
    }

    private void actProfiled(float dt) {
        frameProfiler.beginFrame();
        long totalStart = frameProfiler.begin(StudioFrameProfiler.ACT_TOTAL);
        try {
            world().setDelta(dt);
            gridStage.act(dt);
            if (keyboardNudgeService != null) {
                keyboardNudgeService.update(dt);
            }
            updateDndDrop();

            long phaseStart = frameProfiler.begin(StudioFrameProfiler.ATLAS_UPDATE_ASYNC_PACK);
            atlasStudioService.updateAsyncPack();
            frameProfiler.end(StudioFrameProfiler.ATLAS_UPDATE_ASYNC_PACK, phaseStart);

            phaseStart = frameProfiler.begin(StudioFrameProfiler.ATLAS_APPLY_IF_PACK_READY);
            atlasStudioService.applyIfPackReady();
            frameProfiler.end(StudioFrameProfiler.ATLAS_APPLY_IF_PACK_READY, phaseStart);

            phaseStart = frameProfiler.begin(StudioFrameProfiler.PREVIEW_UPDATE_TILED_PREVIEW);
            updateTiledPreview();
            frameProfiler.end(StudioFrameProfiler.PREVIEW_UPDATE_TILED_PREVIEW, phaseStart);
        } finally {
            frameProfiler.end(StudioFrameProfiler.ACT_TOTAL, totalStart);
        }
    }

    boolean canCaptureScene() {
        var viewport = gridStage.getViewport();
        return !resourceImportBusy && !spatialInvariantBoundary.isBlocked() && getAttachedSceneContext() != null
                && viewport.getScreenWidth() > 0 && viewport.getScreenHeight() > 0;
    }

    public void draw() {
        if (resourceImportBusy) return;
        if (getAttachedSceneContext() == null) return;
        // A failed consumer must retry successfully before any stale handles reach submission.
        synchronizeAtlasPublication(getAttachedSceneContext());
        // Deliver applied preview/restoration notifications even while drawing is paused.
        long eventStart = frameProfiler.begin(StudioFrameProfiler.EVENT_FLOW_FLUSH);
        EventFlow.i().flush();
        frameProfiler.end(StudioFrameProfiler.EVENT_FLOW_FLUSH, eventStart);
        spatialInvariantBoundary.prepare(currentSceneTag(), historyManager().getMutationRevision(),
                atlasStudioService.publicationRevision(currentSceneTag()));
        spatialInvariantBoundary.process(currentSceneTag(), this::drawPreparedFrame, this);
    }

    private void drawPreparedFrame() {
        if (frameProfiler.isEnabled()) {
            drawProfiled();
            return;
        }

        drawGrid(false);
        if (gpuSnapshotManager != null && !atlasStudioService.isPackInProgress()) {
            String sceneTag = currentSceneTag();
            if (sceneTag != null && !sceneTag.isBlank()) {
                gpuSnapshotManager.syncIfDirty(sceneTag);
            }
        }
        if (!processDrawFrame()) return;
        if (gpuSnapshotManager != null) {
            gpuSnapshotManager.flushDeferredDisposals();
        }
    }

    private boolean processDrawFrame() {
        LightIconOverlaySystem lightOverlay = world().getSystem(LightIconOverlaySystem.class);
        GizmoSystem gizmos = world().getSystem(GizmoSystem.class);
        games.pixscape.studio.system.StudioRenderSubmitSystem submit =
                world().getSystem(games.pixscape.studio.system.StudioRenderSubmitSystem.class);
        // Snapshot synchronization and queued events have completed before granting permission.
        try {
            if (submit != null) {
                submit.prepareComposition();
                submit.beginFrameSubmission();
            }
            if (lightOverlay != null) lightOverlay.setDrawingAllowed(true);
            if (gizmos != null) gizmos.setDrawingAllowed(true);
            processFrame();
            return true;
        } finally {
            if (lightOverlay != null) lightOverlay.setDrawingAllowed(false);
            if (gizmos != null) gizmos.setDrawingAllowed(false);
            if (submit != null) submit.endFrameSubmission();
        }
    }

    private void drawProfiled() {
        spatialInvariantBoundary.prepare(currentSceneTag());
        if (spatialInvariantBoundary.isBlocked()) return;
        long totalStart = frameProfiler.begin(StudioFrameProfiler.DRAW_TOTAL);
        try {
            drawGrid(false);
            if (gpuSnapshotManager != null && !atlasStudioService.isPackInProgress()) {
                String sceneTag = currentSceneTag();
                if (sceneTag != null && !sceneTag.isBlank()) {
                    long phaseStart = frameProfiler.begin(StudioFrameProfiler.GPU_SNAPSHOT_SYNC_IF_DIRTY);
                    gpuSnapshotManager.syncIfDirty(sceneTag);
                    frameProfiler.end(StudioFrameProfiler.GPU_SNAPSHOT_SYNC_IF_DIRTY, phaseStart);
                }
            }

            long phaseStart = frameProfiler.begin(StudioFrameProfiler.WORLD_PROCESS);
            if (systemProfiler != null && systemProfiler.enabled()) {
                systemProfiler.beginFrame();
            }
            boolean spatialFrameValid = processDrawFrame();
            frameProfiler.end(StudioFrameProfiler.WORLD_PROCESS, phaseStart);
            if (!spatialFrameValid) return;

            if (gpuSnapshotManager != null) {
                phaseStart = frameProfiler.begin(StudioFrameProfiler.GPU_SNAPSHOT_FLUSH_DEFERRED_DISPOSALS);
                gpuSnapshotManager.flushDeferredDisposals();
                frameProfiler.end(StudioFrameProfiler.GPU_SNAPSHOT_FLUSH_DEFERRED_DISPOSALS, phaseStart);
            }
        } finally {
            frameProfiler.end(StudioFrameProfiler.DRAW_TOTAL, totalStart);
            frameProfiler.endFrame();
        }
    }

    private void updateTiledPreview() {
        updateTiledCursor();
        if (getAttachedSceneContext() == null || tiledToolService == null || tiledPaintService == null) {
            return;
        }

        if (!isTiledToolInputEnabled()) {
            tiledPreviewService.clear();
            return;
        }

        if (!selectionService().isTiledMapEditingTargetActive()) {
            tiledPreviewService.clear();
            return;
        }

        if (rectActive) {
            tiledPreviewService.clear();
            return;
        }

        TiledBrushSession activeStroke = tiledMutationController.activePreviewSession();
        if (activeStroke != null) {
            TiledLayerComponent pendingLayer = world().getMapper(TiledLayerComponent.class)
                    .getSafe(activeStroke.getMapEntityId(), null);
            if (pendingLayer == null || pendingLayer.data == null) tiledPreviewService.clear();
            else tiledPreviewService.showBrushSession(
                    pendingLayer.data, pendingLayer.atlasTag, activeStroke);
            return;
        }

        int mapEntityId = selectionService().getTiledMapEditingTargetEntityId();
        if (mapEntityId == -1) {
            tiledPreviewService.clear();
            return;
        }

        TiledLayerComponent tiled =
                world().getMapper(TiledLayerComponent.class).getSafe(mapEntityId, null);

        if (tiled == null || tiled.data == null) {
            tiledPreviewService.clear();
            return;
        }

        if (!tiledCursorValid) {
            tiledPreviewService.clear();
            return;
        }
        int gx = tiledCursorGX;
        int gy = tiledCursorGY;

        if (tiledToolService.is(TiledToolService.Mode.ERASE)) {
            int assetId = tiled.data.getTile(gx, gy);
            if (assetId <= 0) {
                tiledPreviewService.clear();
                return;
            }
            tiledPreviewService.showTintedCoverage(
                    tiled.data,
                    tiled.atlasTag,
                    gx,
                    gy,
                    assetId,
                    tiled.data.getTileTransformFlags(gx, gy),
                    0.05f,
                    0.92f,
                    1f,
                    0.5f
            );
            return;
        }

        if (!tiledPaintService.hasActiveTile()) {
            tiledPreviewService.clear();
            return;
        }

        tiledPreviewService.show(
                tiled.data,
                tiled.atlasTag,
                gx,
                gy,
                tiledPaintService.getActiveTileAssetId(),
                tiledToolService.getActiveTransformFlags()
        );
    }

    private void updateTiledCursor() {
        if (getAttachedSceneContext() == null
                || studioEditingModeService.getCurrentMode() != StudioEditingMode.TILED) {
            publishTiledCursor(false, 0, 0);
            return;
        }

        int mapEntityId = selectionService().getTiledMapEditingTargetEntityId();
        TiledLayerComponent tiled = mapEntityId < 0
                ? null
                : world().getMapper(TiledLayerComponent.class).getSafe(mapEntityId, null);
        if (tiled == null || tiled.data == null) {
            publishTiledCursor(false, 0, 0);
            return;
        }

        computeTileUnderMouse(tiled, tmpWorldPos);
        TiledCursorResolver.resolve(tiled.data, tmpWorldPos.x, tmpWorldPos.y, tiledCursorResult);
        publishTiledCursor(tiledCursorResult.valid, tiledCursorResult.gx, tiledCursorResult.gy);
    }

    private void publishTiledCursor(boolean valid, int gx, int gy) {
        if (tiledCursorValid == valid && (!valid || tiledCursorGX == gx && tiledCursorGY == gy)) return;
        tiledCursorValid = valid;
        tiledCursorGX = gx;
        tiledCursorGY = gy;
        EventFlow.i().publish(new EventFlow.TiledCursorChanged(valid, gx, gy, EventFlow.tag(this)));
    }

    private boolean isTiledToolInputEnabled() {
        return getAttachedSceneContext() != null
                && selectionService().isTiledMapEditingTargetActive()
                && layerService().isPublishedContentVisible(selectionService().getTiledMapEditingTargetEntityId())
                && !spatialBlockSelectionService().isEditingActive();
    }

    private void drawGrid(boolean onTop) {
        var settings = games.pixscape.studio.configuration.EditorSettings.get();
        if (settings.gridOnTop == onTop) {
            gridStage.draw();
        }
    }

    private boolean ordinaryEditingAllowed() {
        return worldInputAllowed() && !resourceImportBusy
                && studioEditingModeService.getCurrentMode() == StudioEditingMode.NORMAL;
    }

    private boolean worldInputAllowed() {
        return getAttachedSceneContext() != null
                && (app.getSceneService() == null || !app.getSceneService().isOpeningProject())
                && !app.isPreviewActive()
                && studioEditingModeService.allowsWorldEditingActions();
    }

    private void enableTiledOverlayForSelectedMap() {
        int mapEntity = selectionService().getTiledMapEditingTargetEntityId();
        TiledLayerComponent tiled = world().getMapper(TiledLayerComponent.class)
                .getSafe(mapEntity, null);
        if (tiled != null) {
            gizmoSystem.enableTiledOverlay(tiled.tileWidth, tiled.tileHeight);
        }
    }


    public HistoryManager getHistoryManager() {
        return historyManager();
    }

    /**
     * Compatibility view seam; SceneEditorContext is the authoritative owner.
     */
    public SceneEditorContext getSceneEditorContext() {
        return requireBoundContext();
    }

    public void undoHistory() {
        clearHistorySubSelections();
        historyManager().undo();
        selectionService().reconcileActiveSelection();
        selectionReconciliationPending = true;
    }

    public void redoHistory() {
        clearHistorySubSelections();
        historyManager().redo();
        selectionService().reconcileActiveSelection();
        selectionReconciliationPending = true;
    }

    private void clearHistorySubSelections() {
        // A pending stroke captured cells before this navigation. Never publish it on release.
        cancelTiledGesture();
        physicsSelectionService().clearSelectionOnly();
        if (spatialBlockSelectionService().cornerProfile().active()) {
            spatialBlockSelectionService().cornerProfile().cancelGesture();
            inputState.clearAll();
        } else spatialBlockSelectionService().clearSelectionOnly();
        spatialTileSelectionService().clear();
    }

    public AtlasStudioService getAtlasService() {
        return atlasStudioService;
    }

    public StudioAssetVisualResolver getAssetVisualResolver() {
        return assetVisualResolver;
    }

    public StudioAnimationPreviewRefresher getAnimationPreviewRefresher() {
        return animationPreviewRefresher;
    }

    public SelectionService getSelectionService() {
        return selectionService();
    }

    public GameObjectAssetService getGameObjectAssetService() {
        return gameObjectAssetService;
    }

    public LayerService getLayerService() {
        return layerService();
    }

    public ZOrderRuntimeService getZOrderService() {
        return zOrderRuntimeService;
    }

    public ShaderService getShaderService() {
        return shaderService;
    }

    public PhysicsService getPhysicsService() {
        return physicsService;
    }

    /**
     * Returns the Physics service bound to an initialized context without attaching it to the canvas.
     */
    PhysicsService physicsServiceFor(SceneEditorContext context) {
        Objects.requireNonNull(context, "context");
        SceneBinding binding = sceneBindings.get(context);
        if (binding == null || binding.physicsService == null) {
            throw new IllegalStateException("Scene context has no Physics service binding.");
        }
        return binding.physicsService;
    }

    public boolean isScenePhysicsEnabled() {
        SceneMeta meta = sceneEditorContext != null ? sceneEditorContext.sceneMeta() : null;
        return meta != null && meta.physicsEnabled;
    }

    public PhysicsSelectionService getPhysicsSelectionService() {
        return physicsSelectionService();
    }

    public StudioEditingModeService getStudioEditingModeService() {
        return studioEditingModeService;
    }

    public void resetEditingContexts() {
        requireAttachedContext().resetForSceneReplacement(EventFlow.tag(this));
    }

    public PhysicsSelectionReconciler getPhysicsSelectionReconciler() {
        return physicsSelectionReconciler();
    }

    public SpatialBlockSelectionService getSpatialBlockSelectionService() {
        return spatialBlockSelectionService();
    }

    public SpatialTileSelectionService getSpatialTileSelectionService() {
        return spatialTileSelectionService();
    }

    /** A catalog removal invalidates that brush in every scene, including inactive tabs. */
    public void clearRemovedTileAnimationBrush(int animationId) {
        for (SceneBinding binding : sceneBindings.values()) {
            if (binding.tiledPaintService.getActiveTileAssetId() == animationId) {
                binding.tiledPaintService.setActiveTileAssetId(-1);
            }
        }
    }

    public TiledPaintService getTiledPaintService() {
        return tiledPaintService;
    }

    public games.pixscape.studio.service.tiled.TiledObjectEditor getTiledObjectEditor() {
        PickingSystem picking = world() == null ? null : world().getSystem(PickingSystem.class);
        return picking == null ? null : picking.getTiledObjectEditor();
    }

    public TiledToolService getTileToolService() {
        return tiledToolService;
    }

    public PolygonDrawSession getPolygonDrawSession() {
        return polygonDrawSession;
    }

    public TiledAllocatorService getTiledAllocatorService() {
        return tiledAllocatorService;
    }

    public AlignService getAlignService() {
        return alignService;
    }

    public ClipboardService getClipboardService() {
        return clipboardService;
    }

    public TileAnimationRegistry getTileAnimationRegistry() {
        return tileAnimationRegistry;
    }

    public World getEcsWorld() {
        return world();
    }

    public IdentityRegistry getIdentityRegistry() {
        return identityRegistry();
    }

    public Stage getGridStage() {
        return gridStage;
    }

    public StudioDrawContext getWorldDrawCtx() {
        return worldDrawCtx;
    }

    public GpuSnapshotManager getGpuSnapshotManager() {
        return gpuSnapshotManager;
    }

    public MetricsBatch getMetricsBatch() {
        return metricsBatch;
    }

    public DynamicEntityRenderState getDynamicEntityState() {
        return dynamicEntityState;
    }

    @Override
    public void processFrame() {
        SceneEditorContext activeContext = requireAttachedContext();
        world().process();
        activeContext.recordProcessedFrame();
        if (selectionReconciliationPending) {
            selectionReconciliationPending = false;
            selectionService().reconcileActiveSelection();
        }
        publishGraphVisuals(activeContext);
        particleAvailabilityRefresh.consumeIf(
                canConsumeParticleAvailabilityRefresh(),
                this::prepareCreatedParticleResources);
    }

    public void validateClipboardAssets(games.pixscape.studio.service.entitygraph.EntityGraph graph) {
        if (app != null && sceneEditorContext.documentType() == EditorDocumentType.SCENE) {
            app.getSceneService().validateClipboardAssets(currentSceneTag(), graph);
        }
    }

    private void publishGraphVisuals(SceneEditorContext owner) {
        IntArray created = owner.takeGraphVisuals();
        if (created == null) {
            return;
        }
        try {
            for (int i = created.size - 1; i >= 0; i--) {
                if (!owner.world().getEntityManager().isActive(created.get(i))) {
                    created.removeIndex(i);
                }
            }
            refreshGraphVisuals(created);
        } finally {
            created.clear();
        }
    }

    private void refreshGraphVisuals(IntArray created) {
        String tag = currentSceneTag();
        if (sceneEditorContext.documentType() == EditorDocumentType.SCENE) {
            app.getSceneService().refreshSceneTextureAtlas(world(), sceneEditorContext.sceneMeta(), tag, false);
        }
        if (!created.isEmpty()) {
            RenderRebindHelper.rebindEntitiesAfterAtlasChange(this, tag, assetVisualResolver, created);
        }
    }

    private boolean canConsumeParticleAvailabilityRefresh() {
        String sceneTag = currentSceneTag();
        if (sceneTag == null || sceneTag.isBlank()) return true;
        return !atlasStudioService.hasAsyncPackQueuedOrRunningFor(sceneTag)
                && !atlasStudioService.isPublicationPending(sceneTag);
    }

    /**
     * All mutable World/view bindings that must follow one live Scene context.
     */
    private static final class SceneBinding {
        DynamicEntityRenderState dynamicEntityState;
        LayerStateSOA layerState;
        FrameRenderQueue frameQueue;
        VfxRenderState vfxState;
        TiledRenderState tiledState;
        StudioDisplayOffsetResolver displayOffsetResolver;
        ZOrderRuntimeService zOrderRuntimeService;
        PhysicsService physicsService;
        StudioAnimationPreviewRefresher animationPreviewRefresher;
        AlignService alignService;
        ClipboardService clipboardService;
        PolygonDrawSession polygonDrawSession;
        GameObjectAssetService gameObjectAssetService;
        KeyboardNudgeService keyboardNudgeService;
        TiledPaintService tiledPaintService;
        TiledToolService tiledToolService;
        TiledAllocatorService tiledAllocatorService;
        TiledFallbackSystem tiledFallbackSystem;
        AnimationFallbackSystem animationFallbackSystem;
        StudioParticleFallbackSystem studioParticleFallbackSystem;
        ParticleRuntimeAvailabilityRefreshRequest particleAvailabilityRefresh;
        TiledGhostPreviewSystem tiledGhostPreviewSystem;
        TiledPreviewService tiledPreviewService;
        TiledMutationController tiledMutationController;
        RuntimeTilesetProfiles studioTilesetProfiles;
        EditorOps editorOps;
        Box2dWorldService box2dWorldService;
        Box2dSyncSystem box2dSyncSystem;
        GizmoSystem gizmoSystem;
        TiledObjectOverlaySystem tiledObjectOverlaySystem;
        boolean rectActive;
        int rectMapEntityId;
        int rectStartGX;
        int rectStartGY;
        boolean selectionReconciliationPending;
        boolean lastPhysicsEnabled;
        float lastPpm;
        float lastGx;
        float lastGy;
        boolean lastDoSleep;
        boolean physicsEnabled;

        static SceneBinding capture(WorldCanvas canvas) {
            SceneBinding out = new SceneBinding();
            out.dynamicEntityState = canvas.dynamicEntityState;
            out.layerState = canvas.layerState;
            out.frameQueue = canvas.frameQueue;
            out.vfxState = canvas.vfxState;
            out.tiledState = canvas.tiledState;
            out.displayOffsetResolver = canvas.displayOffsetResolver;
            out.zOrderRuntimeService = canvas.zOrderRuntimeService;
            out.physicsService = canvas.physicsService;
            out.animationPreviewRefresher = canvas.animationPreviewRefresher;
            out.alignService = canvas.alignService;
            out.clipboardService = canvas.clipboardService;
            out.polygonDrawSession = canvas.polygonDrawSession;
            out.gameObjectAssetService = canvas.gameObjectAssetService;
            out.keyboardNudgeService = canvas.keyboardNudgeService;
            out.tiledPaintService = canvas.tiledPaintService;
            out.tiledToolService = canvas.tiledToolService;
            out.tiledAllocatorService = canvas.tiledAllocatorService;
            out.tiledFallbackSystem = canvas.tiledFallbackSystem;
            out.animationFallbackSystem = canvas.animationFallbackSystem;
            out.studioParticleFallbackSystem = canvas.studioParticleFallbackSystem;
            out.particleAvailabilityRefresh = canvas.particleAvailabilityRefresh;
            out.tiledGhostPreviewSystem = canvas.tiledGhostPreviewSystem;
            out.tiledPreviewService = canvas.tiledPreviewService;
            out.tiledMutationController = canvas.tiledMutationController;
            out.studioTilesetProfiles = canvas.studioTilesetProfiles;
            out.editorOps = canvas.editorOps;
            out.box2dWorldService = canvas.box2dWorldService;
            out.box2dSyncSystem = canvas.box2dSyncSystem;
            out.gizmoSystem = canvas.gizmoSystem;
            out.tiledObjectOverlaySystem = canvas.tiledObjectOverlaySystem;
            out.rectActive = canvas.rectActive;
            out.rectMapEntityId = canvas.rectMapEntityId;
            out.rectStartGX = canvas.rectStartGX;
            out.rectStartGY = canvas.rectStartGY;
            out.selectionReconciliationPending = canvas.selectionReconciliationPending;
            out.lastPhysicsEnabled = canvas.lastPhysicsEnabled;
            out.lastPpm = canvas.lastPpm;
            out.lastGx = canvas.lastGx;
            out.lastGy = canvas.lastGy;
            out.lastDoSleep = canvas.lastDoSleep;
            out.physicsEnabled = canvas.physicsEnabled;
            return out;
        }

        static void apply(WorldCanvas canvas, SceneBinding value) {
            canvas.dynamicEntityState = value.dynamicEntityState;
            canvas.layerState = value.layerState;
            canvas.frameQueue = value.frameQueue;
            canvas.vfxState = value.vfxState;
            canvas.tiledState = value.tiledState;
            canvas.displayOffsetResolver = value.displayOffsetResolver;
            canvas.zOrderRuntimeService = value.zOrderRuntimeService;
            canvas.physicsService = value.physicsService;
            canvas.animationPreviewRefresher = value.animationPreviewRefresher;
            canvas.alignService = value.alignService;
            canvas.clipboardService = value.clipboardService;
            canvas.polygonDrawSession = value.polygonDrawSession;
            canvas.gameObjectAssetService = value.gameObjectAssetService;
            canvas.keyboardNudgeService = value.keyboardNudgeService;
            canvas.tiledPaintService = value.tiledPaintService;
            canvas.tiledToolService = value.tiledToolService;
            canvas.tiledAllocatorService = value.tiledAllocatorService;
            canvas.tiledFallbackSystem = value.tiledFallbackSystem;
            canvas.animationFallbackSystem = value.animationFallbackSystem;
            canvas.studioParticleFallbackSystem = value.studioParticleFallbackSystem;
            canvas.particleAvailabilityRefresh = value.particleAvailabilityRefresh;
            canvas.tiledGhostPreviewSystem = value.tiledGhostPreviewSystem;
            canvas.tiledPreviewService = value.tiledPreviewService;
            canvas.tiledMutationController = value.tiledMutationController;
            canvas.studioTilesetProfiles = value.studioTilesetProfiles;
            canvas.editorOps = value.editorOps;
            canvas.box2dWorldService = value.box2dWorldService;
            canvas.box2dSyncSystem = value.box2dSyncSystem;
            canvas.gizmoSystem = value.gizmoSystem;
            canvas.tiledObjectOverlaySystem = value.tiledObjectOverlaySystem;
            canvas.rectActive = value.rectActive;
            canvas.rectMapEntityId = value.rectMapEntityId;
            canvas.rectStartGX = value.rectStartGX;
            canvas.rectStartGY = value.rectStartGY;
            canvas.selectionReconciliationPending = value.selectionReconciliationPending;
            canvas.lastPhysicsEnabled = value.lastPhysicsEnabled;
            canvas.lastPpm = value.lastPpm;
            canvas.lastGx = value.lastGx;
            canvas.lastGy = value.lastGy;
            canvas.lastDoSleep = value.lastDoSleep;
            canvas.physicsEnabled = value.physicsEnabled;
        }
    }

    static final class ParticleRuntimeAvailabilityRefreshRequest {
        private boolean pending;

        void request() {
            pending = true;
        }

        void consume(Runnable refresh) {
            consumeIf(true, refresh);
        }

        boolean consumeIf(boolean canConsume, Runnable refresh) {
            if (!pending || !canConsume) return false;
            pending = false;
            refresh.run();
            return true;
        }

        boolean isPending() {
            return pending;
        }
    }

    @Override
    public void onSpatialInvariantFailure(RuntimeException failure) {
        Gdx.app.error("ScenePreview", failure.getMessage(), failure);
        VisDialog dialog = new StudioDialog("Scene preview paused");
        dialog.setModal(true);
        dialog.setMovable(false);
        dialog.text(failure.getMessage() + "\n\nRendering is paused. Correct or undo the edit, or repack missing resources.\nThe preview will retry after that change.");
        dialog.button("OK");
        dialog.show(app.getUiStage());
    }

    public void clearRenderMemory() {
        cancelTiledGesture();
        if (dynamicEntityState != null) {
            dynamicEntityState.clear();
        }
        if (frameQueue != null) {
            frameQueue.reset();
        }
        if (vfxState != null) {
            vfxState.reset();
        }
        if (tiledState != null) {
            tiledState.clearVisibleRefs();
        }
    }

    public CoordSpaces getCoordSpaces() {
        return coordSpaces;
    }

    boolean editingTransform() {
        return inputState.isLeftDown() || inputState.isDragging()
                || polygonDrawSession != null && (polygonDrawSession.isActive() || polygonDrawSession.dragging())
                || actorShadowRectangleEditor != null && actorShadowRectangleEditor.isDragging()
                || keyboardNudgeService != null && keyboardNudgeService.isActive();
    }

    public InputState getInputState() {
        return inputState;
    }

    public EditorOpsImpl getEditorOps() {
        return (EditorOpsImpl) editorOps;
    }

    public String getDefaultShaderName() {
        return defaultShaderName;
    }


    public void resize(int x, int y, int width, int height) {
        if (width <= 0 || height <= 0) return;
        Viewport viewport = gridStage.getViewport();
        if (viewport.getScreenWidth() != width || viewport.getScreenHeight() != height) {
            // ScreenViewport updates the camera's visible extent without recentering editor state.
            viewport.update(width, height, false);
        }
        viewport.setScreenBounds(x, y, width, height);
        if (box2dCamera != null) {
            box2DcameraUpdate();
        }
    }

    public void dispose() {
        actorShadowRectangleEditor.cancel();
        actorShadowRectangleEditor.remove();
        cancelTiledGesture();
        studioEditingModeService.setActiveSceneSubmodeSink(null);
        gridStage.dispose();

        atlasStudioService.disposeAsyncPack();
        atlasStudioService.unloadAll();

        if (studioParticleFallbackSystem != null) {
            studioParticleFallbackSystem.invalidateAll();
        }

        if (sceneEditorContext != null) detach();
        for (Map.Entry<SceneEditorContext, SceneBinding> entry :
                new java.util.ArrayList<>(sceneBindings.entrySet())) {
            SceneBinding binding = entry.getValue();
            if (binding != null && binding.box2dWorldService != null) {
                binding.box2dWorldService.dispose();
                binding.box2dWorldService = null;
            }
            entry.getKey().dispose();
        }
        sceneBindings.clear();
        importedRebindPending.clear();

        if (gpuSnapshotManager != null) {
            gpuSnapshotManager.disposeAll();
        }
        if (metricsBatch != null) {
            metricsBatch.close();
            metricsBatch = null;
        }

        if (box2dWorldService != null) {
            box2dWorldService.dispose();
            box2dWorldService = null;
        }
    }

    private String currentSceneTag() {
        return sceneEditorContext != null ? sceneEditorContext.sceneIdentity() : null;
    }

    private void markSnapshotDirtyIfSceneLoaded(String reason) {
        if (gpuSnapshotManager == null) return;
        String sceneTag = currentSceneTag();
        if (sceneTag == null || sceneTag.isBlank()) return;
        gpuSnapshotManager.markDirty(sceneTag, reason);
    }
}
