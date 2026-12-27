package games.pixscape.studio.system;

import games.pixscape.runtime.tiled.TiledEntityRole;

import com.artemis.*;
import com.artemis.utils.IntBag;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.graphics.Cursor;
import com.badlogic.gdx.graphics.OrthographicCamera;
import com.badlogic.gdx.math.MathUtils;
import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.Stage;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.LongArray;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.light.ConeLightComponent;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.component.physics.*;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.helper.OrientedBoundsHelper;
import games.pixscape.runtime.helper.QuadGeometryHelper;
import games.pixscape.runtime.hierarchy.WorldTransformState;
import games.pixscape.runtime.physics.PhysicsGeometryData;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.runtime.physics.PolygonBuildResult;
import games.pixscape.runtime.render.GeometryDirty;
import games.pixscape.runtime.render.JointDirtyBits;
import games.pixscape.runtime.render.PhysicsDirtyBits;
import games.pixscape.runtime.render.TiledRenderState;
import games.pixscape.runtime.render.lighting.SpriteSurfaceSupport;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.spatial.SpatialBlockData;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.runtime.tiled.TiledLayerData;
import games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.helper.*;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.*;
import games.pixscape.studio.history.commands.EditLightingCommand.Property;
import games.pixscape.studio.input.InputManipulationContext;
import games.pixscape.studio.input.InputState;
import games.pixscape.studio.service.*;
import games.pixscape.studio.service.physics.*;
import games.pixscape.studio.service.spatial.*;
import games.pixscape.studio.ui.asset.dnd.DragContext;
import games.pixscape.studio.ui.config.EditorOverlayPalette;

import java.util.Objects;

public final class PickingSystem extends BaseSystem {

    private final OrthographicCamera worldCam;
    private final CoordSpaces coordSpaces;
    private final InputState inputState;
    private final InputManipulationContext ctx;
    private final HistoryManager historyManager;
    private final HistoryIdRegistry historyIds;
    private final Stage uiStage;
    private final TiledRenderState tiledState;

    private SelectionService selectionService;
    private LayerService layerService;
    private PhysicsService physicsService;
    private StudioDisplayOffsetResolver displayOffsetResolver;
    private final PhysicsSelectionService physicsSelectionService;
    private final PhysicsSelectionReconciler physicsSelectionReconciler;
    private final SpatialBlockSelectionService spatialBlockSelectionService;
    private final SpatialTileSelectionService spatialTileSelectionService;
    private final PolygonDrawSession polygonDrawSession;
    private games.pixscape.studio.service.tiled.TiledObjectEditor tiledObjectEditor;
    public void setTiledObjectEditor(games.pixscape.studio.service.tiled.TiledObjectEditor editor) {
        tiledObjectEditor = editor;
    }
    public games.pixscape.studio.service.tiled.TiledObjectEditor getTiledObjectEditor() {
        return tiledObjectEditor;
    }
    private PhysicsFixturePickingService fixturePickingService;
    private ResolvedPhysicsPose resolvedPhysicsPose;
    private EntitySubscription selectableObbSubscription;
    private EntitySubscription particleSubscription;

    private ComponentMapper<OrientedBoundsComponent> mOBB;
    private ComponentMapper<VisibilityComponent> mVis;
    private ComponentMapper<PhysicsBodyComponent> mPhysBody;
    private ComponentMapper<PhysicsShapesComponent> mFixDefs;
    private ComponentMapper<TransformComponent> mT;
    private ComponentMapper<DimensionsComponent> mDim;
    private ComponentMapper<PolygonComponent> mPolygon;
    private ComponentMapper<PolylineComponent> mPolyline;
    private ComponentMapper<EntityIndexComponent> mEntityIndex;
    private ComponentMapper<PhysicsJointComponent> mJointBase;
    private ComponentMapper<PhysicsPulleyJointComponent> mPulley;
    private ComponentMapper<PhysicsGearJointComponent> mGear;
    private ComponentMapper<PointLightComponent> mPointLight;
    private ComponentMapper<ConeLightComponent> mConeLight;
    private ComponentMapper<ParticleEmitterComponent> mParticle;
    private ComponentMapper<SpatialBlocksComponent> mSpatialBlocks;
    private ComponentMapper<TiledLayerComponent> mTiledLayer;
    private ComponentMapper<QuadDeformComponent> mQuadDeform;
    private ComponentMapper<GameObjectComponent> mGameObject;
    private GameObjectHierarchySystem gameObjectHierarchy;
    private GameObjectGizmoGeometry gameObjectGizmoGeometry;

    private DirtyTrackerSystem dirty;
    private GizmoSystem gizmoSystem;
    private LightValueGesture lightValueGesture;
    private final VerticalHandle heightHandle = new VerticalHandle();
    private int hoveredValueEntity = -1;
    private Property hoveredValueProperty;
    private float hintValue;
    private Property hintProperty;
    private boolean hintDragging;
    private com.kotcrab.vis.ui.widget.VisLabel lightValueHint;
    private boolean lightValueCursor;

    private final Vector2 tmpMouseWorld = new Vector2();
    private final Vector2 tmpUi = new Vector2();

    private static final float PICK_TOLERANCE_PX = 3f;
    private static final float HOVER_TOLER_PX = 2f;
    private static final float JOINT_PICK_TOL_PX = 6f;
    private static final float LIGHT_ICON_SIZE_PX = 24f;
    private static final float LIGHT_PICK_TOL_PX = 4f;
    static final float PARTICLE_PICK_TOL_PX = 3f;
    static final float FREE_MOVE_DRAG_THRESHOLD_PX = 4f;
    static final float QUAD_SCALE_EPSILON = 0.01f;

    private boolean translatingActive = false;
    private final Vector2 oldDrag = new Vector2();

    private final float[] tmpCorners = new float[8];
    private final float[] tmpBaseCorners = new float[8];
    private float[] tmpFixtureVerts = new float[8];
    private final float[] tmp2 = new float[2];

    private final LongArray gizmoHistoryIds = new LongArray();
    private final Array<GizmoTransformCommand.Snapshot> gizmoBefore = new Array<>(false, 16);

    private Cursor.SystemCursor lastCursor = Cursor.SystemCursor.Arrow;
    private boolean osCursorHidden = false;

    private Integer lastPressHit = null;
    private Integer deferredGameObjectChildClick = null;
    private boolean lastPressCtrl = false;
    private boolean lastPressOnHandle = false;
    private boolean pressHitWasAlreadySelected = false;

    private boolean pressStartedOnSelection = false;
    private boolean jointAnchorDragActive = false;
    private int jointAnchorDragEid = -1;
    private int jointAnchorDragHandle = JointAnchorHandle.NONE;
    private EditJointBaseCommand.Snapshot jointAnchorDragBefore = null;

    private static final class JointAnchorHandle {
        static final int NONE = 0;
        static final int ANCHOR_A = 1;
        static final int ANCHOR_B = 2;
        static final int PIVOT_BOTH = 3;
    }

    private boolean lassoActive = false;
    private final Vector2 lassoStart = new Vector2();
    private final Vector2 lassoEnd = new Vector2();

    // MOVE FIXTURES
    private boolean movingFixtureActive = false;
    private int movingFixtureBodyEid = -1;
    private int movingFixtureId = PhysicsSelectionService.NO_SHAPE;
    private float movingFixtureBeforeOffsetX = 0f;
    private float movingFixtureBeforeOffsetY = 0f;

    // BOX HANDLE AND RESIZING
    private boolean resizingBoxActive = false;
    private int resizingBoxBodyEid = -1;
    private int resizingBoxFixtureId = PhysicsSelectionService.NO_SHAPE;
    private InputManipulationContext.Handle resizingBoxHandle = InputManipulationContext.Handle.NONE;
    private final float[] tmpFixtureBoxWorldCorners = new float[8];
    private final float[] tmpSpatialBlockTopCorners = new float[8];
    private float resizeBoxBeforeOffsetX = 0f;
    private float resizeBoxBeforeOffsetY = 0f;
    private float resizeBoxBeforeHalfW = 0f;
    private float resizeBoxBeforeHalfH = 0f;

    // POLYGON
    private final TransformComponent authoredWorldPose = new TransformComponent();
    private int hoveredPolygonVertexIndex = -1;
    private boolean lightRadiusDragActive = false;
    private int lightRadiusEntityId = -1;
    private EditLightRadiusCommand.Geometry lightGeometryBefore;
    private float lightRadiusBefore = 0f;
    private float lightRadiusCurrent = 0f;
    private float lightRotationBeforeRad = 0f;
    private float lightRotationCurrentRad = 0f;
    private boolean lightDragIsCone = false;
    private float lightRadiusPressDistance, lightRadiusPressAngle;
    private float lightRadiusHandleOffsetX, lightRadiusHandleOffsetY;
    private final Vector2 tmpLightAnchor = new Vector2();
    private float lightInclinationPressAngle, lightInclinationDirection;
    private boolean lightInclinationEdgeOn;
    private boolean movingPolygonVertexActive = false;
    private long polygonVertexHistoryRevision;
    private boolean resizingCircleActive = false;
    private int resizingCircleBodyEid = -1;
    private int resizingCircleFixtureId = PhysicsSelectionService.NO_SHAPE;
    private float resizeCircleBeforeRadius = 0f;
    private float circleRadiusDragCurrent = 0f;
    private PhysicsShapeData resizingFixtureBefore;
    private long resizingFixtureBodyHistoryId, resizingFixtureHistoryRevision;
    private int movingPolygonVertexBodyEid = -1;
    private int movingPolygonVertexFixtureId = PhysicsSelectionService.NO_SHAPE;
    private int movingPolygonVertexIndex = -1;

    // QUAD VERTEX EDITION
    private int hoveredQuadVertexIndex = -1;
    private boolean movingQuadVertexActive = false;
    private boolean movingQuadVertexChanged = false;
    private int movingQuadVertexEntityId = -1;
    private int movingQuadVertexIndex = -1;
    private float movingQuadPressX = 0f;
    private float movingQuadPressY = 0f;
    private float movingQuadStartWorldX = 0f;
    private float movingQuadStartWorldY = 0f;
    private EditQuadDeformCommand.Snapshot movingQuadVertexBefore = null;

    // POLYGON EDITION
    private final Vector2 tmpPolygonLocalPx = new Vector2();

    private boolean movingSpatialBlockActive = false;
    private int movingSpatialBlockLayerEid = -1;
    private int movingSpatialBlockId = SpatialBlockSelectionService.NO_BLOCK;
    private final Vector2 spatialPressWorld = new Vector2();
    private com.kotcrab.vis.ui.widget.VisLabel spatialGestureHint;
    private String spatialGestureText;
    private float movingSpatialBlockStartTileX;
    private float movingSpatialBlockStartTileY;
    private boolean resizingSpatialBlockActive = false;
    private int resizingSpatialBlockLayerEid = -1;
    private int resizingSpatialBlockId = SpatialBlockSelectionService.NO_BLOCK;
    private int resizingSpatialBlockHandle = SpatialBlockHandle.NONE;
    private boolean spatialTileSelectionActive = false;
    private final SpatialCellPicker.Result spatialCell = new SpatialCellPicker.Result();
    private final SpatialWallEditSession spatialHandleProbe = new SpatialWallEditSession();
    private SpatialBlocksComponent spatialProbeSource;
    private TiledLayerData spatialProbeMap;
    private int spatialProbeRevision = -1, spatialProbeBlock = -1, spatialProbeContent = -1;
    private float spatialProbeOriginX, spatialProbeOriginY, spatialProbeAltitude;
    private final SpatialPointerInteraction spatialPointer = new SpatialPointerInteraction();
    private int pressedSpatialBlockId = SpatialBlockSelectionService.NO_BLOCK;
    private int pressedSpatialHandle = SpatialBlockHandle.NONE;
    private int pressedSpatialGx;
    private int pressedSpatialGy;
    private float spatialCreationStartTileX;
    private float spatialCreationStartTileY;

    private static final class SpatialBlockHandle {
        static final int NONE = -1;
        static final int TOP = 0;
        static final int RIGHT = 1;
        static final int BOTTOM = 2;
        static final int LEFT = 3;
        static final int TOP_CORNER = 4;
        static final int RIGHT_CORNER = 5;
        static final int BOTTOM_CORNER = 6;
        static final int LEFT_CORNER = 7;
        static final int HEIGHT = 8;
    }

    public static float SNAP_STEP_RAD = MathUtils.degreesToRadians;
    private final int MY_TAG = EventFlow.tag(this);

    private final Vector2 tmpA = new Vector2();
    private final Vector2 tmpB = new Vector2();
    private final Vector2 tmp2Vec = new Vector2();
    private final ResolvedPhysicsPose.Pose tmpResolvedPhysicsPose = new ResolvedPhysicsPose.Pose();

    public PickingSystem(OrthographicCamera worldCam,
                         CoordSpaces coordSpaces,
                         InputState inputState,
                         HistoryManager historyManager,
                         HistoryIdRegistry historyIds,
                         Stage uiStage,
                         TiledRenderState tiledState,
                         PhysicsSelectionService physicsSelectionService,
                         PhysicsSelectionReconciler physicsSelectionReconciler,
                         SpatialBlockSelectionService spatialBlockSelectionService,
                         SpatialTileSelectionService spatialTileSelectionService,
                         PolygonDrawSession polygonDrawSession) {
        this.worldCam = worldCam;
        this.coordSpaces = coordSpaces;
        this.inputState = inputState;
        this.ctx = new InputManipulationContext();
        this.historyManager = historyManager;
        this.historyIds = historyIds;
        this.uiStage = uiStage;
        this.tiledState = tiledState;
        this.physicsSelectionService = physicsSelectionService;
        this.physicsSelectionReconciler = physicsSelectionReconciler;
        this.spatialBlockSelectionService = spatialBlockSelectionService;
        this.spatialTileSelectionService = spatialTileSelectionService;
        this.polygonDrawSession = polygonDrawSession;
        EventFlow.i().subscribe(EventFlow.FixtureSelectionCleared.class,
                event -> clearFixtureEditingState());
    }

    private void clearFixtureEditingState() {
        cancelFixtureResize();
        clearFixtureMoveState();
        clearBoxResizeState();
        clearCircleResizeState();
        clearPolygonVertexMoveState();
        clearHoveredPolygonVertex();
        if (polygonDrawSession != null && polygonDrawSession.isActive()) {
            polygonDrawSession.cancel();
        }
    }

    public void setSelectionService(SelectionService selectionService) {
        this.selectionService = selectionService;
    }

    public void setLayerService(LayerService layerService) {
        this.layerService = layerService;
    }

    public void setPhysicsService(PhysicsService physicsService) {
        this.physicsService = physicsService;
        this.fixturePickingService = new PhysicsFixturePickingService(world, physicsService);
    }

    public void setDisplayOffsetResolver(StudioDisplayOffsetResolver displayOffsetResolver) {
        this.displayOffsetResolver = displayOffsetResolver;
    }

    @Override
    protected void initialize() {
        lightValueGesture = new LightValueGesture(world, historyManager);
        gameObjectHierarchy = world.getSystem(GameObjectHierarchySystem.class);
        gameObjectGizmoGeometry = new GameObjectGizmoGeometry(world);
        resolvedPhysicsPose = new ResolvedPhysicsPose(world);
        selectableObbSubscription = world.getAspectSubscriptionManager().get(
                Aspect.all(OrientedBoundsComponent.class, VisibilityComponent.class)
                        .exclude(PointLightComponent.class, ConeLightComponent.class,
                                ParticleEmitterComponent.class)
        );
        particleSubscription = world.getAspectSubscriptionManager().get(
                Aspect.all(ParticleEmitterComponent.class, TransformComponent.class,
                        VisibilityComponent.class)
        );
    }

    @Override
    protected void processSystem() {
        if (resizingFixtureBefore != null && (!isFixtureResizeTargetCurrent()
                || Gdx.input.isKeyJustPressed(Input.Keys.ESCAPE))) {
            cancelFixtureResize();
            clearHoverState();
            inputState.clearAll();
        }
        if (gizmoSystem != null) {
            gizmoSystem.prepareAltitudeHandle();
        }
        if (DragContext.get().active()) {
            if (lightValueGesture.active() || lightValueCursor) {
                cancelLightValueGesture();
            }
            clearHoverState();
            return;
        }
        if (lightValueGesture.active()) {
            processLightValueGesture();
            return;
        }
        hoveredValueEntity = -1;
        hoveredValueProperty = null;
        if (lightRadiusDragActive && (!isLightEntity(lightRadiusEntityId)
                || !isSelectableInViewport(lightRadiusEntityId)
                || selectionService.getSelectionSet().size != 1
                || !selectionService.getSelectionSet().contains(lightRadiusEntityId)
                || isTiledModeActive() || isSpatialBlockModeActive()
                || Gdx.input.isKeyJustPressed(Input.Keys.ESCAPE))) {
            cancelLightRadiusDrag();
            return;
        }
        if ((movingSpatialBlockActive || resizingSpatialBlockActive) &&
                (!spatialBlockSelectionService.isEditingActive()
                        || !isSelectableInViewport(spatialBlockSelectionService.getEditingMapEntityId())
                        || !spatialBlockSelectionService.wallEditSession().isActive()
                        || spatialBlockSelectionService.getEditingMapEntityId() !=
                        (movingSpatialBlockActive ? movingSpatialBlockLayerEid : resizingSpatialBlockLayerEid))) {
            spatialBlockSelectionService.wallEditSession().cancel();
            clearSpatialBlockMoveState();
            clearSpatialBlockResizeState();
            spatialPointer.release();
            inputState.clearAll();
        }
        readMouseWorld(tmpMouseWorld);
        float mx = tmpMouseWorld.x;
        float my = tmpMouseWorld.y;

        CornerProfileEditSession corner = spatialBlockSelectionService.cornerProfile();
        if (corner.active()) {
            clearHoverState();
            if (!spatialBlockSelectionService.isEditingActive()
                    || !isSelectableInViewport(spatialBlockSelectionService.getEditingMapEntityId())
                    || spatialBlockSelectionService.getEditingMapEntityId() != corner.target().mapId()) {
                corner.close();
            } else {
                corner.synchronize();
                if (Gdx.input.isKeyJustPressed(Input.Keys.ESCAPE)) {
                    if (corner.dragging()) corner.cancelGesture();
                    else exitCornerProfile();
                    inputState.clearAll();
                    showLightValueHint(null);
                    return;
                }
                if (corner.active()) {
                    // InputState coalesces native motion events; compile at most the latest position per frame.
                    if (corner.dragging()) {
                        boolean released = inputState.leftJustReleased();
                        if (inputState.isLeftDown() || released) corner.drag(mx, my);
                        if (released || !inputState.isLeftDown()) corner.release();
                    }
                    corner.hover(mx, my, coordSpaces.pixelsToWorld(8));
                    showLightValueHint(corner.reason());
                    return;
                }
            }
        }

        boolean leftPressed = inputState.leftJustPressed();
        boolean leftDown = inputState.isLeftDown();
        boolean leftReleased = inputState.leftJustReleased();

        boolean tiledTranslation = isTiledTranslationCaptured();
        if (tiledTranslation && (Gdx.input.isKeyJustPressed(Input.Keys.ESCAPE)
                || !selectionService.isOnlySelected(lastPressHit)
                    && selectionService.getTiledMapEditingTargetEntityId() != lastPressHit
                || !isSelectableInViewport(lastPressHit)
                || !leftDown && !leftReleased)) {
            cancelTiledTranslationGesture();
            return;
        }

        if (!tiledTranslation && tiledObjectEditor != null && tiledObjectEditor.process(mx, my, coordSpaces.worldUnitsPerPixel(),
                leftPressed && !inputState.isCtrl() && !inputState.isShift(), leftDown, leftReleased,
                Gdx.input.isKeyJustPressed(Input.Keys.ESCAPE), Gdx.input.isKeyJustPressed(Input.Keys.BACKSPACE),
                isPointerOverUI())) {
            clearHoverState();
            cancelLassoIfNeeded();
            selectionService.clearHoveredEntity();
            resetPressState();
            return;
        }
        if (movingPolygonVertexActive && (historyManager.getMutationRevision() != polygonVertexHistoryRevision
                || Gdx.input.isKeyJustPressed(Input.Keys.ESCAPE)
                || !isExplicitPhysicsEditMode()
                || physicsSelectionService.getFocusedBodyEid() != movingPolygonVertexBodyEid
                || physicsSelectionService.getSelectedPhysicsShapeId() != movingPolygonVertexFixtureId)) {
            clearPolygonVertexMoveState();
            resetPressState();
            return;
        }
        if (processPolygonDrawMode(mx, my, leftPressed)) {
            clearHoverState();
            showLightValueHint(null);
            updateCursorForHover(
                    InputManipulationContext.Handle.NONE,
                    false,
                    ctx.mode(),
                    InputManipulationContext.Handle.NONE
            );
            return;
        }

        if (selectionService != null
                && selectionService.isQuadEditMode()
                && Gdx.input.isKeyJustPressed(Input.Keys.ESCAPE)) {
            cancelQuadVertexMove();
            selectionService.exitQuadEdit();
            resetPressState();
            return;
        }

        if (movingQuadVertexActive && !isValidQuadVertexInteraction()) {
            cancelQuadVertexMove();
        }

        if (isPointerOverUI() && !tiledTranslation && !movingSpatialBlockActive && !resizingSpatialBlockActive
                && !lightRadiusDragActive && !ctx.isDragging() && !translatingActive
                && !resizingCircleActive && !resizingBoxActive && !movingFixtureActive
                && !jointAnchorDragActive && !movingPolygonVertexActive && !movingQuadVertexActive) {
            showLightValueHint(null);
            cancelLassoIfNeeded();
            if (selectionService != null) selectionService.clearHoveredEntity();
            if (spatialBlockSelectionService != null) spatialBlockSelectionService.clearHover();
            if (spatialTileSelectionService != null) spatialTileSelectionService.clearHover();
            clearHoverState();
            return;
        }


        if (isSpatialBlockModeActive()) {
            clearPhysicsHover();
            clearHoveredPolygonVertex();
            hoveredQuadVertexIndex = -1;
            ctx.setHovered(InputManipulationContext.Handle.NONE);
            showLightValueHint(null);
            cancelLassoIfNeeded();
            if (selectionService != null) selectionService.clearHoveredEntity();
            if (processSpatialEscape()) {
                updateCursorForHover(
                        InputManipulationContext.Handle.NONE,
                        false,
                        InputManipulationContext.Mode.IDLE,
                        InputManipulationContext.Handle.NONE
                );
                return;
            }
            int spatialHandle = processSpatialBlockMode(mx, my, leftPressed, leftDown, leftReleased);
            InputManipulationContext.Handle cursorHandle = spatialBlockCursorHandle(
                    resizingSpatialBlockActive ? resizingSpatialBlockHandle : spatialHandle
            );
            ctx.setHovered(cursorHandle);
            updateCursorForHover(
                    cursorHandle,
                    resizingSpatialBlockActive,
                    resizingSpatialBlockActive ? InputManipulationContext.Mode.HANDLE_RESIZE : InputManipulationContext.Mode.IDLE,
                    cursorHandle
            );
            return;
        }

        if (isTiledModeActive() && !tiledTranslation) {
            clearHoverState();
            showLightValueHint(null);
            cancelLassoIfNeeded();
            if (selectionService != null) selectionService.clearHoveredEntity();
            updateCursorForHover(
                    InputManipulationContext.Handle.NONE,
                    false,
                    ctx.mode(),
                    InputManipulationContext.Handle.NONE
            );
            return;
        }

        if (lightRadiusDragActive) {
            onLightRadiusDragging(mx, my, leftDown, leftReleased);
            return;
        }

        IntArray currentSel = selectionService.getSelectionSnapshot();
        if (tiledTranslation && currentSel.size == 0) {
            currentSel.add(lastPressHit);
        }
        IntArray viewportSel = filterSelectableInViewport(currentSel);

        syncPhysicsSelectionState();

        boolean physicsEditMode = isExplicitPhysicsEditMode();
        boolean singleSel = viewportSel.size == 1;
        if (singleSel && !ctx.isDragging() && !translatingActive && !lassoActive
                && (!leftDown || leftPressed) && !leftReleased
                && hoverLightingValue(mx, my, viewportSel.first(), leftPressed)) {
            lastPressHit = null;
            return;
        }
        showLightValueHint(null);
        if (leftPressed && singleSel && tryBeginLightRadiusDrag(mx, my, viewportSel.get(0))) {
            lastPressHit = null;
            return;
        }
        if (singleSel && mConeLight.has(viewportSel.first())) {
            int e = viewportSel.first();
            computeLightRadiusAnchorWorld(e, mT.get(e), tmpLightAnchor);
            float half = coordSpaces.pixelsToWorld(LIGHT_ICON_SIZE_PX * .5f + LIGHT_PICK_TOL_PX);
            if (HandleHelper.insideSquare(mx, my, tmpLightAnchor.x, tmpLightAnchor.y, half))
                showLightValueHint("Cone axis section (Z: " + formatLightValue(readLightHeight(e)) + ")");
        }

        InputManipulationContext.Handle hovered = resolveHoveredHandle(mx, my, viewportSel);

        ctx.setHovered(hovered);
        updateHoveredPhysics(mx, my, hovered, viewportSel);
        updateHoveredEntity(mx, my, hovered, viewportSel, physicsEditMode);
        updateCursorForHover(hovered, ctx.isDragging(), ctx.mode(), ctx.activeHandle());

        if (leftPressed) {
            onLeftPress(mx, my, hovered, viewportSel);
        }

        if (movingQuadVertexActive) {
            if (leftDown) {
                onQuadVertexDragging(mx, my);
            }
            if (leftReleased) {
                onQuadVertexReleased();
                resetPressState();
            }
            return;
        }

        if (movingPolygonVertexActive) {
            if (leftDown) {
                onPolygonVertexDragging(mx, my);
            }
            if (leftReleased) {
                onPolygonVertexReleased();
                resetPressState();
            }
            return;
        }
        if (jointAnchorDragActive) {
            if (leftDown) {
                onJointAnchorDragging(mx, my);
            }
            if (leftReleased) {
                onJointAnchorDragReleased();
                resetPressState();
            }
            return;
        }

        if (resizingBoxActive) {
            if (leftDown) {
                onBoxResizeDragging(mx, my);
            }
            if (leftReleased) {
                onBoxResizeReleased();
                resetPressState();
            }
            return;
        }
        if (resizingCircleActive) {
            if (leftDown) onCircleResizeDragging(mx, my);
            if (leftReleased) {
                onCircleResizeReleased();
                resetPressState();
            }
            return;
        }

        if (movingFixtureActive) {
            if (leftDown) {
                onFixtureMoveDragging(mx, my);
            }
            if (leftReleased) {
                onFixtureMoveReleased();
                resetPressState();
            }
            return;
        }

        if (ctx.isDragging()) {
            onGizmoDragging(mx, my, singleSel ? viewportSel.get(0) : -1, leftReleased);
            return;
        }

        if (leftDown && lassoActive) {
            onLassoDragging(mx, my);
        }

        boolean didMoveThisRelease = false;
        if (leftDown || leftReleased && tiledTranslation) {
            didMoveThisRelease = onFreeMoveDragging(mx, my, viewportSel);
        }
        if (leftReleased) {
            didMoveThisRelease |= onFreeMoveReleased(viewportSel);
        }

        if (leftReleased && lassoActive) {
            onLassoReleased();
            resetPressState();
            return;
        }

        if (leftReleased && !didMoveThisRelease && !lastPressOnHandle) {
            onClickReleased();
        }

        if (leftReleased) {
            resetPressState();
        }
    }

    private boolean isPointerOverUI() {
        if (uiStage == null) return false;

        tmpUi.set(Gdx.input.getX(), Gdx.input.getY());
        uiStage.screenToStageCoordinates(tmpUi);

        Actor hit = uiStage.hit(tmpUi.x, tmpUi.y, true);

        return hit != null && hit != uiStage.getRoot();
    }

    private boolean isTiledModeActive() {
        return selectionService != null
                && selectionService.isTiledMapEditingTargetActive();
    }

    /**
     * Capture the initial point in Scene2D, before motion events can coalesce into the next frame.
     */
    public boolean tiledPointerDown(float worldX, float worldY) {
        if (inputState.isCtrl() || inputState.isShift()) {
            return false;
        }
        if (!isExplicitPhysicsEditMode() && !isSpatialBlockModeActive() && selectionService != null) {
            IntArray selected = selectionService.getSelectionSnapshot();
            if (selected.size == 0 && selectionService.isTiledMapEditingTargetActive()) {
                selected.add(selectionService.getTiledMapEditingTargetEntityId());
            }
            if (selected.size == 1 && TiledEntityRole.of(world, selected.first()).translationOnly()
                    && findSelectedGameObjectHit(selected, worldX, worldY) != null) {
                // Reuse the ordinary move capture, before tile tools can consume this press.
                onLeftPress(worldX, worldY, InputManipulationContext.Handle.NONE, selected);
                deferredGameObjectChildClick = null;
                inputState.leftJustPressed();
                return true;
            }
        }
        if (tiledObjectEditor != null && tiledObjectEditor.process(worldX, worldY,
                coordSpaces.worldUnitsPerPixel(), true, true, false, false, false, false)) {
            inputState.leftJustPressed();
            resetPressState();
            return true;
        }
        return false;
    }

    public boolean isTiledTranslationCaptured() {
        return pressStartedOnSelection && lastPressHit != null
                && TiledEntityRole.of(world, lastPressHit).translationOnly();
    }

    public void cancelTiledTranslationGesture() {
        if (!isTiledTranslationCaptured()) {
            return;
        }
        for (int i = 0; i < gizmoHistoryIds.size; i++) {
            long id = gizmoHistoryIds.get(i);
            TransformComponent pose = findTransformByHistoryId(id);
            if (pose != null) {
                gizmoBefore.get(i).applyTo(pose);
                int entity = historyIds.entityOfHistoryId(id);
                if (dirty != null) {
                    dirty.geometry(entity, GeometryDirty.POSITION);
                }
                EventFlow.i().publish(new EventFlow.EntityChanged(entity, TransformOp.MOVE, MY_TAG));
            }
        }
        gizmoHistoryIds.clear();
        gizmoBefore.clear();
        translatingActive = false;
        resetPressState();
        inputState.clearAll();
    }

    public boolean cornerProfilePointerDown(float worldX, float worldY) {
        CornerProfileEditSession corner = spatialBlockSelectionService.cornerProfile();
        if (!corner.active() || !corner.dragging() && corner.pickVertex(worldX, worldY, coordSpaces.pixelsToWorld(8)) < 0) {
            corner.close();
            if (!spatialBlockSelectionService.isEditingActive() || inputState.isCtrl() || gizmoSystem == null)
                return false;
            int map = spatialBlockSelectionService.getEditingMapEntityId();
            CornerProfileEditSession.Target target = gizmoSystem.cornerOverview().pickHandle(
                    map, worldX, worldY, coordSpaces.pixelsToWorld(8), tiledState);
            if (target == null) {
                target = gizmoSystem.cornerOverview().pickBody(map, worldX, worldY, tiledState);
            }
            // Leave the press untouched so normal volume selection handles this very click.
            if (target == null) return false;
            CornerProfileEditSession candidate = new CornerProfileEditSession();
            if (candidate.inspect(world, tiledState, historyManager, target) != null || !candidate.openExisting())
                return false;
            selectionService.clearSelection();
            physicsSelectionService.clear();
            if (spatialTileSelectionService != null) spatialTileSelectionService.clear();
            spatialBlockSelectionService.selectBlock(target.mapId(), target.blockId());
            spatialBlockSelectionService.setCornerProfile(candidate);
            corner = candidate;
        }
        corner.synchronize();
        if (!corner.active()) return false;
        int vertex = corner.pickVertex(worldX, worldY, coordSpaces.pixelsToWorld(8));
        if (vertex >= 0) corner.press(vertex, worldX, worldY);
        inputState.leftJustPressed();
        return true;
    }

    public void exitCornerProfile() {
        spatialBlockSelectionService.cornerProfile().close();
        inputState.clearAll();
        showLightValueHint(null);
    }

    public CornerProfileEditSession inspectCornerAt(float x, float y) {
        int mapId = spatialBlockSelectionService.getEditingMapEntityId();
        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).getSafe(mapId, null);
        SpatialCellPicker.Result cell = new SpatialCellPicker.Result();
        CornerProfileEditSession.Target target = null;
        if (tiled != null && SpatialCellPicker.pickTopmostVisibleOccupiedSprite(tiled.data, tiledState, x, y, cell))
            target = new CornerProfileEditSession.Target(mapId, cell.gx, cell.gy, tiled.data.getTile(cell.gx, cell.gy), spatialBlockSelectionService.getSelectedBlockId());
        CornerProfileEditSession edit = new CornerProfileEditSession();
        edit.inspect(world, tiledState, historyManager, target);
        return edit;
    }

    private boolean isSpatialBlockModeActive() {
        return spatialBlockSelectionService != null && spatialBlockSelectionService.isEditingActive();
    }

    private int processSpatialBlockMode(float mx,
                                        float my,
                                        boolean leftPressed,
                                        boolean leftDown,
                                        boolean leftReleased) {
        int layerEntityId = spatialBlockSelectionService.getEditingMapEntityId();

        if (!isSelectableInViewport(layerEntityId)) {
            if (spatialTileSelectionActive) {
                spatialTileSelectionActive = false;
                spatialTileSelectionService.clear();
            }
            spatialBlockSelectionService.clearHover();
            spatialPointer.release();
            return SpatialBlockHandle.NONE;
        }

        if (resizingSpatialBlockActive) {
            if (leftDown) {
                onSpatialBlockResizeDragging(mx, my);
            }
            if (leftReleased || !leftDown) {
                onSpatialBlockResizeReleased();
                spatialPointer.release();
            }
            return resizingSpatialBlockHandle;
        }

        if (movingSpatialBlockActive) {
            if (leftDown) {
                onSpatialBlockMoveDragging(mx, my);
            }
            if (leftReleased || !leftDown) {
                onSpatialBlockMoveReleased();
                spatialPointer.release();
            }
            return SpatialBlockHandle.NONE;
        }

        if (spatialTileSelectionActive) {
            if (leftDown) {
                updateSpatialTileSelection(layerEntityId, mx, my);
            }
            if (leftReleased || !leftDown) {
                finishSpatialTileSelection();
                spatialPointer.release();
            }
            return SpatialBlockHandle.NONE;
        }

        SpatialPointerTarget target = resolveSpatialPointerTarget(layerEntityId, mx, my);
        int hoveredHandle = target.handle;
        spatialPointer.hover(target.type);
        spatialBlockSelectionService.setHoveredBlock(target.blockId);
        if (target.type == SpatialPointerInteraction.Target.SELECTED_HANDLE) {
            spatialBlockSelectionService.setHoveredHandle(
                    spatialBlockResizeHandle(target.handle),
                    target.handle == SpatialBlockHandle.HEIGHT);
        } else {
            spatialBlockSelectionService.clearHoveredHandle();
        }
        if (spatialTileSelectionService != null) {
            if (target.type == SpatialPointerInteraction.Target.OCCUPIED_TILE && !leftDown) {
                spatialTileSelectionService.setHover(layerEntityId, target.gx, target.gy);
            } else {
                spatialTileSelectionService.clearHover();
            }
        }

        if (leftPressed) {
            if (SpatialPointerInteraction.clearsWallSelection(target.type)) {
                spatialBlockSelectionService.clearSelectionOnly();
            }
            spatialPressWorld.set(mx, my);
            spatialPointer.press(target.type, Gdx.input.getX(), Gdx.input.getY());
            pressedSpatialBlockId = target.blockId;
            pressedSpatialHandle = target.handle;
            pressedSpatialGx = target.gx;
            pressedSpatialGy = target.gy;
            if (target.blockId > 0) {
                selectionService.clearSelection();
                physicsSelectionService.clear();
                if (spatialTileSelectionService != null) spatialTileSelectionService.clear();
                if (inputState.isCtrl()) spatialBlockSelectionService.toggleBlock(layerEntityId, target.blockId);
                else spatialBlockSelectionService.selectBlock(layerEntityId, target.blockId);
            }
        }

        if (leftDown && !inputState.isCtrl()
                && spatialPointer.crossedDragThreshold(Gdx.input.getX(), Gdx.input.getY())) {
            if (spatialBlockSelectionService.selectedBlockCount() == 1
                    && spatialPointer.target() == SpatialPointerInteraction.Target.SELECTED_HANDLE) {
                // The press already cleared other selections before publishing the spatial target.
                // Clearing again here would redirect the inspector to the empty entity selection.
                beginSpatialBlockResize(layerEntityId, pressedSpatialBlockId, pressedSpatialHandle, spatialPressWorld.x, spatialPressWorld.y);
                if (resizingSpatialBlockActive) onSpatialBlockResizeDragging(mx, my);
                if (resizingSpatialBlockActive) spatialPointer.beginResize();
            } else if (spatialBlockSelectionService.selectedBlockCount() == 1
                    && spatialPointer.target() == SpatialPointerInteraction.Target.SELECTED_FOOTPRINT) {
                beginSpatialBlockMove(layerEntityId, pressedSpatialBlockId, spatialPressWorld.x, spatialPressWorld.y);
                if (movingSpatialBlockActive) onSpatialBlockMoveDragging(mx, my);
                if (movingSpatialBlockActive) {
                    spatialPointer.beginMove(spatialBlockSelectionService.wallEditSession().isSlidingAttachedWall());
                }
            } else if (spatialPointer.target() == SpatialPointerInteraction.Target.OCCUPIED_TILE) {
                beginSpatialTileSelection(layerEntityId, pressedSpatialGx, pressedSpatialGy, mx, my);
                if (spatialTileSelectionActive) spatialPointer.beginCreation();
            }
        }

        if (leftReleased) {
            spatialPointer.release();
            pressedSpatialBlockId = SpatialBlockSelectionService.NO_BLOCK;
            pressedSpatialHandle = SpatialBlockHandle.NONE;
        }
        return hoveredHandle;
    }

    private boolean processSpatialEscape() {
        if (!Gdx.input.isKeyJustPressed(Input.Keys.ESCAPE)) return false;
        if (uiStage != null && uiStage.getKeyboardFocus() != null) return false;
        if (resizingSpatialBlockActive) {
            spatialBlockSelectionService.wallEditSession().cancel();
            clearSpatialBlockResizeState();
        } else if (movingSpatialBlockActive) {
            spatialBlockSelectionService.wallEditSession().cancel();
            clearSpatialBlockMoveState();
        } else if (spatialTileSelectionActive) {
            spatialTileSelectionActive = false;
            if (spatialTileSelectionService != null) spatialTileSelectionService.clear();
        } else {
            spatialBlockSelectionService.clearSelectionOnly();
        }
        spatialPointer.release();
        inputState.clearAll();
        pressedSpatialBlockId = SpatialBlockSelectionService.NO_BLOCK;
        pressedSpatialHandle = SpatialBlockHandle.NONE;
        return true;
    }

    private SpatialPointerTarget resolveSpatialPointerTarget(int layerEntityId, float mx, float my) {
        boolean cornerShown = spatialBlockSelectionService.cornerProfile().active();
        // Do not leave invisible rectangular handles active underneath the displayed profile.
        int handle = cornerShown ? SpatialBlockHandle.NONE : detectSelectedSpatialBlockTopHandle(layerEntityId, mx, my);
        if (handle != SpatialBlockHandle.NONE) {
            return SpatialPointerTarget.handle(spatialBlockSelectionService.getSelectedBlockId(), handle);
        }
        SpatialBlockData selected = findSpatialBlock(layerEntityId, spatialBlockSelectionService.getSelectedBlockId());
        TiledLayerComponent tiled = mTiledLayer.getSafe(layerEntityId, null);
        if (!cornerShown && selected != null && tiled != null && tiled.data != null
                && SpatialBlockPicking.containsBase(tiled.data, selected, mx, my, tmpFixtureBoxWorldCorners)) {
            return SpatialPointerTarget.wall(SpatialPointerInteraction.Target.SELECTED_FOOTPRINT, selected.id);
        }
        SpatialBlockHit wall = findTopmostSpatialBlockHit(layerEntityId, mx, my);
        if (wall != null) {
            return SpatialPointerTarget.wall(wall.blockId == spatialBlockSelectionService.getSelectedBlockId()
                    ? SpatialPointerInteraction.Target.SELECTED_WALL
                    : SpatialPointerInteraction.Target.OTHER_WALL, wall.blockId);
        }
        if (tiled != null && tiled.data != null
                && SpatialCellPicker.pickForSpatialSelection(tiled.data, tiledState, mx, my, spatialCell)
                && tiled.data.getTile(spatialCell.gx, spatialCell.gy) > 0) {
            return SpatialPointerTarget.tile(spatialCell.gx, spatialCell.gy);
        }
        return SpatialPointerTarget.none();
    }

    private void beginSpatialTileSelection(int layerEntityId, int gx, int gy, float mx, float my) {
        if (spatialTileSelectionService == null) return;
        TiledLayerComponent tiled = mTiledLayer.getSafe(layerEntityId, null);
        if (tiled == null || tiled.data == null || tiled.data.getTile(gx, gy) <= 0) return;

        selectionService.clearSelection();
        physicsSelectionService.clear();
        spatialTileSelectionService.beginDrag(layerEntityId, gx, gy);
        spatialCreationStartTileX = tiled.data.projectWorldToTileX(mx, my);
        spatialCreationStartTileY = tiled.data.projectWorldToTileY(mx, my);
        spatialTileSelectionActive = true;
    }

    private static final class SpatialPointerTarget {
        final SpatialPointerInteraction.Target type;
        final int blockId;
        final int handle;
        final int gx;
        final int gy;

        private SpatialPointerTarget(SpatialPointerInteraction.Target type, int blockId, int handle, int gx, int gy) {
            this.type = type;
            this.blockId = blockId;
            this.handle = handle;
            this.gx = gx;
            this.gy = gy;
        }

        static SpatialPointerTarget none() {
            return new SpatialPointerTarget(SpatialPointerInteraction.Target.NONE, -1, -1, 0, 0);
        }

        static SpatialPointerTarget handle(int blockId, int handle) {
            return new SpatialPointerTarget(SpatialPointerInteraction.Target.SELECTED_HANDLE, blockId, handle, 0, 0);
        }

        static SpatialPointerTarget wall(SpatialPointerInteraction.Target type, int blockId) {
            return new SpatialPointerTarget(type, blockId, -1, 0, 0);
        }

        static SpatialPointerTarget tile(int gx, int gy) {
            return new SpatialPointerTarget(SpatialPointerInteraction.Target.OCCUPIED_TILE, -1, -1, gx, gy);
        }
    }

    private void updateSpatialTileSelection(int layerEntityId, float mx, float my) {
        if (spatialTileSelectionService == null) return;
        TiledLayerComponent tiled = mTiledLayer.getSafe(layerEntityId, null);
        if (tiled == null || tiled.data == null) return;

        if (SpatialCellPicker.pickForSpatialSelection(tiled.data, tiledState, mx, my, spatialCell)) {
            spatialTileSelectionService.updateDrag(spatialCell.gx, spatialCell.gy);
            spatialTileSelectionService.updateGesture(
                    tiled.data.projectWorldToTileX(mx, my) - spatialCreationStartTileX,
                    tiled.data.projectWorldToTileY(mx, my) - spatialCreationStartTileY);
        } else {
            spatialTileSelectionService.updateDragOutsideMap();
        }
    }

    private void finishSpatialTileSelection() {
        spatialTileSelectionActive = false;
        if (spatialTileSelectionService != null) {
            spatialTileSelectionService.finishDrag();
            SpatialWallCreationService.executeSelectedRectangle(
                    world, historyManager, spatialBlockSelectionService, spatialTileSelectionService);
        }
    }

    private static InputManipulationContext.Handle spatialBlockCursorHandle(int handle) {
        return switch (handle) {
            case SpatialBlockHandle.TOP -> InputManipulationContext.Handle.N;
            case SpatialBlockHandle.RIGHT -> InputManipulationContext.Handle.E;
            case SpatialBlockHandle.BOTTOM -> InputManipulationContext.Handle.S;
            case SpatialBlockHandle.LEFT -> InputManipulationContext.Handle.W;
            case SpatialBlockHandle.TOP_CORNER -> InputManipulationContext.Handle.NW;
            case SpatialBlockHandle.RIGHT_CORNER -> InputManipulationContext.Handle.NE;
            case SpatialBlockHandle.BOTTOM_CORNER -> InputManipulationContext.Handle.SE;
            case SpatialBlockHandle.LEFT_CORNER -> InputManipulationContext.Handle.SW;
            case SpatialBlockHandle.HEIGHT -> InputManipulationContext.Handle.N;
            default -> InputManipulationContext.Handle.NONE;
        };
    }

    private void beginSpatialBlockMove(int layerEntityId, int blockId, float mx, float my) {
        SpatialBlockData block = findSpatialBlock(layerEntityId, blockId);
        if (block == null) return;
        TiledLayerComponent tiled = mTiledLayer.getSafe(layerEntityId, null);
        SpatialBlocksComponent blocks = mSpatialBlocks.getSafe(layerEntityId, null);
        if (tiled == null || tiled.data == null
                || !spatialBlockSelectionService.wallEditSession().begin(
                layerEntityId, blockId, blocks, tiled.data)) return;
        if (!spatialBlockSelectionService.wallEditSession().canMove()) {
            spatialBlockSelectionService.wallEditSession().cancel();
            return;
        }
        configureSpatialGesture(tiled);
        movingSpatialBlockActive = true;
        movingSpatialBlockLayerEid = layerEntityId;
        movingSpatialBlockId = blockId;
        movingSpatialBlockStartTileX = tiled.data.projectWorldToTileX(mx, my);
        movingSpatialBlockStartTileY = tiled.data.projectWorldToTileY(mx, my);
        spatialBlockSelectionService.setEditPreview(true);
        oldDrag.set(mx, my);
    }

    private void beginSpatialBlockResize(int layerEntityId, int blockId, int handle, float mx, float my) {
        SpatialBlockData block = findSpatialBlock(layerEntityId, blockId);
        if (block == null || handle == SpatialBlockHandle.NONE) return;
        TiledLayerComponent tiled = mTiledLayer.getSafe(layerEntityId, null);
        SpatialBlocksComponent blocks = mSpatialBlocks.getSafe(layerEntityId, null);
        if (tiled == null || tiled.data == null
                || !spatialBlockSelectionService.wallEditSession().begin(
                layerEntityId, blockId, blocks, tiled.data)) return;
        SpatialBlockInteractiveEditSupport.ResizeHandle resizeHandle = spatialBlockResizeHandle(handle);
        if (handle != SpatialBlockHandle.HEIGHT
                && !spatialBlockSelectionService.wallEditSession().isHandleEnabled(resizeHandle)) {
            spatialBlockSelectionService.wallEditSession().cancel();
            return;
        }
        configureSpatialGesture(tiled);
        resizingSpatialBlockActive = true;
        resizingSpatialBlockLayerEid = layerEntityId;
        resizingSpatialBlockId = blockId;
        resizingSpatialBlockHandle = handle;
        spatialBlockSelectionService.setEditPreview(true);
        ctx.beginResize(spatialBlockCursorHandle(handle), mx, my, block.width, block.depth);
        oldDrag.set(mx, my);
    }

    private void onSpatialBlockMoveDragging(float mx, float my) {
        TiledLayerComponent tiled = mTiledLayer.getSafe(movingSpatialBlockLayerEid, null);
        if (tiled == null || tiled.data == null) return;

        float afterTileX = tiled.data.projectWorldToTileX(mx, my);
        float afterTileY = tiled.data.projectWorldToTileY(mx, my);

        spatialBlockSelectionService.wallEditSession().updateMove(
                afterTileX - movingSpatialBlockStartTileX,
                afterTileY - movingSpatialBlockStartTileY);
        spatialBlockSelectionService.setEditPreview(
                spatialBlockSelectionService.wallEditSession().isCandidateValid());
        updateSpatialGestureHint();
        oldDrag.set(mx, my);
    }

    private void onSpatialBlockMoveReleased() {
        spatialBlockSelectionService.wallEditSession().commit(
                world, historyManager, spatialBlockSelectionService);
        showSpatialCommitRefusal();
        clearSpatialBlockMoveState();
    }

    private void onSpatialBlockResizeDragging(float mx, float my) {
        TiledLayerComponent tiled = mTiledLayer.getSafe(resizingSpatialBlockLayerEid, null);
        SpatialBlockData preview = spatialBlockSelectionService.wallEditSession().candidate();
        if (preview == null || tiled == null || tiled.data == null) return;

        float heightDelta = my - oldDrag.y;

        if (resizingSpatialBlockHandle == SpatialBlockHandle.HEIGHT) {
            spatialBlockSelectionService.wallEditSession().updateHeight(
                    Math.max(0f, preview.height + heightDelta));
            spatialBlockSelectionService.setEditPreview(
                    spatialBlockSelectionService.wallEditSession().isCandidateValid());
            oldDrag.set(mx, my);
            return;
        }

        SpatialBlockProjection.footprintWorldToTileLocal(
                tiled.data,
                mx,
                my,
                preview.altitude,
                tmpA
        );
        SpatialBlockInteractiveEditSupport.ResizeHandle handle = spatialBlockResizeHandle(resizingSpatialBlockHandle);
        spatialBlockSelectionService.wallEditSession().updateResize(handle, tmpA.x, tmpA.y);
        spatialBlockSelectionService.setEditPreview(
                spatialBlockSelectionService.wallEditSession().isCandidateValid());

        updateSpatialGestureHint();
        oldDrag.set(mx, my);
    }

    private static SpatialBlockInteractiveEditSupport.ResizeHandle spatialBlockResizeHandle(int handle) {
        return switch (handle) {
            case SpatialBlockHandle.TOP -> SpatialBlockInteractiveEditSupport.ResizeHandle.MIN_Y;
            case SpatialBlockHandle.RIGHT -> SpatialBlockInteractiveEditSupport.ResizeHandle.MAX_X;
            case SpatialBlockHandle.BOTTOM -> SpatialBlockInteractiveEditSupport.ResizeHandle.MAX_Y;
            case SpatialBlockHandle.LEFT -> SpatialBlockInteractiveEditSupport.ResizeHandle.MIN_X;
            case SpatialBlockHandle.TOP_CORNER -> SpatialBlockInteractiveEditSupport.ResizeHandle.MIN_X_MIN_Y;
            case SpatialBlockHandle.RIGHT_CORNER -> SpatialBlockInteractiveEditSupport.ResizeHandle.MAX_X_MIN_Y;
            case SpatialBlockHandle.BOTTOM_CORNER -> SpatialBlockInteractiveEditSupport.ResizeHandle.MAX_X_MAX_Y;
            case SpatialBlockHandle.LEFT_CORNER -> SpatialBlockInteractiveEditSupport.ResizeHandle.MIN_X_MAX_Y;
            default -> null;
        };
    }

    private void onSpatialBlockResizeReleased() {
        spatialBlockSelectionService.wallEditSession().commit(
                world, historyManager, spatialBlockSelectionService);
        showSpatialCommitRefusal();
        clearSpatialBlockResizeState();
    }

    private void clearSpatialBlockResizeState() {
        clearSpatialGestureHint();
        resizingSpatialBlockActive = false;
        resizingSpatialBlockLayerEid = -1;
        resizingSpatialBlockId = SpatialBlockSelectionService.NO_BLOCK;
        resizingSpatialBlockHandle = SpatialBlockHandle.NONE;
        spatialBlockSelectionService.clearEditPreview();
        ctx.end();
    }

    private void clearSpatialBlockMoveState() {
        clearSpatialGestureHint();
        movingSpatialBlockActive = false;
        movingSpatialBlockLayerEid = -1;
        movingSpatialBlockId = SpatialBlockSelectionService.NO_BLOCK;
        movingSpatialBlockStartTileX = 0f;
        movingSpatialBlockStartTileY = 0f;
        spatialBlockSelectionService.clearEditPreview();
    }

    private void configureSpatialGesture(TiledLayerComponent tiled) {
        float[] basis = new float[6];
        tiled.data.projectSpatialPoint(0, 0, tiled.defaultTileAltitude, basis, 0);
        tiled.data.projectSpatialPoint(1, 0, tiled.defaultTileAltitude, basis, 2);
        tiled.data.projectSpatialPoint(0, 1, tiled.defaultTileAltitude, basis, 4);
        Vector2 origin = coordSpaces.worldToScreen(basis[0], basis[1], new Vector2());
        Vector2 x = coordSpaces.worldToScreen(basis[2], basis[3], new Vector2());
        Vector2 y = coordSpaces.worldToScreen(basis[4], basis[5], new Vector2());
        spatialBlockSelectionService.wallEditSession().configureGesture(tiled.defaultTileHeight,
                x.x - origin.x, x.y - origin.y, y.x - origin.x, y.y - origin.y);
    }

    private void updateSpatialGestureHint() {
        SpatialWallEditSession session = spatialBlockSelectionService.wallEditSession();
        spatialBlockSelectionService.setLinkPreview(session.gestureProposal());
        String text = session.gestureMessage();
        SpatialLinkProposal proposal = session.gestureProposal();
        if (proposal != null && proposal.valid || proposal == null && (text == null || !text.startsWith("Ambiguous")))
            text = null;
        if (text == null) {
            if (spatialGestureHint != null) spatialGestureHint.remove();
            spatialGestureHint = null;
            spatialGestureText = null;
            return;
        }
        if (uiStage == null || text.equals(spatialGestureText)) return;
        if (spatialGestureHint == null) {
            spatialGestureHint = new com.kotcrab.vis.ui.widget.VisLabel("");
            spatialGestureHint.setTouchable(com.badlogic.gdx.scenes.scene2d.Touchable.disabled);
            uiStage.addActor(spatialGestureHint);
        }
        spatialGestureText = text;
        spatialGestureHint.setText(text);
        spatialGestureHint.pack();
        spatialGestureHint.setPosition(12, Math.max(12, uiStage.getHeight() - spatialGestureHint.getHeight() - 12));
        spatialGestureHint.setColor(proposal != null && !proposal.valid ? com.badlogic.gdx.graphics.Color.RED
                : com.badlogic.gdx.graphics.Color.WHITE);
    }

    private void clearSpatialGestureHint() {
        if (spatialGestureHint != null) spatialGestureHint.remove();
        spatialGestureHint = null;
        spatialGestureText = null;
        spatialBlockSelectionService.setLinkPreview(null);
    }

    private void showSpatialCommitRefusal() {
        String message = spatialBlockSelectionService.wallEditSession().commitMessage();
        if (message != null && uiStage != null)
            games.pixscape.studio.ui.modal.Dialogs.showOKDialog(uiStage, spatialBlockSelectionService.wallEditSession().commitTitle(), message);
    }

    private SpatialBlockData findSpatialBlock(int layerEntityId, int blockId) {
        SpatialBlocksComponent component = mSpatialBlocks.getSafe(layerEntityId, null);
        if (component == null || component.blocks == null || blockId <= 0) return null;
        for (int i = 0, n = component.blocks.size; i < n; i++) {
            SpatialBlockData block = component.blocks.get(i);
            if (block != null && block.id == blockId) return block;
        }
        return null;
    }

    private SpatialBlockHit findTopmostSpatialBlockHit(int layerEntityId, float mouseX, float mouseY) {
        SpatialBlocksComponent component = mSpatialBlocks.getSafe(layerEntityId, null);
        TiledLayerComponent tiled = mTiledLayer.getSafe(layerEntityId, null);
        if (component == null || component.blocks == null || tiled == null || tiled.data == null) return null;

        int blockId = SpatialBlockPicking.find(
                component, tiled.data, spatialBlockSelectionService.getSelectedBlockId(),
                mouseX, mouseY, tmpFixtureBoxWorldCorners, tmpSpatialBlockTopCorners);
        return blockId > 0 ? new SpatialBlockHit(blockId) : null;
    }

    private int detectSelectedSpatialBlockTopHandle(int layerEntityId, float mouseX, float mouseY) {
        int selectedBlockId = spatialBlockSelectionService.getSelectedBlockId();
        if (selectedBlockId <= 0) return SpatialBlockHandle.NONE;

        SpatialBlockData block = findSpatialBlock(layerEntityId, selectedBlockId);
        TiledLayerComponent tiled = mTiledLayer.getSafe(layerEntityId, null);
        if (block == null || tiled == null || tiled.data == null) return SpatialBlockHandle.NONE;

        float[] verts = tmpFixtureBoxWorldCorners;
        SpatialBlockProjection.projectTopFootprint(tiled.data, block, verts);

        float halfWidthorld = coordSpaces.pixelsToWorld(
                GizmoDrawHelper.SHAPE_VERTEX_HANDLE_SIZE_PX * 0.5f + HOVER_TOLER_PX);

        float topCx = (verts[0] + verts[2] + verts[4] + verts[6]) * 0.25f;
        float topCy = (verts[1] + verts[3] + verts[5] + verts[7]) * 0.25f;
        if (HandleHelper.insideSquare(mouseX, mouseY, topCx, topCy, halfWidthorld)) {
            return SpatialBlockHandle.HEIGHT;
        }

        SpatialBlockProjection.projectBaseFootprint(tiled.data, block, verts);
        float bestDist2 = Float.POSITIVE_INFINITY;
        int bestHandle = SpatialBlockHandle.NONE;

        for (int i = 0; i < 4; i++) {
            float vx = verts[i * 2];
            float vy = verts[i * 2 + 1];
            if (!HandleHelper.insideSquare(mouseX, mouseY, vx, vy, halfWidthorld)) continue;
            float d2 = dst2(mouseX, mouseY, vx, vy);
            if (d2 < bestDist2) {
                bestDist2 = d2;
                bestHandle = SpatialBlockHandle.TOP_CORNER + i;
            }
        }
        if (bestHandle != SpatialBlockHandle.NONE) {
            return isSpatialBlockHandleAvailable(layerEntityId, block, tiled.data, bestHandle)
                    ? bestHandle : SpatialBlockHandle.NONE;
        }

        for (int i = 0; i < 4; i++) {
            int next = (i + 1) & 3;
            float vx = (verts[i * 2] + verts[next * 2]) * 0.5f;
            float vy = (verts[i * 2 + 1] + verts[next * 2 + 1]) * 0.5f;
            if (!HandleHelper.insideSquare(mouseX, mouseY, vx, vy, halfWidthorld)) continue;

            float d2 = dst2(mouseX, mouseY, vx, vy);
            if (d2 < bestDist2) {
                bestDist2 = d2;
                bestHandle = i;
            }
        }

        return bestHandle == SpatialBlockHandle.NONE
                || isSpatialBlockHandleAvailable(layerEntityId, block, tiled.data, bestHandle)
                ? bestHandle : SpatialBlockHandle.NONE;
    }

    private boolean isSpatialBlockHandleAvailable(int layerEntityId,
                                                  SpatialBlockData block,
                                                  TiledLayerData map,
                                                  int handle) {
        if (handle == SpatialBlockHandle.HEIGHT) return true;
        SpatialBlocksComponent component = mSpatialBlocks.getSafe(layerEntityId, null);
        SpatialBlockInteractiveEditSupport.ResizeHandle resizeHandle = spatialBlockResizeHandle(handle);
        if (spatialProbeSource != component || spatialProbeMap != map || spatialProbeRevision != component.revision
                || spatialProbeBlock != block.id || spatialProbeContent != map.contentRevision()
                || spatialProbeOriginX != map.originX || spatialProbeOriginY != map.originY || spatialProbeAltitude != map.defaultTileAltitude) {
            spatialHandleProbe.begin(layerEntityId, block.id, component, map);
            spatialProbeSource = component;
            spatialProbeMap = map;
            spatialProbeRevision = component.revision;
            spatialProbeBlock = block.id;
            spatialProbeContent = map.contentRevision();
            spatialProbeOriginX = map.originX;
            spatialProbeOriginY = map.originY;
            spatialProbeAltitude = map.defaultTileAltitude;
        }
        return spatialHandleProbe.isHandleEnabled(resizeHandle);
    }

    private record SpatialBlockHit(int blockId) {
    }

    private void readMouseWorld(Vector2 out) {
        coordSpaces.screenToWorld(Gdx.input.getX(), Gdx.input.getY(), out);
    }

    private void cancelLassoIfNeeded() {
        if (lassoActive && gizmoSystem != null) {
            lassoActive = false;
            gizmoSystem.setLassoRect(false, 0f, 0f, 0f, 0f);
        }
    }

    private void resetPressState() {
        lastPressHit = null;
        deferredGameObjectChildClick = null;
        lastPressOnHandle = false;
        pressHitWasAlreadySelected = false;
        pressStartedOnSelection = false;
        oldDrag.setZero();
        ctx.setHovered(InputManipulationContext.Handle.NONE);
        if (!jointAnchorDragActive) {
            jointAnchorDragEid = -1;
            jointAnchorDragHandle = JointAnchorHandle.NONE;
            jointAnchorDragBefore = null;
        }
    }

    private void onLeftPress(float mx, float my,
                             InputManipulationContext.Handle hovered,
                             IntArray viewportSel) {

        oldDrag.set(mx, my);
        deferredGameObjectChildClick = null;
        pressHitWasAlreadySelected = false;
        pressStartedOnSelection = false;

        if (lassoActive && gizmoSystem != null) {
            gizmoSystem.setLassoRect(false, 0f, 0f, 0f, 0f);
        }
        lassoActive = false;

        boolean physicsEditMode = isExplicitPhysicsEditMode();
        boolean singleSel = viewportSel.size == 1;
        boolean quadVertexHandle = hoveredQuadVertexIndex >= 0;
        lastPressOnHandle = quadVertexHandle
                || (!physicsEditMode && singleSel && hovered != InputManipulationContext.Handle.NONE);
        lastPressCtrl = inputState.isCtrl();
        if (quadVertexHandle && tryBeginQuadVertexMove()) {
            lastPressHit = null;
            return;
        }
        if (lastPressOnHandle) {
            beginHandleDragIfPossible(mx, my, hovered, viewportSel);
            return;
        }
        if (tryBeginPolygonVertexMove(mx, my)) {
            lastPressHit = null;
            return;
        }
        if (tryBeginBoxResize(mx, my)) {
            lastPressHit = null;
            return;
        }
        if (tryBeginCircleResize(mx, my)) {
            lastPressHit = null;
            return;
        }
        if (tryBeginJointAnchorDrag(mx, my)) {
            lastPressHit = null;
            return;
        }
        if (tryBeginFixtureMove(mx, my)) {
            lastPressHit = null;
            return;
        }

        Integer specialHit = findTopmostJointHit(mx, my);
        if (!physicsEditMode && (specialHit == null || specialHit < 0)) {
            specialHit = findTopmostLightHit(mx, my);
        }

        boolean fixtureHit = false;

        if (specialHit != null && specialHit >= 0) {
            PhysicsJointComponent joint = mJointBase.getSafe(specialHit, null);
            if (joint != null) {
                physicsSelectionService.setSelectedJoint(joint.aEid, specialHit);
            } else {
                physicsSelectionService.clearSelectionOnly();
            }
            lastPressHit = specialHit;
        } else {
            fixtureHit = tryPickVisibleFixture(mx, my);
            if (!fixtureHit) {
                physicsSelectionService.clearSelectionOnly();
                Integer ordinaryHit = findTopmostObbHit(mx, my);
                Integer selectedRoot = findSelectedGameObjectHit(viewportSel, mx, my);
                if (!physicsEditMode && !lastPressCtrl
                        && ordinaryHit != null && ordinaryHit >= 0
                        && selectedRoot != null) {
                    // Press keeps the selected root as the drag target; a click without movement
                    // is deferred to the actual child so ordinary viewport picking remains intact.
                    lastPressHit = selectedRoot;
                    deferredGameObjectChildClick = ordinaryHit;
                } else {
                    lastPressHit = physicsEditMode ? null
                            : ordinaryHit != null && ordinaryHit >= 0 ? ordinaryHit : selectedRoot;
                }
            }
        }

        pressHitWasAlreadySelected = lastPressHit != null
                && lastPressHit >= 0
                && viewportSel.size == 1
                && viewportSel.get(0) == lastPressHit;

        if (!lastPressCtrl) {
            if (lastPressHit != null && lastPressHit >= 0) {
                boolean hitInSelection = isInSelection(viewportSel, lastPressHit);
                if (!hitInSelection) {
                    activateLayerForEntity(lastPressHit);
                    selectionService.selectOnly(lastPressHit);
                }
                pressStartedOnSelection = true;
            } else {
                if (physicsEditMode) {
                    physicsSelectionService.clear();
                    selectionService.clearSelection();
                    EventFlow.i().publish(new EventFlow.FixtureSelectionCleared(MY_TAG));
                    pressStartedOnSelection = false;
                    return;
                }

                selectionService.clearSelection();
                physicsSelectionService.clearSelectionOnly();
                pressStartedOnSelection = false;

                lassoActive = true;
                lassoStart.set(mx, my);
                lassoEnd.set(mx, my);
                if (gizmoSystem != null) {
                    gizmoSystem.setLassoRect(true, lassoStart.x, lassoStart.y, lassoEnd.x, lassoEnd.y);
                }
            }
        } else {
            if (lastPressHit != null && lastPressHit >= 0) {
                pressStartedOnSelection = isInSelection(viewportSel, lastPressHit);
            } else {
                pressStartedOnSelection = false;
            }
        }
    }

    private void activateLayerForEntity(int eid) {
        if (selectionService == null || layerService == null || mEntityIndex == null) return;

        EntityIndexComponent idx = mEntityIndex.getSafe(eid, null);
        if (idx == null) return;

        int layerEntity = layerService.getEffectiveLayerEntity(eid);
        if (layerEntity != -1 && layerEntity != selectionService.getActivelayerId()) {
            selectionService.setActivelayerId(layerEntity);
        }
    }

    private void syncPhysicsSelectionState() {
        if (physicsSelectionReconciler != null) {
            physicsSelectionReconciler.reconcile();
        }
    }

    private void updateHoveredPhysics(float mx,
                                      float my,
                                      InputManipulationContext.Handle hoveredHandle,
                                      IntArray viewportSel) {
        if (hoveredHandle != InputManipulationContext.Handle.NONE || ctx.isDragging()) {
            clearPhysicsHover();
            return;
        }

        Integer jointHit = findTopmostJointHit(mx, my);
        if (jointHit != null && jointHit >= 0) {
            physicsSelectionService.setHoveredJoint(jointHit);
            return;
        }

        if (!isFixturePickingEnabled()) {
            clearPhysicsHover();
            return;
        }

        float tolWorld = Math.max(PICK_TOLERANCE_PX, HOVER_TOLER_PX)
                * coordSpaces.worldUnitsPerPixel();

        FixtureHit fixtureHit = findTopmostFixtureHit(mx, my, tolWorld);
        if (fixtureHit != null) {
            physicsSelectionService.setHoveredShape(
                    fixtureHit.bodyEid, fixtureHit.physicsShapeId, fixtureHit.partIndex);
        } else {
            clearPhysicsHover();
        }
    }

    private InputManipulationContext.Handle resolveHoveredHandle(float mx, float my, IntArray viewportSel) {
        if (viewportSel.size == 1 && TiledEntityRole.of(world, viewportSel.first()).translationOnly()) {
            return InputManipulationContext.Handle.NONE;
        }
        if (tiledObjectEditor != null && viewportSel.size == 1 && tiledObjectEditor.handles(viewportSel.first())) {
            return InputManipulationContext.Handle.NONE;
        }
        hoveredQuadVertexIndex = detectSelectedQuadVertexHover(mx, my, viewportSel);
        if (hoveredQuadVertexIndex >= 0) {
            clearHoveredPolygonVertex();
            return InputManipulationContext.Handle.NONE;
        }
        clearHoveredPolygonVertex();
        hoveredPolygonVertexIndex = detectSelectedPolygonVertexHover(mx, my);
        if (hoveredPolygonVertexIndex >= 0) {
            return InputManipulationContext.Handle.NONE;
        }
        if (isExplicitPhysicsEditMode()) {
            InputManipulationContext.Handle box = detectSelectedBoxHandleHover(mx, my);
            if (box != InputManipulationContext.Handle.NONE) return box;
            return detectSelectedCircleRadiusHandleHover(mx, my);
        }
        if (shouldDetectEntityTransformHandles(
                viewportSel.size,
                selectionService != null
                        && viewportSel.size == 1
                        && selectionService.isQuadEditModeFor(viewportSel.get(0)))) {
            return detectHandleHover(viewportSel.get(0), mx, my);
        }
        return InputManipulationContext.Handle.NONE;
    }

    private boolean tryPickVisibleFixture(float mx, float my) {
        if (!isFixturePickingEnabled() || physicsService == null) return false;

        float tolWorld = PICK_TOLERANCE_PX * coordSpaces.worldUnitsPerPixel();
        FixtureHit hit = findTopmostFixtureHit(mx, my, tolWorld);
        if (hit == null) return false;

        physicsSelectionService.focusBody(hit.bodyEid);
        physicsSelectionService.setSelectedShape(
                hit.bodyEid, hit.physicsShapeId, hit.partIndex);
        EventFlow.i().publish(new EventFlow.FixtureSelectionChanged(hit.bodyEid, hit.physicsShapeId, MY_TAG));

        lastPressHit = hit.bodyEid;
        pressStartedOnSelection = false;
        return true;
    }

    private void clearPhysicsHover() {
        physicsSelectionService.clearHover();
    }

    private boolean tryBeginJointAnchorDrag(float mx, float my) {
        if (!isExplicitPhysicsEditMode() || physicsService == null || !physicsService.isAvailable()) return false;
        int selectedJointEid = resolveSelectedJointEidForAnchorDrag();
        if (selectedJointEid < 0) return false;
        PhysicsJointComponent base = mJointBase.getSafe(selectedJointEid, null);
        if (base == null) return false;

        int handle = hitTestJointAnchorHandle(selectedJointEid, base, mx, my);
        if (handle == JointAnchorHandle.NONE) return false;

        jointAnchorDragBefore = EditJointBaseCommand.Snapshot.capture(base);
        jointAnchorDragActive = true;
        jointAnchorDragEid = selectedJointEid;
        jointAnchorDragHandle = handle;
        return true;
    }

    private int resolveSelectedJointEidForAnchorDrag() {
        IntArray selection = selectionService.getSelectionSnapshot();

        if (selection != null && selection.size == 1) {
            int eid = selection.get(0);
            if (eid >= 0
                    && world.getEntityManager().isActive(eid)
                    && mJointBase.getSafe(eid, null) != null) {
                return eid;
            }
        }

        int physicsSelected = physicsSelectionService.getSelectedJointEid();
        if (physicsSelected >= 0
                && world.getEntityManager().isActive(physicsSelected)
                && mJointBase.getSafe(physicsSelected, null) != null) {
            return physicsSelected;
        }

        return -1;
    }

    private void onJointAnchorDragging(float mx, float my) {
        if (!jointAnchorDragActive) return;
        if (!world.getEntityManager().isActive(jointAnchorDragEid)) {
            cancelJointAnchorDrag();
            return;
        }
        PhysicsJointComponent base = mJointBase.getSafe(jointAnchorDragEid, null);
        if (base == null) {
            cancelJointAnchorDrag();
            return;
        }
        if (!isValidJointBodies(base)) {
            cancelJointAnchorDrag();
            return;
        }

        switch (jointAnchorDragHandle) {
            case JointAnchorHandle.ANCHOR_A -> updateAnchorFromWorld(base.aEid, mx, my, true, base);
            case JointAnchorHandle.ANCHOR_B -> updateAnchorFromWorld(base.bEid, mx, my, false, base);
            case JointAnchorHandle.PIVOT_BOTH -> {
                updateAnchorFromWorld(base.aEid, mx, my, true, base);
                updateAnchorFromWorld(base.bEid, mx, my, false, base);
            }
            default -> {
                return;
            }
        }
        if (dirty != null) dirty.joint(jointAnchorDragEid, JointDirtyBits.ALL);
    }

    private void onJointAnchorDragReleased() {
        if (!jointAnchorDragActive) return;
        jointAnchorDragActive = false;

        if (!world.getEntityManager().isActive(jointAnchorDragEid)) {
            cancelJointAnchorDrag();
            return;
        }
        PhysicsJointComponent base = mJointBase.getSafe(jointAnchorDragEid, null);
        if (base == null || jointAnchorDragBefore == null) {
            cancelJointAnchorDrag();
            return;
        }
        EditJointBaseCommand.Snapshot after = EditJointBaseCommand.Snapshot.capture(base);
        if (after == null) return;

        jointAnchorDragBefore.apply(base);
        EditJointBaseCommand cmd = new EditJointBaseCommand(world, historyIds, jointAnchorDragEid, jointAnchorDragBefore, after);
        if (!cmd.isNoop()) historyManager.execute(cmd);

        cancelJointAnchorDrag();
    }

    private void cancelJointAnchorDrag() {
        jointAnchorDragActive = false;
        jointAnchorDragEid = -1;
        jointAnchorDragHandle = JointAnchorHandle.NONE;
        jointAnchorDragBefore = null;
    }

    private int hitTestJointAnchorHandle(int jointEid, PhysicsJointComponent base, float mx, float my) {
        float tol = (JOINT_PICK_TOL_PX + 2f) * coordSpaces.worldUnitsPerPixel();
        float tol2 = tol * tol;

        if (base.type == PhysicsJointComponent.TYPE_DISTANCE) {
            if (!computeJointEndpointsForAnchorDrag(jointEid, base, tmpA, tmpB)) return JointAnchorHandle.NONE;
            if (dst2(mx, my, tmpA.x, tmpA.y) <= tol2) return JointAnchorHandle.ANCHOR_A;
            if (dst2(mx, my, tmpB.x, tmpB.y) <= tol2) return JointAnchorHandle.ANCHOR_B;
            return JointAnchorHandle.NONE;
        }
        if (base.type == PhysicsJointComponent.TYPE_WHEEL) {
            if (!computeJointPivotForPicking(jointEid, base, tmpA)) return JointAnchorHandle.NONE;
            return dst2(mx, my, tmpA.x, tmpA.y) <= tol2 ? JointAnchorHandle.PIVOT_BOTH : JointAnchorHandle.NONE;
        }
        if (base.type == PhysicsJointComponent.TYPE_REVOLUTE
                || base.type == PhysicsJointComponent.TYPE_WELD
                || base.type == PhysicsJointComponent.TYPE_FRICTION) {
            if (!computeJointPivotForPicking(jointEid, base, tmpA)) return JointAnchorHandle.NONE;
            return dst2(mx, my, tmpA.x, tmpA.y) <= tol2 ? JointAnchorHandle.PIVOT_BOTH : JointAnchorHandle.NONE;
        }
        return JointAnchorHandle.NONE;
    }

    private boolean computeJointEndpointsForAnchorDrag(int jointEid, PhysicsJointComponent base, Vector2 outA, Vector2 outB) {
        if (base.type == PhysicsJointComponent.TYPE_DISTANCE) {
            if (!physicsService.computeDistanceJointEndpointsWU(jointEid, outA, outB)) return false;
            applyDisplayOffset(base.aEid, outA);
            applyDisplayOffset(base.bEid, outB);
            return true;
        }
        if (base.type == PhysicsJointComponent.TYPE_WHEEL) {
            if (!computeResolvedBodyAnchor(base.aEid, base.anchorAx, base.anchorAy, outA)
                    || !computeResolvedBodyAnchor(base.bEid, base.anchorBx, base.anchorBy, outB)) return false;
            applyDisplayOffset(base.aEid, outA);
            applyDisplayOffset(base.bEid, outB);
            return true;
        }
        return false;
    }

    private boolean isValidJointBodies(PhysicsJointComponent base) {
        return base.aEid >= 0 && base.bEid >= 0
                && world.getEntityManager().isActive(base.aEid)
                && world.getEntityManager().isActive(base.bEid)
                && mT.getSafe(base.aEid, null) != null
                && mT.getSafe(base.bEid, null) != null;
    }

    private void updateAnchorFromWorld(int bodyEid, float mouseWorldX, float mouseWorldY, boolean anchorA, PhysicsJointComponent base) {
        tmpA.set(mouseWorldX, mouseWorldY);
        removeDisplayOffset(bodyEid, tmpA);
        float ppm = resolvePixelsPerMeter();
        if (resolvedPhysicsPose == null
                || !resolvedPhysicsPose.resolvedWorldToLocal(bodyEid, tmpA.x, tmpA.y, tmpB)) return;
        tmpB.scl(1f / ppm);
        float ax = tmpB.x;
        float ay = tmpB.y;
        if (anchorA) {
            base.anchorAx = ax;
            base.anchorAy = ay;
        } else {
            base.anchorBx = ax;
            base.anchorBy = ay;
        }
    }

    private static float dst2(float x0, float y0, float x1, float y1) {
        float dx = x0 - x1;
        float dy = y0 - y1;
        return dx * dx + dy * dy;
    }

    static void worldPointToLocalAnchorMeters(float mouseWorldX,
                                              float mouseWorldY,
                                              float bodyX,
                                              float bodyY,
                                              float bodyRotationRad,
                                              float ppm,
                                              Vector2 out) {
        float dx = mouseWorldX - bodyX;
        float dy = mouseWorldY - bodyY;
        float cos = MathUtils.cos(bodyRotationRad);
        float sin = MathUtils.sin(bodyRotationRad);
        float localXWorld = dx * cos + dy * sin;
        float localYWorld = -dx * sin + dy * cos;
        out.set(localXWorld / ppm, localYWorld / ppm);
    }

    private void updateHoveredEntity(float mx,
                                     float my,
                                     InputManipulationContext.Handle hoveredHandle,
                                     IntArray viewportSel,
                                     boolean physicsEditMode) {
        if (selectionService == null) return;

        if (physicsEditMode || ctx.isDragging() || hoveredHandle != InputManipulationContext.Handle.NONE) {
            selectionService.clearHoveredEntity();
            return;
        }

        Integer hit = findTopmostObbHit(mx, my);
        if (hit == null || hit < 0 || isInSelection(viewportSel, hit)) {
            selectionService.clearHoveredEntity();
            return;
        }

        selectionService.setHoveredEntityId(hit);
    }

    private InputManipulationContext.Handle detectSelectedBoxHandleHover(float mx, float my) {
        if (!isExplicitPhysicsEditMode()) return InputManipulationContext.Handle.NONE;
        if (physicsService == null) return InputManipulationContext.Handle.NONE;

        int bodyEid = physicsSelectionService.getFocusedBodyEid();
        int physicsShapeId = physicsSelectionService.getSelectedPhysicsShapeId();
        if (bodyEid < 0 || physicsShapeId <= 0) return InputManipulationContext.Handle.NONE;
        if (!isFixtureGeometryEditable(world, bodyEid, physicsShapeId)) {
            return InputManipulationContext.Handle.NONE;
        }

        PhysicsShapeData fixture = getSelectedFixture(bodyEid, physicsShapeId);
        if (fixture == null || fixture.geometry.shapeType != PhysicsGeometryData.SHAPE_BOX) {
            return InputManipulationContext.Handle.NONE;
        }

        ensureFixtureVertsCapacity(8);
        int vertexCount = physicsService.computeShapeVerticesWU(bodyEid, fixture, tmpFixtureVerts);
        if (vertexCount != 4) return InputManipulationContext.Handle.NONE;

        remapPhysicsPoints(bodyEid, tmpFixtureVerts, vertexCount);
        applyDisplayOffset(bodyEid, tmpFixtureVerts);

        return FixtureHandleHelper.detectBoxCornerHover(
                coordSpaces.worldUnitsPerPixel(),
                tmpFixtureVerts,
                mx,
                my,
                HOVER_TOLER_PX,
                GizmoDrawHelper.SHAPE_VERTEX_HANDLE_SIZE_PX
        );
    }

    private void ensureFixtureVertsCapacity(int floatCount) {
        if (tmpFixtureVerts == null || tmpFixtureVerts.length < floatCount) {
            tmpFixtureVerts = new float[Math.max(floatCount, 8)];
        }
    }

    private boolean isBoxCornerHandle(InputManipulationContext.Handle h) {
        return h == InputManipulationContext.Handle.SW
                || h == InputManipulationContext.Handle.SE
                || h == InputManipulationContext.Handle.NE
                || h == InputManipulationContext.Handle.NW;
    }

    private boolean tryBeginBoxResize(float mx, float my) {
        if (!isExplicitPhysicsEditMode()) return false;
        if (!isBoxCornerHandle(ctx.hoveredHandle())) return false;
        if (physicsService == null) return false;

        int bodyEid = physicsSelectionService.getFocusedBodyEid();
        int physicsShapeId = physicsSelectionService.getSelectedPhysicsShapeId();
        if (bodyEid < 0 || physicsShapeId <= 0L) return false;
        if (!isFixtureGeometryEditable(world, bodyEid, physicsShapeId)) return false;

        PhysicsShapeData fixture = getSelectedFixture(bodyEid, physicsShapeId);
        if (fixture == null || fixture.geometry.shapeType != PhysicsGeometryData.SHAPE_BOX) return false;

        resizingBoxActive = true;
        resizingBoxBodyEid = bodyEid;
        resizingBoxFixtureId = physicsShapeId;
        resizingBoxHandle = ctx.hoveredHandle();
        captureFixtureResize(bodyEid, fixture);

        resizeBoxBeforeOffsetX = fixture.geometry.offsetX;
        resizeBoxBeforeOffsetY = fixture.geometry.offsetY;
        resizeBoxBeforeHalfW = fixture.geometry.halfWidth;
        resizeBoxBeforeHalfH = fixture.geometry.halfHeight;

        oldDrag.set(mx, my);
        return true;
    }

    private InputManipulationContext.Handle detectSelectedCircleRadiusHandleHover(float mx, float my) {
        int bodyEid = physicsSelectionService.getFocusedBodyEid();
        int physicsShapeId = physicsSelectionService.getSelectedPhysicsShapeId();
        if (bodyEid < 0 || physicsShapeId <= 0L) return InputManipulationContext.Handle.NONE;
        if (!isFixtureGeometryEditable(world, bodyEid, physicsShapeId)) {
            return InputManipulationContext.Handle.NONE;
        }
        PhysicsShapeData fixture = getSelectedFixture(bodyEid, physicsShapeId);
        if (fixture == null || fixture.geometry.shapeType != PhysicsGeometryData.SHAPE_CIRCLE)
            return InputManipulationContext.Handle.NONE;
        if (!physicsService.computeShapeCenterWU(bodyEid, fixture, tmpA)) return InputManipulationContext.Handle.NONE;
        remapPhysicsPoint(bodyEid, tmpA);
        applyDisplayOffset(bodyEid, tmpA);
        float hx = tmpA.x + physicsService.computeShapeRadiusWU(fixture);
        float hy = tmpA.y;
        float halfWidthorld = coordSpaces.pixelsToWorld(
                GizmoDrawHelper.SHAPE_VERTEX_HANDLE_SIZE_PX * 0.5f + HOVER_TOLER_PX);
        return HandleHelper.insideSquare(mx, my, hx, hy, halfWidthorld) ? InputManipulationContext.Handle.E : InputManipulationContext.Handle.NONE;
    }

    private boolean tryBeginCircleResize(float mx, float my) {
        if (!isExplicitPhysicsEditMode()) return false;
        if (ctx.hoveredHandle() != InputManipulationContext.Handle.E) return false;
        int bodyEid = physicsSelectionService.getFocusedBodyEid();
        int physicsShapeId = physicsSelectionService.getSelectedPhysicsShapeId();
        if (bodyEid < 0 || physicsShapeId <= 0L) return false;
        if (!isFixtureGeometryEditable(world, bodyEid, physicsShapeId)) return false;
        PhysicsShapeData fixture = getSelectedFixture(bodyEid, physicsShapeId);
        if (fixture == null || fixture.geometry.shapeType != PhysicsGeometryData.SHAPE_CIRCLE) return false;
        resizingCircleActive = true;
        resizingCircleBodyEid = bodyEid;
        resizingCircleFixtureId = physicsShapeId;
        captureFixtureResize(bodyEid, fixture);
        resizeCircleBeforeRadius = fixture.geometry.radius;
        circleRadiusDragCurrent = fixture.geometry.radius;
        oldDrag.set(mx, my);
        return true;
    }

    private void captureFixtureResize(int bodyEid, PhysicsShapeData fixture) {
        resizingFixtureBefore = fixture.copy();
        resizingFixtureBodyHistoryId = historyIds.ensureForEntity(bodyEid);
        resizingFixtureHistoryRevision = historyManager.getMutationRevision();
    }

    private boolean isFixtureResizeTargetCurrent() {
        int body = resizingBoxActive ? resizingBoxBodyEid : resizingCircleBodyEid;
        return isExplicitPhysicsEditMode()
                && physicsSelectionService.getFocusedBodyEid() == body
                && physicsSelectionService.getSelectedPhysicsShapeId() == resizingFixtureBefore.physicsShapeId
                && historyIds.entityOfHistoryId(resizingFixtureBodyHistoryId) == body
                && historyManager.getMutationRevision() == resizingFixtureHistoryRevision
                && isFixtureGeometryEditable(world, body, resizingFixtureBefore.physicsShapeId);
    }

    /** Restores only the captured body's preview, never a newly selected or restored entity. */
    public void cancelFixtureResize() {
        if (resizingFixtureBefore == null) {
            return;
        }
        int body = resizingBoxActive ? resizingBoxBodyEid : resizingCircleBodyEid;
        if (historyIds.entityOfHistoryId(resizingFixtureBodyHistoryId) == body
                && historyManager.getMutationRevision() == resizingFixtureHistoryRevision
                && isFixtureGeometryEditable(world, body, resizingFixtureBefore.physicsShapeId)) {
            Array<PhysicsShapeData> candidate = FixtureCommandSupport.copyFixtures(world, body);
            int index = indexOfPhysicsShape(candidate, resizingFixtureBefore.physicsShapeId);
            candidate.get(index).geometry = resizingFixtureBefore.geometry.copy();
            FixtureCommandSupport.prepareAndPublish(world, body, candidate);
            FixtureCommandSupport.markDirty(world, body);
        }
        clearBoxResizeState();
        clearCircleResizeState();
        resetPressState();
    }

    private void worldToBodyLocalPx(int bodyEid, float wx, float wy, Vector2 out) {
        if (resolvedPhysicsPose == null) {
            out.setZero();
            return;
        }
        tmp2Vec.set(wx, wy);
        removeDisplayOffset(bodyEid, tmp2Vec);
        if (!resolvedPhysicsPose.resolvedWorldToLocal(bodyEid, tmp2Vec.x, tmp2Vec.y, out)) {
            out.setZero();
        }
    }

    private void copyFixtureBoxCornersWorld(int bodyEid, PhysicsShapeData fixture, float[] out8) {
        ensureFixtureVertsCapacity(8);
        int vertexCount = physicsService.computeShapeVerticesWU(bodyEid, fixture, tmpFixtureVerts);
        if (vertexCount != 4) return;
        System.arraycopy(tmpFixtureVerts, 0, out8, 0, 8);
        remapPhysicsPoints(bodyEid, out8, 4);
        applyDisplayOffset(bodyEid, out8);
    }

    private void onBoxResizeDragging(float mx, float my) {
        if (!resizingBoxActive) return;

        PhysicsShapeData fixture = getSelectedFixture(resizingBoxBodyEid, resizingBoxFixtureId);
        if (fixture == null || fixture.geometry.shapeType != PhysicsGeometryData.SHAPE_BOX) return;

        copyFixtureBoxCornersWorld(resizingBoxBodyEid, fixture, tmpFixtureBoxWorldCorners);
        float[] worldCorners = tmpFixtureBoxWorldCorners;

        float fx, fy;
        switch (resizingBoxHandle) {
            case SW -> {
                fx = HandleLayout.neX(worldCorners);
                fy = HandleLayout.neY(worldCorners);
            }
            case SE -> {
                fx = HandleLayout.nwX(worldCorners);
                fy = HandleLayout.nwY(worldCorners);
            }
            case NE -> {
                fx = HandleLayout.swX(worldCorners);
                fy = HandleLayout.swY(worldCorners);
            }
            case NW -> {
                fx = HandleLayout.seX(worldCorners);
                fy = HandleLayout.seY(worldCorners);
            }
            default -> {
                return;
            }
        }

        Vector2 fixedLocalPx = tmpA;
        Vector2 dragLocalPx = tmpB;

        worldToBodyLocalPx(resizingBoxBodyEid, fx, fy, fixedLocalPx);
        worldToBodyLocalPx(resizingBoxBodyEid, mx, my, dragLocalPx);

        float minHalfPx = 1f;

        float centerLocalPxX = (fixedLocalPx.x + dragLocalPx.x) * 0.5f;
        float centerLocalPxY = (fixedLocalPx.y + dragLocalPx.y) * 0.5f;
        float halfWidthPx = Math.max(minHalfPx, Math.abs(dragLocalPx.x - fixedLocalPx.x) * 0.5f);
        float halfHeightPx = Math.max(minHalfPx, Math.abs(dragLocalPx.y - fixedLocalPx.y) * 0.5f);

        Array<PhysicsShapeData> candidate =
                FixtureCommandSupport.copyFixtures(world, resizingBoxBodyEid);
        int index = indexOfPhysicsShape(candidate, resizingBoxFixtureId);
        if (index < 0) return;
        PhysicsGeometryData geometry = candidate.get(index).geometry;
        geometry.offsetX = physicsService.pxToM(centerLocalPxX);
        geometry.offsetY = physicsService.pxToM(centerLocalPxY);
        geometry.halfWidth = physicsService.pxToM(halfWidthPx);
        geometry.halfHeight = physicsService.pxToM(halfHeightPx);
        FixtureCommandSupport.prepareAndPublish(world, resizingBoxBodyEid, candidate);

        FixtureCommandSupport.markDirty(world, resizingBoxBodyEid);
    }

    private void onBoxResizeReleased() {
        if (!resizingBoxActive) return;

        PhysicsShapeData fixture = getSelectedFixture(resizingBoxBodyEid, resizingBoxFixtureId);
        if (fixture == null || fixture.geometry.shapeType != PhysicsGeometryData.SHAPE_BOX) {
            clearBoxResizeState();
            return;
        }

        ResizeBoxFixtureCommand cmd = new ResizeBoxFixtureCommand(
                world,
                historyIds,
                physicsSelectionService,
                resizingBoxBodyEid,
                resizingBoxFixtureId,
                resizeBoxBeforeOffsetX,
                resizeBoxBeforeOffsetY,
                resizeBoxBeforeHalfW,
                resizeBoxBeforeHalfH,
                fixture.geometry.offsetX,
                fixture.geometry.offsetY,
                fixture.geometry.halfWidth,
                fixture.geometry.halfHeight
        );

        if (!cmd.isNoop()) {
            historyManager.execute(cmd);
        }

        clearBoxResizeState();
    }

    private void clearBoxResizeState() {
        resizingFixtureBefore = null;
        resizingBoxActive = false;
        resizingBoxBodyEid = -1;
        resizingBoxFixtureId = PhysicsSelectionService.NO_SHAPE;
        resizingBoxHandle = InputManipulationContext.Handle.NONE;
    }

    private void onCircleResizeDragging(float mx, float my) {
        PhysicsShapeData fixture = getSelectedFixture(resizingCircleBodyEid, resizingCircleFixtureId);
        if (fixture == null || fixture.geometry.shapeType != PhysicsGeometryData.SHAPE_CIRCLE) return;
        if (!physicsService.computeShapeCenterWU(resizingCircleBodyEid, fixture, tmpA)) return;
        remapPhysicsPoint(resizingCircleBodyEid, tmpA);
        applyDisplayOffset(resizingCircleBodyEid, tmpA);
        float radiusWorld = Vector2.dst(tmpA.x, tmpA.y, mx, my);
        float radiusM = Math.max(0.001f, physicsService.pxToM(radiusWorld));
        Array<PhysicsShapeData> candidate =
                FixtureCommandSupport.copyFixtures(world, resizingCircleBodyEid);
        int index = indexOfPhysicsShape(candidate, resizingCircleFixtureId);
        if (index < 0) return;
        candidate.get(index).geometry.radius = radiusM;
        FixtureCommandSupport.prepareAndPublish(world, resizingCircleBodyEid, candidate);
        circleRadiusDragCurrent = radiusM;
        FixtureCommandSupport.markDirty(world, resizingCircleBodyEid);
    }

    private void onCircleResizeReleased() {
        PhysicsShapeData fixture = getSelectedFixture(resizingCircleBodyEid, resizingCircleFixtureId);
        if (fixture == null || fixture.geometry.shapeType != PhysicsGeometryData.SHAPE_CIRCLE) {
            clearCircleResizeState();
            return;
        }
        float afterRadius = Math.max(0.001f, circleRadiusDragCurrent);
        PhysicsShapeData beforeData = fixture.copy();
        beforeData.geometry.radius = Math.max(0.001f, resizeCircleBeforeRadius);
        EditFixtureCommand.Snapshot before = EditFixtureCommand.Snapshot.capture(beforeData);
        PhysicsShapeData edited = fixture.copy();
        edited.geometry.radius = afterRadius;
        EditFixtureCommand.Snapshot after = EditFixtureCommand.Snapshot.capture(edited);
        EditFixtureCommand cmd = new EditFixtureCommand(
                world, historyIds, physicsSelectionService,
                resizingCircleBodyEid, resizingCircleFixtureId,
                before, after, PhysicsDirtyBits.FIXTURE, false
        );
        if (!cmd.isNoop()) historyManager.execute(cmd);
        clearCircleResizeState();
    }

    private void clearCircleResizeState() {
        resizingFixtureBefore = null;
        resizingCircleActive = false;
        resizingCircleBodyEid = -1;
        resizingCircleFixtureId = PhysicsSelectionService.NO_SHAPE;
        resizeCircleBeforeRadius = 0f;
        circleRadiusDragCurrent = 0f;
    }

    private void clearHoveredPolygonVertex() {
        hoveredPolygonVertexIndex = -1;
    }

    private int detectSelectedQuadVertexHover(float mx, float my, IntArray viewportSel) {
        if (selectionService == null || viewportSel == null || viewportSel.size != 1) return -1;
        int entityId = viewportSel.get(0);
        if (!selectionService.isQuadEditModeFor(entityId)
                || !selectionService.isQuadEditEligible(entityId)) return -1;

        float[] corners = computeQuadWorldCorners(entityId, true);
        if (corners == null) return -1;
        return detectQuadVertexHover(
                corners,
                mx,
                my,
                coordSpaces.worldUnitsPerPixel());
    }

    static int detectQuadVertexHover(float[] corners,
                                     float mouseX,
                                     float mouseY,
                                     float worldUnitsPerPixel) {
        if (corners == null || corners.length < 8) return -1;
        float radius = (GizmoDrawHelper.QUAD_HANDLE_DIAMETER_PX * 0.5f + HOVER_TOLER_PX)
                * worldUnitsPerPixel;
        for (int vertex = 0; vertex < 4; vertex++) {
            int index = vertex * 2;
            if (HandleHelper.insideCircle(
                    mouseX, mouseY, corners[index], corners[index + 1], radius)) {
                return vertex;
            }
        }
        return -1;
    }

    private boolean tryBeginQuadVertexMove() {
        if (selectionService == null) return false;
        int entityId = selectionService.getFirstSelectedEntityId();
        if (!shouldStartQuadVertexMove(
                selectionService.getSelectionSet().size,
                selectionService.isQuadEditModeFor(entityId),
                selectionService.isQuadEditEligible(entityId),
                hoveredQuadVertexIndex)) return false;

        float[] corners = computeQuadWorldCorners(entityId, true);
        if (corners == null) return false;
        int corner = hoveredQuadVertexIndex * 2;

        movingQuadVertexActive = true;
        movingQuadVertexChanged = false;
        movingQuadVertexEntityId = entityId;
        movingQuadVertexIndex = hoveredQuadVertexIndex;
        movingQuadPressX = tmpMouseWorld.x;
        movingQuadPressY = tmpMouseWorld.y;
        movingQuadStartWorldX = corners[corner];
        movingQuadStartWorldY = corners[corner + 1];
        movingQuadVertexBefore = EditQuadDeformCommand.Snapshot.capture(
                mQuadDeform.getSafe(entityId, null));
        return true;
    }

    static boolean shouldStartQuadVertexMove(int selectionSize,
                                             boolean quadModeForEntity,
                                             boolean eligible,
                                             int hoveredVertexIndex) {
        return selectionSize == 1
                && quadModeForEntity
                && eligible
                && hoveredVertexIndex >= 0
                && hoveredVertexIndex < 4;
    }

    private void onQuadVertexDragging(float mouseX, float mouseY) {
        if (!isValidQuadVertexInteraction()) {
            cancelQuadVertexMove();
            return;
        }

        OrientedBoundsComponent bounds = mOBB.getSafe(movingQuadVertexEntityId, null);
        TransformComponent transform = mT.getSafe(movingQuadVertexEntityId, null);
        if (bounds == null || transform == null) {
            cancelQuadVertexMove();
            return;
        }

        tmp2Vec.set(
                movingQuadStartWorldX + mouseX - movingQuadPressX,
                movingQuadStartWorldY + mouseY - movingQuadPressY);
        removeDisplayOffset(movingQuadVertexEntityId, tmp2Vec);
        OrientedBoundsHelper.toCorners(bounds, tmpBaseCorners);
        int corner = movingQuadVertexIndex * 2;
        if (!worldPointToLocalQuadOffset(
                bounds,
                transform,
                tmpBaseCorners[corner],
                tmpBaseCorners[corner + 1],
                tmp2Vec.x,
                tmp2Vec.y,
                tmp2)) {
            cancelQuadVertexMove();
            return;
        }

        if (!applyQuadVertexChange(
                mQuadDeform,
                movingQuadVertexEntityId,
                movingQuadVertexIndex,
                tmp2[0],
                tmp2[1])) return;
        movingQuadVertexChanged = true;
        markQuadDirty(movingQuadVertexEntityId);
    }

    static boolean applyQuadVertexChange(ComponentMapper<QuadDeformComponent> mapper,
                                         int entityId,
                                         int vertexIndex,
                                         float nextX,
                                         float nextY) {
        if (mapper == null || vertexIndex < 0 || vertexIndex > 3) return false;
        QuadDeformComponent component = mapper.getSafe(entityId, null);
        float currentX = quadVertexX(component, vertexIndex);
        float currentY = quadVertexY(component, vertexIndex);
        if (!hasMeaningfulQuadVertexChange(currentX, currentY, nextX, nextY)) return false;
        if (component == null) component = mapper.create(entityId);
        setQuadVertex(component, vertexIndex, nextX, nextY);
        return true;
    }

    static boolean hasMeaningfulQuadVertexChange(float currentX,
                                                 float currentY,
                                                 float nextX,
                                                 float nextY) {
        return Math.abs(nextX - currentX) > EditQuadDeformCommand.ZERO_EPSILON
                || Math.abs(nextY - currentY) > EditQuadDeformCommand.ZERO_EPSILON;
    }

    static boolean worldPointToLocalQuadOffset(OrientedBoundsComponent bounds,
                                               TransformComponent transform,
                                               float baseWorldX,
                                               float baseWorldY,
                                               float targetWorldX,
                                               float targetWorldY,
                                               float[] out2) {
        if (bounds == null || transform == null || out2 == null || out2.length < 2) return false;
        if (Math.abs(transform.scaleX) < QUAD_SCALE_EPSILON
                || Math.abs(transform.scaleY) < QUAD_SCALE_EPSILON) return false;
        float dx = targetWorldX - baseWorldX;
        float dy = targetWorldY - baseWorldY;
        out2[0] = (dx * bounds.ux + dy * bounds.uy) / transform.scaleX;
        out2[1] = (dx * bounds.vx + dy * bounds.vy) / transform.scaleY;
        return true;
    }

    static void setQuadVertex(QuadDeformComponent component,
                              int vertexIndex,
                              float localX,
                              float localY) {
        if (component == null) return;
        switch (vertexIndex) {
            case 0 -> {
                component.blX = localX;
                component.blY = localY;
            }
            case 1 -> {
                component.brX = localX;
                component.brY = localY;
            }
            case 2 -> {
                component.trX = localX;
                component.trY = localY;
            }
            case 3 -> {
                component.tlX = localX;
                component.tlY = localY;
            }
            default -> {
            }
        }
    }

    private static float quadVertexX(QuadDeformComponent component, int vertexIndex) {
        if (component == null) return 0f;
        return switch (vertexIndex) {
            case 0 -> component.blX;
            case 1 -> component.brX;
            case 2 -> component.trX;
            case 3 -> component.tlX;
            default -> 0f;
        };
    }

    private static float quadVertexY(QuadDeformComponent component, int vertexIndex) {
        if (component == null) return 0f;
        return switch (vertexIndex) {
            case 0 -> component.blY;
            case 1 -> component.brY;
            case 2 -> component.trY;
            case 3 -> component.tlY;
            default -> 0f;
        };
    }

    private void onQuadVertexReleased() {
        if (!movingQuadVertexActive) return;
        if (!isValidQuadVertexInteraction()) {
            cancelQuadVertexMove();
            return;
        }

        int entityId = movingQuadVertexEntityId;
        if (movingQuadVertexChanged) {
            QuadDeformComponent component = mQuadDeform.getSafe(entityId, null);
            EditQuadDeformCommand.Snapshot after =
                    EditQuadDeformCommand.Snapshot.normalized(component);
            if (!after.present && component != null) {
                mQuadDeform.remove(entityId);
                markQuadDirty(entityId);
            }
            EditQuadDeformCommand command = new EditQuadDeformCommand(
                    world, historyIds, entityId, movingQuadVertexBefore, after);
            if (!command.isNoop()) historyManager.execute(command);
        }
        clearQuadVertexMoveState();
    }

    private boolean isValidQuadVertexInteraction() {
        return movingQuadVertexActive
                && movingQuadVertexEntityId >= 0
                && movingQuadVertexIndex >= 0
                && movingQuadVertexIndex < 4
                && world.getEntityManager().isActive(movingQuadVertexEntityId)
                && selectionService != null
                && selectionService.isOnlySelected(movingQuadVertexEntityId)
                && selectionService.isQuadEditModeFor(movingQuadVertexEntityId)
                && selectionService.isQuadEditEligible(movingQuadVertexEntityId);
    }

    private void cancelQuadVertexMove() {
        if (!movingQuadVertexActive) return;
        int entityId = movingQuadVertexEntityId;
        if (world.getEntityManager().isActive(entityId) && movingQuadVertexBefore != null) {
            restoreQuadSnapshot(entityId, movingQuadVertexBefore);
        }
        clearQuadVertexMoveState();
    }

    private void restoreQuadSnapshot(int entityId, EditQuadDeformCommand.Snapshot snapshot) {
        if (!snapshot.present) {
            if (mQuadDeform.has(entityId)) mQuadDeform.remove(entityId);
        } else {
            QuadDeformComponent component = mQuadDeform.has(entityId)
                    ? mQuadDeform.get(entityId)
                    : mQuadDeform.create(entityId);
            snapshot.applyTo(component);
        }
        markQuadDirty(entityId);
    }

    private void clearQuadVertexMoveState() {
        movingQuadVertexActive = false;
        movingQuadVertexChanged = false;
        movingQuadVertexEntityId = -1;
        movingQuadVertexIndex = -1;
        movingQuadPressX = 0f;
        movingQuadPressY = 0f;
        movingQuadStartWorldX = 0f;
        movingQuadStartWorldY = 0f;
        movingQuadVertexBefore = null;
    }

    private void markQuadDirty(int entityId) {
        if (dirty != null) dirty.geometry(entityId, GeometryDirty.QUAD);
    }

    private int detectSelectedPolygonVertexHover(float mx, float my) {
        if (!isExplicitPhysicsEditMode()) return -1;
        if (physicsService == null) return -1;

        int bodyEid = physicsSelectionService.getFocusedBodyEid();
        int physicsShapeId = physicsSelectionService.getSelectedPhysicsShapeId();
        if (bodyEid < 0 || physicsShapeId <= 0L) return -1;
        if (!isFixtureGeometryEditable(world, bodyEid, physicsShapeId)) return -1;

        PhysicsShapeData fixture = getSelectedFixture(bodyEid, physicsShapeId);
        if (fixture == null || fixture.geometry.shapeType != PhysicsGeometryData.SHAPE_POLYGON) {
            return -1;
        }

        int floatCount = Math.max(0, fixture.geometry.polygonVertexCount * 2);
        if (floatCount < 6) return -1;

        ensureFixtureVertsCapacity(floatCount);

        int vertexCount = physicsService.computeShapeVerticesWU(bodyEid, fixture, tmpFixtureVerts);
        if (vertexCount < 3) return -1;

        remapPhysicsPoints(bodyEid, tmpFixtureVerts, vertexCount);
        applyDisplayOffset(bodyEid, tmpFixtureVerts);

        return games.pixscape.studio.service.geometry.PolygonEditSession.pickVertex(
                coordSpaces.worldUnitsPerPixel(),
                tmpFixtureVerts,
                vertexCount,
                mx,
                my,
                HOVER_TOLER_PX,
                GizmoDrawHelper.SHAPE_VERTEX_HANDLE_SIZE_PX
        );
    }

    private boolean tryBeginPolygonVertexMove(float mx, float my) {
        if (!isExplicitPhysicsEditMode()) return false;
        if (hoveredPolygonVertexIndex < 0) return false;
        if (physicsService == null) return false;

        int bodyEid = physicsSelectionService.getFocusedBodyEid();
        int physicsShapeId = physicsSelectionService.getSelectedPhysicsShapeId();
        if (bodyEid < 0 || physicsShapeId <= 0L) return false;
        if (!isFixtureGeometryEditable(world, bodyEid, physicsShapeId)) return false;

        PhysicsShapeData fixture = getSelectedFixture(bodyEid, physicsShapeId);
        if (fixture == null || fixture.geometry.shapeType != PhysicsGeometryData.SHAPE_POLYGON) return false;
        if (fixture.geometry.polygonVertices == null) return false;

        int base = hoveredPolygonVertexIndex * 2;
        if (base < 0 || base + 1 >= fixture.geometry.polygonVertices.length) return false;

        movingPolygonVertexActive = true;
        polygonVertexHistoryRevision = historyManager.getMutationRevision();
        movingPolygonVertexBodyEid = bodyEid;
        movingPolygonVertexFixtureId = physicsShapeId;
        movingPolygonVertexIndex = hoveredPolygonVertexIndex;

        int length = fixture.geometry.polygonVertexCount * 2;
        float[] vertices = fixture.geometry.polygonVertices;
        polygonDrawSession.beginDrag(vertices.length == length ? vertices : java.util.Arrays.copyOf(vertices, length),
                movingPolygonVertexIndex);

        oldDrag.set(mx, my);
        return true;
    }

    private void applyDisplayOffset(int entityId, float[] verts, int vertexCount) {
        if (displayOffsetResolver != null) {
            displayOffsetResolver.addTo(entityId, verts, vertexCount);
        }
    }

    /**
     * Converts authored Physics-service geometry into Studio's resolved logical Body pose.
     */
    private void remapPhysicsPoint(int bodyEid, Vector2 point) {
        if (resolvedPhysicsPose != null) {
            resolvedPhysicsPose.remapAuthoredWorldPoint(bodyEid, point);
        }
    }

    /**
     * Converts authored Physics-service geometry into Studio's resolved logical Body pose.
     */
    private void remapPhysicsPoints(int bodyEid, float[] points, int pointCount) {
        if (resolvedPhysicsPose != null) {
            resolvedPhysicsPose.remapAuthoredWorldPoints(bodyEid, points, pointCount);
        }
    }

    private boolean computeResolvedBodyAnchor(
            int bodyEid, float localX_m, float localY_m, Vector2 out) {
        if (resolvedPhysicsPose == null) return false;
        if (!resolvedPhysicsPose.resolve(bodyEid, tmpResolvedPhysicsPose)) return false;
        float ppm = resolvePixelsPerMeter();
        float cos = MathUtils.cos(tmpResolvedPhysicsPose.rotationRad);
        float sin = MathUtils.sin(tmpResolvedPhysicsPose.rotationRad);
        out.set(tmpResolvedPhysicsPose.x + (localX_m * cos - localY_m * sin) * ppm,
                tmpResolvedPhysicsPose.y + (localX_m * sin + localY_m * cos) * ppm);
        return true;
    }

    private void onPolygonVertexDragging(float mx, float my) {
        if (!movingPolygonVertexActive) return;

        PhysicsShapeData fixture = getSelectedFixture(movingPolygonVertexBodyEid, movingPolygonVertexFixtureId);
        if (fixture == null || fixture.geometry.shapeType != PhysicsGeometryData.SHAPE_POLYGON) return;
        if (fixture.geometry.polygonVertices == null) return;

        int base = movingPolygonVertexIndex * 2;
        if (base < 0 || base + 1 >= fixture.geometry.polygonVertices.length) return;

        polygonLocalMeters(movingPolygonVertexBodyEid, fixture.geometry, mx, my, tmpA);
        polygonDrawSession.dragTo(tmpA.x, tmpA.y);
    }

    /** Invert the same body and shape transforms used to draw the source handles. */
    private void polygonLocalMeters(int body, PhysicsGeometryData geometry, float x, float y, Vector2 out) {
        worldToBodyLocalPx(body, x, y, out);
        out.set(physicsService.pxToM(out.x), physicsService.pxToM(out.y));
        if (geometry != null) {
            out.sub(geometry.offsetX, geometry.offsetY);
            float angle = geometry.angleDegrees * MathUtils.degreesToRadians;
            float cos = MathUtils.cos(angle);
            float sin = MathUtils.sin(angle);
            out.set(out.x * cos + out.y * sin, out.y * cos - out.x * sin);
        }
    }

    private static float[] copyVerts(float[] verts, int count) {
        int floatCount = Math.max(0, count) * 2;
        float[] out = new float[floatCount];

        if (verts != null && floatCount > 0) {
            System.arraycopy(verts, 0, out, 0, Math.min(floatCount, verts.length));
        }

        return out;
    }

    private void onPolygonVertexReleased() {
        if (!movingPolygonVertexActive) return;

        PhysicsShapeData fixture = getSelectedFixture(movingPolygonVertexBodyEid, movingPolygonVertexFixtureId);
        if (fixture == null || fixture.geometry.shapeType != PhysicsGeometryData.SHAPE_POLYGON || fixture.geometry.polygonVertices == null) {
            clearPolygonVertexMoveState();
            return;
        }

        int base = movingPolygonVertexIndex * 2;
        if (base < 0 || base + 1 >= fixture.geometry.polygonVertices.length) {
            clearPolygonVertexMoveState();
            return;
        }

        float[] candidate = polygonDrawSession.dragCandidate();
        PolygonBuildResult validation = PhysicsPolygonAuthoringService.buildFromSource(
                candidate, candidate.length / 2, fixture.geometry);
        if (validation != null && validation.isValid()) {
            ReplacePolygonVerticesCommand cmd = new ReplacePolygonVerticesCommand(world, historyIds,
                    physicsSelectionService, movingPolygonVertexBodyEid, movingPolygonVertexFixtureId,
                    polygonDrawSession.dragBefore(), candidate.length / 2, candidate, candidate.length / 2);
            if (!cmd.isNoop()) {
                historyManager.execute(cmd);
            }
        } else {
            Gdx.app.error("PickingSystem", "Polygon rejected: " + (validation == null ? "Invalid polygon." : validation.message()));
        }

        clearPolygonVertexMoveState();
    }

    private void clearPolygonVertexMoveState() {
        if (polygonDrawSession != null) {
            polygonDrawSession.cancelDrag();
        }
        movingPolygonVertexActive = false;
        movingPolygonVertexBodyEid = -1;
        movingPolygonVertexFixtureId = PhysicsSelectionService.NO_SHAPE;
        movingPolygonVertexIndex = -1;

    }

    private void commitPolygonDrawSession() {
        if (polygonDrawSession == null || !polygonDrawSession.isValidPolygon()) {
            if (polygonDrawSession != null) {
                polygonDrawSession.cancel();
            }
            return;
        }

        int bodyEid = polygonDrawSession.getBodyEid();
        if (bodyEid < 0 || physicsService == null || !physicsService.isAvailable()) {
            polygonDrawSession.cancel();
            return;
        }

        int vertexCount = polygonDrawSession.pointCount();
        if (vertexCount < 3) {
            polygonDrawSession.cancel();
            return;
        }

        int physicsShapeId = (int) polygonDrawSession.getFixtureId();
        PhysicsShapeData existing = getSelectedFixture(bodyEid, physicsShapeId);
        var pose = existing == null ? null : existing.geometry;
        float[] localVertsM = polygonSessionToBodyLocalMeters(bodyEid, pose);
        if (localVertsM == null || localVertsM.length < vertexCount * 2) {
            polygonDrawSession.cancel();
            return;
        }

        PolygonBuildResult build = PhysicsPolygonAuthoringService.buildFromSource(localVertsM, vertexCount, pose);

        if (build == null || !build.isValid()) {
            String message = build != null ? build.message() : "Invalid polygon.";
            Gdx.app.error("PickingSystem", "Polygon rejected: " + message);

            // Explicitly reject this case.
            // Keep the session active but reopen the outline to allow correction/redrawing.
            polygonDrawSession.reset();
            return;
        }

        if (existing != null) {
            ReplacePolygonVerticesCommand command = new ReplacePolygonVerticesCommand(
                    world,
                    historyIds,
                    physicsSelectionService,
                    bodyEid,
                    physicsShapeId,
                    existing.geometry.polygonVertices,
                    existing.geometry.polygonVertexCount,
                    localVertsM,
                    vertexCount
            );
            if (!command.isNoop()) {
                historyManager.execute(command);
            }
        } else {
            PhysicsShapeData polygon = resolvePolygonMaterialSource(bodyEid, physicsShapeId);
            polygon.geometry.shapeType = PhysicsGeometryData.SHAPE_POLYGON;
            polygon.geometry.polygonVertices = copyVerts(localVertsM, vertexCount);
            polygon.geometry.polygonVertexCount = vertexCount;
            historyManager.execute(new AddFixtureCommand(
                    world,
                    historyIds,
                    physicsSelectionService,
                    physicsService,
                    bodyEid,
                    polygon,
                    -1
            ));
        }

        polygonDrawSession.cancel();
    }

    private PhysicsShapeData resolvePolygonMaterialSource(int bodyEid, int physicsShapeId) {
        PhysicsShapeData selected = physicsShapeId > 0L
                ? getSelectedFixture(bodyEid, physicsShapeId)
                : null;

        if (selected != null) {
            return selected.copy();
        }

        PhysicsShapeData fallback = PhysicsService.createDefaultShape(
                physicsShapeId > 0 ? physicsShapeId : 1);
        fallback.geometry.shapeType = PhysicsGeometryData.SHAPE_POLYGON;
        fallback.geometry.offsetX = 0f;
        fallback.geometry.offsetY = 0f;
        fallback.geometry.angleDegrees = 0f;
        fallback.geometry.polygonVertices = new float[0];
        fallback.geometry.polygonVertexCount = 0;

        return fallback;
    }

    private float[] polygonSessionToBodyLocalMeters(int bodyEid, PhysicsGeometryData pose) {
        if (polygonDrawSession == null || polygonDrawSession.pointCount() < 3) {
            return new float[0];
        }

        int count = polygonDrawSession.pointCount();
        float[] out = new float[count * 2];

        Array<Vector2> points = polygonDrawSession.points();
        if (points == null || points.size < count) {
            return new float[0];
        }

        for (int i = 0; i < count; i++) {
            Vector2 p = points.get(i);
            if (p == null) {
                return new float[0];
            }

            polygonLocalMeters(bodyEid, pose, p.x, p.y, tmpPolygonLocalPx);
            out[i * 2] = tmpPolygonLocalPx.x;
            out[i * 2 + 1] = tmpPolygonLocalPx.y;
        }

        return out;
    }

    private boolean processPolygonDrawMode(float mx, float my, boolean leftPressed) {
        if (polygonDrawSession == null || !polygonDrawSession.isActive()) {
            return false;
        }

        // Polygon mode takes over the viewport
        cancelLassoIfNeeded();
        if (selectionService != null) selectionService.clearHoveredEntity();
        physicsSelectionService.clearHover();

        var action = polygonDrawSession.drawInput(mx, my,
                leftPressed && !isPointerOverUI(),
                Gdx.input.isKeyJustPressed(Input.Keys.BACKSPACE) && !isPointerOverUI(),
                Gdx.input.isKeyJustPressed(Input.Keys.ESCAPE),
                coordSpaces.pixelsToWorld(GizmoDrawHelper.SHAPE_VERTEX_HANDLE_SIZE_PX * .5f + HOVER_TOLER_PX));
        if (action == games.pixscape.studio.service.geometry.PolygonEditSession.DrawAction.CLOSED) {
            commitPolygonDrawSession();
        }
        resetPressState();

        return true;
    }

    private boolean hasAuthoringFixtures(int bodyEid) {
        PhysicsShapesComponent fixtures = mFixDefs != null ? mFixDefs.getSafe(bodyEid, null) : null;
        return fixtures != null && fixtures.shapes != null && fixtures.shapes.size > 0;
    }

    private PhysicsFixturePickingService.PickResult pickFixtureOnBody(
            int bodyEid, float mouseX, float mouseY, float tolWorld) {
        if (!isFixtureBodyPickCandidate(bodyEid)) {
            return new PhysicsFixturePickingService.PickResult();
        }
        tmp2Vec.set(mouseX, mouseY);
        removeDisplayOffset(bodyEid, tmp2Vec);
        return fixturePickingService.pick(bodyEid, tmp2Vec.x, tmp2Vec.y, tolWorld);
    }

    private FixtureHit findTopmostFixtureHit(float mouseX, float mouseY, float tolWorld) {
        EntitySubscription sub = world.getAspectSubscriptionManager().get(
                Aspect.all(PhysicsShapesComponent.class)
        );
        IntBag bag = sub.getEntities();
        int[] data = bag.getData();

        int bestBody = -1;
        int bestPhysicsShapeId = PhysicsSelectionService.NO_SHAPE;
        int bestPartIndex = PhysicsSelectionService.NO_PART;
        int bestLayer = Integer.MIN_VALUE;
        int bestZ = Integer.MIN_VALUE;

        for (int i = 0, n = bag.size(); i < n; i++) {
            int bodyEid = data[i];
            if (bodyEid == -1) continue;
            if (!isFixtureBodyPickCandidate(bodyEid)) continue;

            PhysicsFixturePickingService.PickResult hit =
                    pickFixtureOnBody(bodyEid, mouseX, mouseY, tolWorld);
            if (!hit.hit()) continue;

            int layer = layerOf(bodyEid);
            int z = zOf(bodyEid);
            if (!isBetterHit(bestBody, bestLayer, bestZ, bodyEid, layer, z)) continue;

            bestBody = bodyEid;
            bestPhysicsShapeId = hit.physicsShapeId;
            bestPartIndex = hit.partIndex;
            bestLayer = layer;
            bestZ = z;
        }

        return bestPhysicsShapeId > 0
                ? new FixtureHit(bestBody, bestPhysicsShapeId, bestPartIndex) : null;
    }

    private boolean isFixturePickingEnabled() {
        return physicsService != null
                && isExplicitPhysicsEditMode();
    }

    private boolean isJointPickingEnabled() {
        return physicsService != null
                && physicsService.isAvailable()
                && isExplicitPhysicsEditMode();
    }

    private boolean isFixtureBodyPickCandidate(int bodyEid) {
        return bodyEid >= 0
                && physicsService != null
                && (mJointBase == null || !mJointBase.has(bodyEid))
                && hasAuthoringFixtures(bodyEid)
                && isSelectableInViewport(bodyEid);
    }

    private boolean computeMotorJointLineForPicking(int jointEid, PhysicsJointComponent base, Vector2 outA, Vector2 outB) {
        if (physicsService == null || base == null) return false;

        PhysicsMotorJointComponent motor = world.getMapper(PhysicsMotorJointComponent.class).getSafe(jointEid, null);
        if (motor == null) return false;

        int aEid = base.aEid;
        if (aEid < 0 || resolvedPhysicsPose == null
                || !resolvedPhysicsPose.resolve(aEid, tmpResolvedPhysicsPose)) return false;

        float ppm = resolvePixelsPerMeter();

        float cos = MathUtils.cos(tmpResolvedPhysicsPose.rotationRad);
        float sin = MathUtils.sin(tmpResolvedPhysicsPose.rotationRad);

        float dxWu = motor.linearOffsetX * ppm;
        float dyWu = motor.linearOffsetY * ppm;

        float targetX = tmpResolvedPhysicsPose.x + dxWu * cos - dyWu * sin;
        float targetY = tmpResolvedPhysicsPose.y + dxWu * sin + dyWu * cos;

        outA.set(tmpResolvedPhysicsPose.x, tmpResolvedPhysicsPose.y);
        outB.set(targetX, targetY);

        applyDisplayOffset(aEid, outA);
        applyDisplayOffset(aEid, outB);
        return true;
    }

    private boolean computePulleyJointForPicking(int jointEid,
                                                 PhysicsJointComponent base,
                                                 Vector2 outGroundA,
                                                 Vector2 outAnchorA,
                                                 Vector2 outGroundB,
                                                 Vector2 outAnchorB) {
        if (physicsService == null || base == null) return false;

        PhysicsPulleyJointComponent pulley = mPulley.getSafe(jointEid, null);
        if (pulley == null) return false;

        int aEid = base.aEid;
        int bEid = base.bEid;
        if (aEid < 0 || bEid < 0 || aEid == bEid) return false;

        float ppm = resolvePixelsPerMeter();

        outGroundA.set(pulley.groundAx * ppm, pulley.groundAy * ppm);
        outGroundB.set(pulley.groundBx * ppm, pulley.groundBy * ppm);

        if (!computeResolvedBodyAnchor(aEid, base.anchorAx, base.anchorAy, outAnchorA)
                || !computeResolvedBodyAnchor(bEid, base.anchorBx, base.anchorBy, outAnchorB)) return false;

        applyDisplayOffset(aEid, outGroundA);
        applyDisplayOffset(aEid, outAnchorA);
        applyDisplayOffset(bEid, outGroundB);
        applyDisplayOffset(bEid, outAnchorB);

        return true;
    }

    private boolean computeGearJointLineForPicking(int jointEid, PhysicsJointComponent base, Vector2 outA, Vector2 outB) {
        if (physicsService == null || base == null) return false;

        PhysicsGearJointComponent gear = mGear.getSafe(jointEid, null);
        if (gear == null) return false;

        PhysicsJointComponent src1 = mJointBase.getSafe(gear.joint1Eid, null);
        PhysicsJointComponent src2 = mJointBase.getSafe(gear.joint2Eid, null);
        if (src1 == null || src2 == null) return false;

        boolean ok1 = false;
        boolean ok2 = false;

        if (src1.type == PhysicsJointComponent.TYPE_REVOLUTE) {
            ok1 = physicsService.computeRevoluteJointPivotWU(gear.joint1Eid, outA);
            if (ok1) {
                applyDisplayOffset(src1.aEid, outA);
            }
        } else if (src1.type == PhysicsJointComponent.TYPE_PRISMATIC) {
            ok1 = physicsService.computePrismaticJointPivotWU(gear.joint1Eid, outA);
            if (ok1) {
                applyDisplayOffset(src1.aEid, outA);
            }
        }

        if (src2.type == PhysicsJointComponent.TYPE_REVOLUTE) {
            ok2 = physicsService.computeRevoluteJointPivotWU(gear.joint2Eid, outB);
            if (ok2) {
                applyDisplayOffset(src2.aEid, outB);
            }
        } else if (src2.type == PhysicsJointComponent.TYPE_PRISMATIC) {
            ok2 = physicsService.computePrismaticJointPivotWU(gear.joint2Eid, outB);
            if (ok2) {
                applyDisplayOffset(src2.aEid, outB);
            }
        }

        return ok1 && ok2;
    }

    private float resolvePixelsPerMeter() {
        return physicsService != null && physicsService.isAvailable()
                ? 1f / physicsService.pxToM(1f) : 100f;
    }

    private record FixtureHit(int bodyEid, int physicsShapeId, int partIndex) {
    }

    private void beginHandleDragIfPossible(float mx, float my,
                                           InputManipulationContext.Handle hovered,
                                           IntArray viewportSel) {
        lastPressHit = null;

        if (viewportSel.size != 1) return;

        int e0 = viewportSel.get(0);
        if (isLightEntity(e0)) return;
        TransformComponent t0 = mT.get(e0);
        if (t0 == null) return;
        if (hovered != InputManipulationContext.Handle.ROTATE
                && GameObjectHierarchyCommandSupport.isPhysicsAncestorScaleLocked(world, e0)) {
            return;
        }

        gizmoHistoryIds.clear();
        gizmoBefore.clear();

        for (int i = 0; i < viewportSel.size; i++) {
            int e = viewportSel.get(i);
            if (!world.getEntityManager().isActive(e)) continue;

            TransformComponent t = mT.get(e);
            if (t == null) continue;

            long historyId = historyIds.ensureForEntity(e);
            gizmoHistoryIds.add(historyId);
            gizmoBefore.add(GizmoTransformCommand.Snapshot.of(t));
        }

        if (hovered == InputManipulationContext.Handle.ROTATE) {
            float px = manipulationPivotX(e0, t0);
            float py = manipulationPivotY(e0, t0);
            tmp2Vec.set(px, py);
            applyDisplayOffset(e0, tmp2Vec);
            ctx.beginRotate(tmp2Vec.x, tmp2Vec.y, mx, my, t0.rotationRad);
        } else {
            ctx.beginResize(hovered, mx, my, t0.scaleX, t0.scaleY);
        }
    }

    private void onClickReleased() {
        if (deferredGameObjectChildClick != null && deferredGameObjectChildClick >= 0) {
            int child = deferredGameObjectChildClick;
            deferredGameObjectChildClick = null;
            activateLayerForEntity(child);
            selectionService.selectOnly(child);
            return;
        }
        if (lastPressHit != null && lastPressHit >= 0) {
            if (lastPressCtrl) {
                activateLayerForEntity(lastPressHit);
                selectionService.toggle(lastPressHit);
                return;
            }

            if (shouldToggleQuadEdit(
                    false,
                    lastPressOnHandle,
                    false,
                    pressHitWasAlreadySelected,
                    selectionService.isOnlySelected(lastPressHit),
                    selectionService.isQuadEditEligible(lastPressHit),
                    selectionService.isEntityEditingContext())) {
                selectionService.toggleQuadEdit(lastPressHit);
            }
        }
    }

    static boolean shouldToggleQuadEdit(boolean moved,
                                        boolean pressedHandle,
                                        boolean ctrl,
                                        boolean hitWasAlreadySelected,
                                        boolean sameSingleSelection,
                                        boolean eligible,
                                        boolean entityEditingContext) {
        return !moved
                && !pressedHandle
                && !ctrl
                && hitWasAlreadySelected
                && sameSingleSelection
                && eligible
                && entityEditingContext;
    }

    static boolean shouldDetectEntityTransformHandles(int selectionSize, boolean quadEditMode) {
        return selectionSize == 1 && !quadEditMode;
    }

    private void onGizmoDragging(float mx, float my, int e0, boolean leftReleased) {
        ctx.updateDrag(mx, my);

        if (e0 != -1) {
            if (ctx.mode() == InputManipulationContext.Mode.HANDLE_ROTATE
                    || ctx.activeHandle() == InputManipulationContext.Handle.ROTATE) {
                applyRotate(e0, mx, my);
            } else {
                applyResize(e0, mx, my, ctx.activeHandle());
            }
        }

        if (!leftReleased) return;

        TransformOp type =
                (ctx.mode() == InputManipulationContext.Mode.HANDLE_ROTATE
                        || ctx.activeHandle() == InputManipulationContext.Handle.ROTATE)
                        ? TransformOp.ROTATE
                        : TransformOp.SCALE;

        GizmoTransformCommand cmd = new GizmoTransformCommand(world, historyIds, type);
        for (int i = 0; i < gizmoHistoryIds.size; i++) {
            long historyId = gizmoHistoryIds.get(i);
            GizmoTransformCommand.Snapshot before = gizmoBefore.get(i);
            GizmoTransformCommand.Snapshot after =
                    GizmoTransformCommand.Snapshot.of(
                            Objects.requireNonNull(findTransformByHistoryId(historyId))
                    );
            cmd.addEntry(historyId, before, after);
        }

        gizmoHistoryIds.clear();
        gizmoBefore.clear();

        if (e0 != -1) {
            EventFlow.i().publish(new EventFlow.EntityChanged(e0, ctx.currentOp(), MY_TAG));
        }

        ctx.end();

        if (!cmd.isNoop()) {
            historyManager.execute(cmd);
        }
    }

    private void onLassoDragging(float mx, float my) {
        lassoEnd.set(mx, my);
        if (gizmoSystem != null) {
            gizmoSystem.setLassoRect(true, lassoStart.x, lassoStart.y, lassoEnd.x, lassoEnd.y);
        }
    }

    private void onLassoReleased() {
        applyLassoSelection();
        lassoActive = false;

        if (gizmoSystem != null) {
            gizmoSystem.setLassoRect(false, 0f, 0f, 0f, 0f);
        }
    }

    private void applyLassoSelection() {
        float x0 = lassoStart.x;
        float y0 = lassoStart.y;
        float x1 = lassoEnd.x;
        float y1 = lassoEnd.y;

        float minX = Math.min(x0, x1);
        float maxX = Math.max(x0, x1);
        float minY = Math.min(y0, y1);
        float maxY = Math.max(y0, y1);

        IntArray hits = new IntArray();

        IntBag bag = selectableObbSubscription.getEntities();
        int[] data = bag.getData();

        for (int i = 0, n = bag.size(); i < n; i++) {
            int e = data[i];

            if (!isSelectableInViewport(e)) continue;

            float[] obb = computeOBBWorldCorners(e);
            if (obb == null) continue;

            float cx = (obb[0] + obb[4]) * 0.5f;
            float cy = (obb[1] + obb[5]) * 0.5f;

            if (cx >= minX && cx <= maxX && cy >= minY && cy <= maxY) {
                hits.add(e);
            }
        }

        IntBag particleBag = particleSubscription.getEntities();
        int[] particleData = particleBag.getData();
        for (int i = 0, n = particleBag.size(); i < n; i++) {
            int e = particleData[i];
            if (!isSelectableInViewport(e)) continue;
            TransformComponent transform = mT.getSafe(e, null);
            if (transform != null && isPointInsideLasso(
                    transform.x, transform.y, minX, minY, maxX, maxY)) {
                hits.add(e);
            }
        }

        if (hits.size == 0) {
            selectionService.clearSelection();
            return;
        }

        selectionService.selectOnly(hits.get(0));
        for (int i = 1; i < hits.size; i++) {
            selectionService.toggle(hits.get(i));
        }
    }

    private boolean onFreeMoveDragging(float mx, float my, IntArray viewportSel) {
        if (isExplicitPhysicsEditMode()) return false;
        if (viewportSel.size == 0) return false;
        if (!pressStartedOnSelection) return false;
        if (lastPressOnHandle) return false;
        if (lassoActive) return false;

        float dx = mx - oldDrag.x;
        float dy = my - oldDrag.y;

        if (!translatingActive) {
            if (!reachedFreeMoveThreshold(
                    dx,
                    dy,
                    coordSpaces.worldUnitsPerPixel())) {
                return false;
            }
            translatingActive = true;
            gizmoHistoryIds.clear();
            gizmoBefore.clear();

            for (int i = 0; i < viewportSel.size; i++) {
                int e = viewportSel.get(i);
                if (!world.getEntityManager().isActive(e)) continue;

                TransformComponent t = mT.get(e);
                if (t == null) continue;

                long historyId = historyIds.ensureForEntity(e);
                gizmoHistoryIds.add(historyId);
                gizmoBefore.add(GizmoTransformCommand.Snapshot.of(t));
            }
        }

        for (int i = 0; i < viewportSel.size; i++) {
            int e = viewportSel.get(i);
            if (!world.getEntityManager().isActive(e)) continue;

            TransformComponent t = mT.get(e);
            if (t == null) continue;

            if (isLightEntity(e) && gameObjectHierarchy != null) {
                int parent = gameObjectHierarchy.topology().parentEntityId[e];
                LightGizmoGeometry.localGroundDelta(gameObjectHierarchy.worldTransforms(), parent, dx, dy, tmp2Vec);
                t.x += tmp2Vec.x;
                t.y += tmp2Vec.y;
            } else {
                t.x += dx;
                t.y += dy;
            }
            if (dirty != null) dirty.geometry(e, GeometryDirty.POSITION);
        }

        oldDrag.set(mx, my);
        return false;
    }

    static boolean reachedFreeMoveThreshold(float dx,
                                            float dy,
                                            float worldUnitsPerPixel) {
        float thresholdWorld = FREE_MOVE_DRAG_THRESHOLD_PX * worldUnitsPerPixel;
        return dx * dx + dy * dy >= thresholdWorld * thresholdWorld;
    }

    private boolean onFreeMoveReleased(IntArray viewportSel) {
        if (!translatingActive) return false;

        GizmoTransformCommand cmd = new GizmoTransformCommand(world, historyIds, TransformOp.MOVE);

        for (int i = 0; i < gizmoHistoryIds.size; i++) {
            long historyId = gizmoHistoryIds.get(i);
            GizmoTransformCommand.Snapshot before = gizmoBefore.get(i);
            GizmoTransformCommand.Snapshot after =
                    GizmoTransformCommand.Snapshot.of(
                            Objects.requireNonNull(findTransformByHistoryId(historyId))
                    );
            cmd.addEntry(historyId, before, after);
        }

        gizmoHistoryIds.clear();
        gizmoBefore.clear();
        translatingActive = false;

        if (!cmd.isNoop()) {
            historyManager.execute(cmd);
            if (viewportSel.size == 1) {
                EventFlow.i().publish(new EventFlow.EntityChanged(viewportSel.get(0), TransformOp.MOVE, MY_TAG));
            }
        }

        return true;
    }

    private PhysicsShapeData getSelectedFixture(int bodyEid, int physicsShapeId) {
        if (bodyEid < 0 || physicsShapeId <= 0L) return null;
        PhysicsShapesComponent fixtures = mFixDefs != null ? mFixDefs.getSafe(bodyEid, null) : null;
        if (fixtures == null || fixtures.shapes == null || fixtures.shapes.size == 0) {
            return null;
        }

        for (int i = 0, n = fixtures.shapes.size; i < n; i++) {
            PhysicsShapeData fixture = fixtures.shapes.get(i);
            if (fixture == null) continue;
            if (fixture.physicsShapeId == physicsShapeId) return fixture;
        }
        return null;
    }

    private boolean tryBeginFixtureMove(float mx, float my) {
        if (!isExplicitPhysicsEditMode()) return false;
        if (physicsService == null || !physicsService.isAvailable()) return false;

        int bodyEid = physicsSelectionService.getFocusedBodyEid();
        int physicsShapeId = physicsSelectionService.getSelectedPhysicsShapeId();
        if (bodyEid < 0 || physicsShapeId <= 0L) return false;

        PhysicsShapeData fixture = getSelectedFixture(bodyEid, physicsShapeId);
        if (fixture == null) return false;

        float tolWorld = PICK_TOLERANCE_PX * coordSpaces.worldUnitsPerPixel();
        PhysicsFixturePickingService.PickResult picked =
                pickFixtureOnBody(bodyEid, mx, my, tolWorld);
        if (picked.physicsShapeId == physicsShapeId
                && !isFixtureGeometryEditable(world, bodyEid, physicsShapeId)) return false;

        if (picked.physicsShapeId != physicsShapeId) return false;

        movingFixtureActive = true;

        movingFixtureBodyEid = bodyEid;
        movingFixtureId = physicsShapeId;
        movingFixtureBeforeOffsetX = fixture.geometry.offsetX;
        movingFixtureBeforeOffsetY = fixture.geometry.offsetY;

        oldDrag.set(mx, my);
        return true;
    }

    private boolean onFixtureMoveDragging(float mx, float my) {
        if (!movingFixtureActive) return false;

        PhysicsShapeData fixture = getSelectedFixture(movingFixtureBodyEid, movingFixtureId);
        if (fixture == null || resolvedPhysicsPose == null
                || !resolvedPhysicsPose.resolve(movingFixtureBodyEid, tmpResolvedPhysicsPose)) return false;

        float dxWorld = mx - oldDrag.x;
        float dyWorld = my - oldDrag.y;
        if (dxWorld == 0f && dyWorld == 0f) return true;

        float cos = MathUtils.cos(tmpResolvedPhysicsPose.rotationRad);
        float sin = MathUtils.sin(tmpResolvedPhysicsPose.rotationRad);

        // monde -> local body
        float dxLocalPx = dxWorld * cos + dyWorld * sin;
        float dyLocalPx = -dxWorld * sin + dyWorld * cos;

        // fixture offsets stored in local Box2D authoring meters
        Array<PhysicsShapeData> candidate =
                FixtureCommandSupport.copyFixtures(world, movingFixtureBodyEid);
        int index = indexOfPhysicsShape(candidate, movingFixtureId);
        if (index < 0) return false;
        PhysicsGeometryData geometry = candidate.get(index).geometry;
        geometry.offsetX += physicsService.pxToM(dxLocalPx);
        geometry.offsetY += physicsService.pxToM(dyLocalPx);
        FixtureCommandSupport.prepareAndPublish(world, movingFixtureBodyEid, candidate);

        FixtureCommandSupport.markDirty(world, movingFixtureBodyEid);
        oldDrag.set(mx, my);
        return true;
    }

    private boolean onFixtureMoveReleased() {
        if (!movingFixtureActive) return false;

        PhysicsShapeData fixture = getSelectedFixture(movingFixtureBodyEid, movingFixtureId);
        if (fixture == null) {
            clearFixtureMoveState();
            return true;
        }

        float afterOffsetX = fixture.geometry.offsetX;
        float afterOffsetY = fixture.geometry.offsetY;

        MoveFixtureCommand cmd = new MoveFixtureCommand(
                world,
                historyIds,
                physicsSelectionService,
                movingFixtureBodyEid,
                movingFixtureId,
                movingFixtureBeforeOffsetX,
                movingFixtureBeforeOffsetY,
                afterOffsetX,
                afterOffsetY
        );

        if (!cmd.isNoop()) {
            historyManager.execute(cmd);
        } else {
            FixtureCommandSupport.markDirty(world, movingFixtureBodyEid);
            FixtureCommandSupport.publishStructureChanged(movingFixtureBodyEid, this);
        }

        clearFixtureMoveState();
        return true;
    }

    private void clearFixtureMoveState() {
        movingFixtureActive = false;
        movingFixtureBodyEid = -1;
        movingFixtureId = PhysicsSelectionService.NO_SHAPE;

        movingFixtureBeforeOffsetX = 0f;
        movingFixtureBeforeOffsetY = 0f;

    }

    private boolean isExplicitPhysicsEditMode() {
        return physicsSelectionService.isPhysicsEditingActive();
    }

    static boolean isFixtureGeometryEditable(World world, int bodyEid, int physicsShapeId) {
        if (world == null || bodyEid < 0 || physicsShapeId <= 0) return false;
        PhysicsShapesComponent shapes =
                world.getMapper(PhysicsShapesComponent.class).getSafe(bodyEid, null);
        if (shapes == null) return false;
        int index = indexOfPhysicsShape(shapes.shapes, physicsShapeId);
        return index >= 0
                && shapes.shapes.get(index) != null
                && shapes.shapes.get(index).geometry != null;
    }

    private static int indexOfPhysicsShape(
            Array<PhysicsShapeData> shapes, int physicsShapeId) {
        if (shapes == null) return -1;
        for (int i = 0; i < shapes.size; i++) {
            PhysicsShapeData shape = shapes.get(i);
            if (shape != null && shape.physicsShapeId == physicsShapeId) return i;
        }
        return -1;
    }

    private boolean isInSelection(IntArray sel, int e) {
        for (int i = 0, n = sel.size; i < n; i++) {
            if (sel.get(i) == e) return true;
        }
        return false;
    }

    private boolean isSelectableInViewport(int e) {
        if (selectionService != null) {
            return selectionService.isSelectableInPublishedViewport(e);
        }
        return !mVis.has(e) || mVis.get(e).isVisible();
    }

    private IntArray filterSelectableInViewport(IntArray selection) {
        if (selectionService == null) return selection;

        IntArray filtered = new IntArray(selection.size);
        for (int i = 0, n = selection.size; i < n; i++) {
            int e = selection.get(i);
            if (selectionService.isSelectableInPublishedViewport(e)) {
                filtered.add(e);
            }
        }
        return filtered;
    }

    private TransformComponent findTransformByHistoryId(long historyId) {
        int e = historyIds.entityOfHistoryId(historyId);
        if (e == -1 || !world.getEntityManager().isActive(e)) return null;
        return mT.get(e);
    }

    private void applyResize(int e0, float mx, float my, InputManipulationContext.Handle handle) {
        TransformComponent t = mT.get(e0);
        if (t != null && mGameObject.has(e0)) {
            applyGameObjectUniformResize(e0, t, mx, my, handle);
            return;
        }
        DimensionsComponent d = mDim.get(e0);
        if (t == null || d == null) return;

        float w0 = d.width;
        float h0 = d.height;
        boolean canScaleX = w0 != 0f;
        boolean canScaleY = h0 != 0f;
        if (!canScaleX && !canScaleY) return;

        float cx = transformPivotX(t);
        float cy = transformPivotY(t);
        tmp2Vec.set(cx, cy);
        applyDisplayOffset(e0, tmp2Vec);
        cx = tmp2Vec.x;
        cy = tmp2Vec.y;

        float cos = MathUtils.cos(t.rotationRad);
        float sin = MathUtils.sin(t.rotationRad);

        float dx = mx - cx;
        float dy = my - cy;
        float mxLocal = worldDeltaToLocalX(dx, dy, cos, sin);
        float myLocal = worldDeltaToLocalY(dx, dy, cos, sin);

        float sx0w = ctx.dragStartMouseX();
        float sy0w = ctx.dragStartMouseY();
        float dx0 = sx0w - cx;
        float dy0 = sy0w - cy;
        float mxLocal0 = worldDeltaToLocalX(dx0, dy0, cos, sin);
        float myLocal0 = worldDeltaToLocalY(dx0, dy0, cos, sin);

        float deltaX = mxLocal - mxLocal0;
        float deltaY = myLocal - myLocal0;

        float baseSx = ctx.scaleXstart();
        float baseSy = ctx.scaleYstart();

        final float minScale = 0.01f;

        float sx = baseSx;
        float sy = baseSy;

        switch (handle) {
            case E -> {
                sx = resizedScale(baseSx, deltaX, w0);
            }
            case W -> {
                sx = resizedScale(baseSx, -deltaX, w0);
            }
            case N -> {
                sy = resizedScale(baseSy, deltaY, h0);
            }
            case S -> {
                sy = resizedScale(baseSy, -deltaY, h0);
            }
            case NE -> {
                sx = resizedScale(baseSx, deltaX, w0);
                sy = resizedScale(baseSy, deltaY, h0);
            }
            case NW -> {
                sx = resizedScale(baseSx, -deltaX, w0);
                sy = resizedScale(baseSy, deltaY, h0);
            }
            case SE -> {
                sx = resizedScale(baseSx, deltaX, w0);
                sy = resizedScale(baseSy, -deltaY, h0);
            }
            case SW -> {
                sx = resizedScale(baseSx, -deltaX, w0);
                sy = resizedScale(baseSy, -deltaY, h0);
            }
            default -> {
                return;
            }
        }

        boolean affectsX = canScaleX && resizeHandleAffectsX(handle);
        boolean affectsY = canScaleY && resizeHandleAffectsY(handle);
        if (!affectsX && !affectsY) return;

        if (affectsX) {
            sx = clampScaleAwayFromZero(sx, baseSx, minScale);
        } else {
            sx = baseSx;
        }

        if (affectsY) {
            sy = clampScaleAwayFromZero(sy, baseSy, minScale);
        } else {
            sy = baseSy;
        }

        if (inputState.isCtrl()) {
            float k = uniformScaleReference(canScaleX, canScaleY, sx, sy, handle);
            k = clampScaleAwayFromZero(k, absMax(baseSx, baseSy), minScale);
            if (canScaleX && canScaleY) {
                sx = k;
                sy = k;
            } else if (affectsX) {
                sx = k;
            } else {
                sy = k;
            }
        }

        t.scaleX = sx;
        t.scaleY = sy;
        if (dirty != null) dirty.geometry(e0, GeometryDirty.SCALE);
    }

    private void applyGameObjectUniformResize(
            int entityId, TransformComponent transform, float mouseX, float mouseY,
            InputManipulationContext.Handle handle) {
        if (handle != InputManipulationContext.Handle.NE
                && handle != InputManipulationContext.Handle.NW
                && handle != InputManipulationContext.Handle.SE
                && handle != InputManipulationContext.Handle.SW) return;
        float pivotX = manipulationPivotX(entityId, transform);
        float pivotY = manipulationPivotY(entityId, transform);
        tmp2Vec.set(pivotX, pivotY);
        applyDisplayOffset(entityId, tmp2Vec);
        float scale = uniformScaleFromPointer(
                tmp2Vec.x, tmp2Vec.y,
                ctx.dragStartMouseX(), ctx.dragStartMouseY(),
                mouseX, mouseY,
                ctx.scaleXstart());
        if (Float.isNaN(scale)) return;
        if (!GameObjectHierarchyCommandSupport.canApplyScale(
                world, entityId, scale, scale)) return;
        transform.scaleX = scale;
        transform.scaleY = scale;
        if (dirty != null) dirty.geometry(entityId, GeometryDirty.SCALE);
    }

    static float uniformScaleFromPointer(
            float pivotX, float pivotY,
            float startX, float startY,
            float currentX, float currentY,
            float initialScale) {
        float startDistance = Vector2.dst(pivotX, pivotY, startX, startY);
        if (startDistance <= 0.0001f) return Float.NaN;
        float currentDistance = Vector2.dst(pivotX, pivotY, currentX, currentY);
        return Math.max(0.01f, initialScale * currentDistance / startDistance);
    }

    static float clampScaleAwayFromZero(float value, float fallbackSignValue, float minAbs) {
        if (value > 0f && value < minAbs) return minAbs;
        if (value < 0f && value > -minAbs) return -minAbs;
        if (value == 0f) return fallbackSignValue < 0f ? -minAbs : minAbs;
        return value;
    }

    private static float absMax(float a, float b) {
        return Math.abs(a) >= Math.abs(b) ? a : b;
    }

    static float worldDeltaToLocalX(float worldX, float worldY, float cos, float sin) {
        return worldX * cos + worldY * sin;
    }

    static float worldDeltaToLocalY(float worldX, float worldY, float cos, float sin) {
        return -worldX * sin + worldY * cos;
    }

    static float resizedScale(float baseScale, float localDelta, float dimension) {
        return dimension == 0f ? baseScale : baseScale + localDelta / dimension;
    }

    static boolean resizeHandleAffectsX(InputManipulationContext.Handle handle) {
        return switch (handle) {
            case E, W, NE, NW, SE, SW -> true;
            default -> false;
        };
    }

    static boolean resizeHandleAffectsY(InputManipulationContext.Handle handle) {
        return switch (handle) {
            case N, S, NE, NW, SE, SW -> true;
            default -> false;
        };
    }

    static float uniformScaleReference(boolean canScaleX,
                                       boolean canScaleY,
                                       float scaleX,
                                       float scaleY,
                                       InputManipulationContext.Handle handle) {
        if (canScaleX && !canScaleY) return scaleX;
        if (!canScaleX && canScaleY) return scaleY;
        return switch (handle) {
            case E, W -> scaleX;
            case N, S -> scaleY;
            case NE, NW, SE, SW -> absMax(scaleX, scaleY);
            default -> scaleX;
        };
    }

    static float transformPivotX(TransformComponent transform) {
        return transform.x;
    }

    static float transformPivotY(TransformComponent transform) {
        return transform.y;
    }

    private float manipulationPivotX(int entityId, TransformComponent transform) {
        WorldTransformState state = gameObjectHierarchy != null
                ? gameObjectHierarchy.worldTransforms() : null;
        float worldX = state != null && state.isResolved(entityId)
                ? state.x[entityId] : transform.x;
        return mGameObject.has(entityId) ? gameObjectPivot(worldX, transform.originX) : worldX;
    }

    private float manipulationPivotY(int entityId, TransformComponent transform) {
        WorldTransformState state = gameObjectHierarchy != null
                ? gameObjectHierarchy.worldTransforms() : null;
        float worldY = state != null && state.isResolved(entityId)
                ? state.y[entityId] : transform.y;
        if (mGameObject.has(entityId)) {
            return gameObjectPivot(worldY, transform.originY);
        }
        // A leaf rotates about the projection of its pivot. The hierarchy pivot stays on the ground.
        var surface = world.getMapper(SurfaceLightingComponent.class).getSafe(entityId, null);
        return surface != null && SpriteSurfaceSupport.usesSpriteAltitude(world, entityId, surface)
                ? worldY + surface.altitude : worldY;
    }

    static float gameObjectPivot(float resolvedPosition, float origin) {
        return resolvedPosition + origin;
    }

    private void applyRotate(int entityId, float mx, float my) {
        TransformComponent t = mT.get(entityId);
        if (t == null) return;

        float cx = manipulationPivotX(entityId, t);
        float cy = manipulationPivotY(entityId, t);
        tmp2Vec.set(cx, cy);
        applyDisplayOffset(entityId, tmp2Vec);
        cx = tmp2Vec.x;
        cy = tmp2Vec.y;

        float delta = signedAngleDelta(cx, cy, ctx.lastMouseX(), ctx.lastMouseY(), mx, my);

        t.rotationRad += delta;

        ctx.setLastMouse(mx, my);

        if (dirty != null) dirty.geometry(entityId, GeometryDirty.ROTATION);
    }

    static float signedAngleDelta(float cx, float cy,
                                  float x0, float y0,
                                  float x1, float y1) {
        float a0 = (float) Math.atan2(y0 - cy, x0 - cx);
        float a1 = (float) Math.atan2(y1 - cy, x1 - cx);
        float d = a1 - a0;

        while (d > Math.PI) d -= (float) (Math.PI * 2f);
        while (d < -Math.PI) d += (float) (Math.PI * 2f);

        return d;
    }

    private Integer findTopmostObbHit(float mouseX, float mouseY) {
        IntBag bag = selectableObbSubscription.getEntities();
        int[] data = bag.getData();

        float tolWorld = PICK_TOLERANCE_PX * coordSpaces.worldUnitsPerPixel();

        int bestEntity = -1;
        int bestLayerIndex = Integer.MIN_VALUE;
        int bestZIndex = Integer.MIN_VALUE;

        for (int i = 0, n = bag.size(); i < n; i++) {
            int e = data[i];

            if (!isSelectableInViewport(e)) continue;

            OrientedBoundsComponent b = mOBB.get(e);
            if (b == null) continue;

            QuadDeformComponent deform = mQuadDeform.getSafe(e, null);
            if (deform != null) {
                float[] quad = computeQuadWorldCorners(e, true);
                if (quad == null || !isRenderedQuadHit(
                        quad, mouseX, mouseY, tolWorld)) continue;
            } else {
                boolean authoredGeometry = mPolygon.has(e) || mPolyline.has(e);
                if (authoredGeometry) {
                    tmp2Vec.set(0f, 0f);
                    if (displayOffsetResolver != null) displayOffsetResolver.resolve(e, tmp2Vec);
                    if (!isAuthoredObbHit(
                            b, mouseX, mouseY, tolWorld, tmp2Vec.x, tmp2Vec.y)) continue;
                } else {
                    float[] obb = computeOBBWorldCorners(e);
                    if (obb == null || !isDisplayedObbHit(
                            obb, mouseX, mouseY, tolWorld)) continue;
                }
                if (!isPreciseAuthoredGeometryHit(e, mouseX, mouseY, tolWorld)) continue;
            }

            int layerIndex = layerOf(e);
            int z = (mEntityIndex != null && mEntityIndex.has(e)) ? mEntityIndex.get(e).getZIndex() : 0;

            if (isBetterHit(bestEntity, bestLayerIndex, bestZIndex, e, layerIndex, z)) {
                bestEntity = e;
                bestLayerIndex = layerIndex;
                bestZIndex = z;
            }
        }

        IntBag particleBag = particleSubscription.getEntities();
        int[] particleData = particleBag.getData();
        float particleRadius = particleMarkerHitRadiusWorld(coordSpaces.worldUnitsPerPixel());
        float particleRadius2 = particleRadius * particleRadius;
        for (int i = 0, n = particleBag.size(); i < n; i++) {
            int e = particleData[i];
            if (!isSelectableInViewport(e)) continue;
            TransformComponent transform = mT.getSafe(e, null);
            if (transform == null || !isParticleMarkerHit(
                    mouseX, mouseY, transform.x, transform.y, particleRadius2)) continue;

            int layerIndex = layerOf(e);
            int z = mEntityIndex != null && mEntityIndex.has(e)
                    ? mEntityIndex.get(e).getZIndex() : 0;
            if (isBetterHit(bestEntity, bestLayerIndex, bestZIndex, e, layerIndex, z)) {
                bestEntity = e;
                bestLayerIndex = layerIndex;
                bestZIndex = z;
            }
        }

        return bestEntity;
    }

    private boolean isPreciseAuthoredGeometryHit(int entityId,
                                                 float mouseX,
                                                 float mouseY,
                                                 float toleranceWorld) {
        PolygonComponent polygon = mPolygon.getSafe(entityId, null);
        PolylineComponent polyline = mPolyline.getSafe(entityId, null);
        if (polygon == null && polyline == null) return true;

        TransformComponent transform = AuthoredGeometryTransform.resolvedPose(world, entityId, authoredWorldPose);
        if (transform == null) return false;
        tmp2Vec.set(0f, 0f);
        if (displayOffsetResolver != null) displayOffsetResolver.resolve(entityId, tmp2Vec);
        return polygon != null
                ? isPolygonHit(polygon.vertices, transform, mouseX, mouseY, toleranceWorld,
                tmp2Vec.x, tmp2Vec.y)
                : isPolylineHit(polyline.vertices, transform, mouseX, mouseY, toleranceWorld,
                tmp2Vec.x, tmp2Vec.y);
    }

    static float particleMarkerHitRadiusWorld(float worldUnitsPerPixel) {
        return (ParticleOverlayVisual.MARKER_SIZE_PX * 0.5f + PARTICLE_PICK_TOL_PX)
                * worldUnitsPerPixel;
    }

    static boolean isParticleMarkerHit(float mouseX,
                                       float mouseY,
                                       float emitterX,
                                       float emitterY,
                                       float radiusSquared) {
        return dst2(mouseX, mouseY, emitterX, emitterY) <= radiusSquared;
    }

    static boolean isDisplayedObbHit(float[] displayedCorners,
                                     float mouseX,
                                     float mouseY,
                                     float toleranceWorld) {
        return OrientedBoundsHelper.contains(displayedCorners, mouseX, mouseY, toleranceWorld);
    }

    static boolean isAuthoredObbHit(OrientedBoundsComponent bounds,
                                    float mouseX,
                                    float mouseY,
                                    float toleranceWorld,
                                    float displayOffsetX,
                                    float displayOffsetY) {
        return bounds != null && OrientedBoundsHelper.contains(
                bounds,
                mouseX - displayOffsetX,
                mouseY - displayOffsetY,
                toleranceWorld);
    }

    static boolean isRenderedQuadHit(float[] quad,
                                     float mouseX,
                                     float mouseY,
                                     float toleranceWorld) {
        if (quad == null || quad.length < 8) return false;
        if (isPointInTriangle(mouseX, mouseY,
                quad[0], quad[1], quad[6], quad[7], quad[4], quad[5])
                || isPointInTriangle(mouseX, mouseY,
                quad[4], quad[5], quad[2], quad[3], quad[0], quad[1])) {
            return true;
        }
        float tolerance2 = toleranceWorld * toleranceWorld;
        return pointSegmentDst2(mouseX, mouseY, quad[0], quad[1], quad[2], quad[3]) <= tolerance2
                || pointSegmentDst2(mouseX, mouseY, quad[2], quad[3], quad[4], quad[5]) <= tolerance2
                || pointSegmentDst2(mouseX, mouseY, quad[4], quad[5], quad[6], quad[7]) <= tolerance2
                || pointSegmentDst2(mouseX, mouseY, quad[6], quad[7], quad[0], quad[1]) <= tolerance2;
    }

    private static boolean isPointInTriangle(float px, float py,
                                             float ax, float ay,
                                             float bx, float by,
                                             float cx, float cy) {
        float area = triangleSign(ax, ay, bx, by, cx, cy);
        if (Math.abs(area) <= 1e-12f) return false;
        float d1 = triangleSign(px, py, ax, ay, bx, by);
        float d2 = triangleSign(px, py, bx, by, cx, cy);
        float d3 = triangleSign(px, py, cx, cy, ax, ay);
        boolean hasNegative = d1 < 0f || d2 < 0f || d3 < 0f;
        boolean hasPositive = d1 > 0f || d2 > 0f || d3 > 0f;
        return !(hasNegative && hasPositive);
    }

    private static float triangleSign(float px, float py,
                                      float ax, float ay,
                                      float bx, float by) {
        return (px - bx) * (ay - by) - (ax - bx) * (py - by);
    }

    static boolean isPolygonHit(float[] vertices,
                                TransformComponent transform,
                                float mouseX,
                                float mouseY,
                                float toleranceWorld,
                                float offsetX,
                                float offsetY) {
        if (vertices == null || transform == null || vertices.length < 6
                || (vertices.length & 1) != 0) return false;
        float tolerance2 = toleranceWorld * toleranceWorld;
        int previous = vertices.length - 2;
        boolean inside = false;
        for (int current = 0; current < vertices.length; current += 2) {
            float ax = AuthoredGeometryTransform.worldX(transform,
                    vertices[previous], vertices[previous + 1]) + offsetX;
            float ay = AuthoredGeometryTransform.worldY(transform,
                    vertices[previous], vertices[previous + 1]) + offsetY;
            float bx = AuthoredGeometryTransform.worldX(transform,
                    vertices[current], vertices[current + 1]) + offsetX;
            float by = AuthoredGeometryTransform.worldY(transform,
                    vertices[current], vertices[current + 1]) + offsetY;
            if (pointSegmentDst2(mouseX, mouseY, ax, ay, bx, by) <= tolerance2) return true;
            if ((ay > mouseY) != (by > mouseY)
                    && mouseX < (bx - ax) * (mouseY - ay) / (by - ay) + ax) {
                inside = !inside;
            }
            previous = current;
        }
        return inside;
    }

    static boolean isPolylineHit(float[] vertices,
                                 TransformComponent transform,
                                 float mouseX,
                                 float mouseY,
                                 float toleranceWorld,
                                 float offsetX,
                                 float offsetY) {
        if (vertices == null || transform == null || vertices.length < 4
                || (vertices.length & 1) != 0) return false;
        float tolerance2 = toleranceWorld * toleranceWorld;
        for (int current = 2; current < vertices.length; current += 2) {
            int previous = current - 2;
            float ax = AuthoredGeometryTransform.worldX(transform,
                    vertices[previous], vertices[previous + 1]) + offsetX;
            float ay = AuthoredGeometryTransform.worldY(transform,
                    vertices[previous], vertices[previous + 1]) + offsetY;
            float bx = AuthoredGeometryTransform.worldX(transform,
                    vertices[current], vertices[current + 1]) + offsetX;
            float by = AuthoredGeometryTransform.worldY(transform,
                    vertices[current], vertices[current + 1]) + offsetY;
            if (pointSegmentDst2(mouseX, mouseY, ax, ay, bx, by) <= tolerance2) return true;
        }
        return false;
    }

    static boolean isPointInsideLasso(float x,
                                      float y,
                                      float minX,
                                      float minY,
                                      float maxX,
                                      float maxY) {
        return x >= minX && x <= maxX && y >= minY && y <= maxY;
    }

    private Integer findTopmostJointHit(float mouseX, float mouseY) {
        if (!isJointPickingEnabled()) return -1;

        EntitySubscription sub = world.getAspectSubscriptionManager().get(
                Aspect.all(PhysicsJointComponent.class)
        );
        IntBag bag = sub.getEntities();
        int[] data = bag.getData();

        float tolWorld = JOINT_PICK_TOL_PX * coordSpaces.worldUnitsPerPixel();
        float tol2 = tolWorld * tolWorld;
        int focusedBodyEid = physicsSelectionService.getFocusedBodyEid();

        int best = -1;
        int bestLayer = Integer.MIN_VALUE;
        int bestZ = Integer.MIN_VALUE;

        for (int i = 0, n = bag.size(); i < n; i++) {
            int jEid = data[i];

            PhysicsJointComponent base = mJointBase.getSafe(jEid, null);
            if (base == null) continue;
            if (!isJointVisibleForPicking(base, focusedBodyEid)) continue;

            boolean hit;

            if (base.type == PhysicsJointComponent.TYPE_PULLEY) {
                Vector2 groundA = tmpA;
                Vector2 anchorA = tmpB;
                Vector2 groundB = new Vector2();
                Vector2 anchorB = new Vector2();

                if (!computePulleyJointForPicking(jEid, base, groundA, anchorA, groundB, anchorB)) continue;

                float d2a = pointSegmentDst2(mouseX, mouseY, groundA.x, groundA.y, anchorA.x, anchorA.y);
                float d2b = pointSegmentDst2(mouseX, mouseY, groundB.x, groundB.y, anchorB.x, anchorB.y);
                float d2top = pointSegmentDst2(mouseX, mouseY, groundA.x, groundA.y, groundB.x, groundB.y);

                boolean hitPoint =
                        Math.abs(mouseX - groundA.x) <= tolWorld && Math.abs(mouseY - groundA.y) <= tolWorld
                                || Math.abs(mouseX - anchorA.x) <= tolWorld && Math.abs(mouseY - anchorA.y) <= tolWorld
                                || Math.abs(mouseX - groundB.x) <= tolWorld && Math.abs(mouseY - groundB.y) <= tolWorld
                                || Math.abs(mouseX - anchorB.x) <= tolWorld && Math.abs(mouseY - anchorB.y) <= tolWorld;

                hit = hitPoint || d2a <= tol2 || d2b <= tol2 || d2top <= tol2;

            } else if (base.type == PhysicsJointComponent.TYPE_DISTANCE
                    || base.type == PhysicsJointComponent.TYPE_PRISMATIC
                    || base.type == PhysicsJointComponent.TYPE_MOTOR
                    || base.type == PhysicsJointComponent.TYPE_GEAR) {
                boolean ok;
                if (base.type == PhysicsJointComponent.TYPE_GEAR) {
                    ok = computeGearJointLineForPicking(jEid, base, tmpA, tmpB);
                } else {
                    ok = computeJointLineForPicking(jEid, base, tmpA, tmpB);
                }
                if (!ok) continue;
                float d2 = pointSegmentDst2(mouseX, mouseY, tmpA.x, tmpA.y, tmpB.x, tmpB.y);
                hit = d2 <= tol2;
            } else if (base.type == PhysicsJointComponent.TYPE_REVOLUTE
                    || base.type == PhysicsJointComponent.TYPE_WHEEL
                    || base.type == PhysicsJointComponent.TYPE_FRICTION
                    || base.type == PhysicsJointComponent.TYPE_WELD) {
                if (!computeJointPivotForPicking(jEid, base, tmpA)) continue;
                hit = Math.abs(mouseX - tmpA.x) <= tolWorld && Math.abs(mouseY - tmpA.y) <= tolWorld;
            } else {
                continue;
            }

            if (!hit) continue;

            int layer = Math.max(layerOf(base.aEid), layerOf(base.bEid));
            int z = Math.max(zOf(base.aEid), zOf(base.bEid));
            if (!isBetterHit(best, bestLayer, bestZ, jEid, layer, z)) continue;

            best = jEid;
            bestLayer = layer;
            bestZ = z;
        }

        return best;
    }

    private boolean isJointVisibleForPicking(PhysicsJointComponent base, int focusedBodyEid) {
        if (base == null) return false;
        if (!isExplicitPhysicsEditMode()
                && focusedBodyEid >= 0 && !jointTouchesBody(base, focusedBodyEid)) {
            return false;
        }
        return isSelectableInViewport(base.aEid) || isSelectableInViewport(base.bEid);
    }

    private boolean jointTouchesBody(PhysicsJointComponent base, int bodyEid) {
        return base != null && bodyEid >= 0 && (base.aEid == bodyEid || base.bEid == bodyEid);
    }

    private boolean computeJointLineForPicking(int jointEid, PhysicsJointComponent base, Vector2 outA, Vector2 outB) {
        if (physicsService == null || base == null) return false;

        if (base.type == PhysicsJointComponent.TYPE_DISTANCE) {
            if (!physicsService.computeDistanceJointEndpointsWU(jointEid, outA, outB)) return false;
            applyDisplayOffset(base.aEid, outA);
            applyDisplayOffset(base.bEid, outB);
            return true;
        }

        if (base.type == PhysicsJointComponent.TYPE_MOTOR) {
            return computeMotorJointLineForPicking(jointEid, base, outA, outB);
        }

        if (base.type == PhysicsJointComponent.TYPE_PRISMATIC) {
            if (!physicsService.computePrismaticJointGizmoWU(jointEid, outA, outB)) return false;
            applyDisplayOffset(base.aEid, outA);
            applyDisplayOffset(base.aEid, outB);
            return true;
        }

        return false;
    }

    private boolean computeJointPivotForPicking(int jointEid, PhysicsJointComponent base, Vector2 outPivot) {
        if (physicsService == null || base == null) return false;

        boolean ok;
        if (base.type == PhysicsJointComponent.TYPE_REVOLUTE) {
            ok = physicsService.computeRevoluteJointPivotWU(jointEid, outPivot);
            if (ok) {
                applyDisplayOffset(base.aEid, outPivot);
            }
            return ok;
        }
        if (base.type == PhysicsJointComponent.TYPE_WHEEL) {
            ok = physicsService.computeWheelJointPivotWU(jointEid, outPivot);
            if (ok) {
                applyDisplayOffset(base.aEid, outPivot);
            }
            return ok;
        }
        if (base.type == PhysicsJointComponent.TYPE_PRISMATIC) {
            ok = physicsService.computePrismaticJointPivotWU(jointEid, outPivot);
            if (ok) {
                applyDisplayOffset(base.aEid, outPivot);
            }
            return ok;
        }
        if (base.type == PhysicsJointComponent.TYPE_FRICTION || base.type == PhysicsJointComponent.TYPE_WELD) {
            ok = computeResolvedBodyAnchor(base.aEid, base.anchorAx, base.anchorAy, outPivot);
            if (ok) applyDisplayOffset(base.aEid, outPivot);
            return ok;
        }
        return false;
    }

    private Integer findTopmostLightHit(float mouseX, float mouseY) {
        EntitySubscription sub = world.getAspectSubscriptionManager().get(
                Aspect.all(TransformComponent.class)
                        .one(PointLightComponent.class, ConeLightComponent.class)
        );
        IntBag bag = sub.getEntities();
        int[] data = bag.getData();

        float wpp = coordSpaces.worldUnitsPerPixel();
        float halfWidthorld = (LIGHT_ICON_SIZE_PX * 0.5f + LIGHT_PICK_TOL_PX) * wpp;

        int bestEntity = -1;
        int bestLayerIndex = Integer.MIN_VALUE;
        int bestZIndex = Integer.MIN_VALUE;

        for (int i = 0, n = bag.size(); i < n; i++) {
            int e = data[i];
            if (!isSelectableInViewport(e)) continue;

            TransformComponent t = mT.getSafe(e, null);
            if (t == null) continue;

            resolveLightWorldPosition(e, t, tmp2Vec);
            applyDisplayOffset(e, tmp2Vec);
            float cx = tmp2Vec.x;
            float cy = tmp2Vec.y + readLightHeight(e);

            if (!HandleHelper.insideSquare(mouseX, mouseY, cx, cy, halfWidthorld)) continue;

            int layerIndex = layerOf(e);
            int z = (mEntityIndex != null && mEntityIndex.has(e)) ? mEntityIndex.get(e).getZIndex() : 0;

            if (isBetterHit(bestEntity, bestLayerIndex, bestZIndex, e, layerIndex, z)) {
                bestEntity = e;
                bestLayerIndex = layerIndex;
                bestZIndex = z;
            }
        }

        return bestEntity;
    }

    static boolean isBetterHit(int bestEntity, int bestLayer, int bestZ, int candidate, int layer, int z) {
        return bestEntity == -1
                || layer > bestLayer
                || (layer == bestLayer && z > bestZ)
                || (layer == bestLayer && z == bestZ && candidate > bestEntity);
    }

    private int layerOf(int e) {
        return CurrentGameObjectRelations.publishedLayerIndex(world, e);
    }

    private int zOf(int e) {
        return (mEntityIndex != null && mEntityIndex.has(e)) ? mEntityIndex.get(e).getZIndex() : 0;
    }

    private void applyDisplayOffset(int entityId, Vector2 p) {
        if (displayOffsetResolver != null) displayOffsetResolver.addTo(entityId, p);
    }

    private void removeDisplayOffset(int entityId, Vector2 p) {
        if (displayOffsetResolver != null) displayOffsetResolver.subtractFrom(entityId, p);
    }

    static float pointSegmentDst2(float px, float py, float ax, float ay, float bx, float by) {
        float abx = bx - ax, aby = by - ay;
        float apx = px - ax, apy = py - ay;

        float abLen2 = abx * abx + aby * aby;
        if (abLen2 <= 1e-12f) {
            float dx = px - ax, dy = py - ay;
            return dx * dx + dy * dy;
        }

        float t = (apx * abx + apy * aby) / abLen2;
        if (t < 0f) t = 0f;
        else if (t > 1f) t = 1f;

        float cx = ax + abx * t;
        float cy = ay + aby * t;
        float dx = px - cx, dy = py - cy;
        return dx * dx + dy * dy;
    }

    private InputManipulationContext.Handle detectHandleHover(int entityId, float mx, float my) {
        if (isLightEntity(entityId) || isParticleEntity(entityId)) {
            return InputManipulationContext.Handle.NONE;
        }
        float[] obb = computeOBBWorldCorners(entityId);
        if (obb == null) return InputManipulationContext.Handle.NONE;

        float halfWidthorld = coordSpaces.pixelsToWorld(
                GizmoDrawHelper.HANDLE_SIZE_PX * 0.5f + HOVER_TOLER_PX);

        if (HandleHelper.insideSquare(mx, my, HandleLayout.swX(obb), HandleLayout.swY(obb), halfWidthorld))
            return InputManipulationContext.Handle.SW;
        if (HandleHelper.insideSquare(mx, my, HandleLayout.seX(obb), HandleLayout.seY(obb), halfWidthorld))
            return InputManipulationContext.Handle.SE;
        if (HandleHelper.insideSquare(mx, my, HandleLayout.neX(obb), HandleLayout.neY(obb), halfWidthorld))
            return InputManipulationContext.Handle.NE;
        if (HandleHelper.insideSquare(mx, my, HandleLayout.nwX(obb), HandleLayout.nwY(obb), halfWidthorld))
            return InputManipulationContext.Handle.NW;

        if (mGameObject.has(entityId)) {
            float rotateOffsetWorld = coordSpaces.pixelsToWorld(
                    GizmoDrawHelper.ROTATE_OFFSET_PX);
            return hitTestGameObjectRotateHandle(
                    obb, mx, my, halfWidthorld, rotateOffsetWorld, tmp2);
        }

        if (HandleHelper.insideSquare(mx, my, HandleLayout.midSX(obb), HandleLayout.midSY(obb), halfWidthorld))
            return InputManipulationContext.Handle.S;
        if (HandleHelper.insideSquare(mx, my, HandleLayout.midEX(obb), HandleLayout.midEY(obb), halfWidthorld))
            return InputManipulationContext.Handle.E;
        if (HandleHelper.insideSquare(mx, my, HandleLayout.midNX(obb), HandleLayout.midNY(obb), halfWidthorld))
            return InputManipulationContext.Handle.N;
        if (HandleHelper.insideSquare(mx, my, HandleLayout.midWX(obb), HandleLayout.midWY(obb), halfWidthorld))
            return InputManipulationContext.Handle.W;

        float rotateOffsetWorld = coordSpaces.pixelsToWorld(GizmoDrawHelper.ROTATE_OFFSET_PX);
        HandleLayout.rotateHandle(obb, rotateOffsetWorld, tmp2);

        if (HandleHelper.insideSquare(mx, my, tmp2[0], tmp2[1], halfWidthorld)) {
            return InputManipulationContext.Handle.ROTATE;
        }

        return InputManipulationContext.Handle.NONE;
    }

    static InputManipulationContext.Handle hitTestGameObjectRotateHandle(
            float[] corners,
            float mouseX,
            float mouseY,
            float halfWidthWorld,
            float rotateOffsetWorld,
            float[] scratch2) {
        HandleLayout.rotateHandle(corners, rotateOffsetWorld, scratch2);
        return HandleHelper.insideSquare(
                mouseX, mouseY, scratch2[0], scratch2[1], halfWidthWorld)
                ? InputManipulationContext.Handle.ROTATE
                : InputManipulationContext.Handle.NONE;
    }

    private boolean tryBeginLightRadiusDrag(float mx, float my, int entityId) {
        if (!isLightEntity(entityId)) return false;
        if (!isSelectableInViewport(entityId)) return false;

        TransformComponent t = mT.getSafe(entityId, null);
        if (t == null) return false;

        computeLightRadiusHandleWorld(entityId, t, tmp2Vec);
        float halfWidthorld = coordSpaces.pixelsToWorld(
                GizmoDrawHelper.HANDLE_SIZE_PX * 0.5f + HOVER_TOLER_PX);
        if (!HandleHelper.insideSquare(mx, my, tmp2Vec.x, tmp2Vec.y, halfWidthorld)) return false;

        lightRadiusEntityId = entityId;
        lightGeometryBefore = EditLightRadiusCommand.Geometry.capture(world, entityId);
        lightRadiusBefore = readLightRadius(entityId);
        lightRadiusCurrent = lightRadiusBefore;
        lightDragIsCone = mConeLight != null && mConeLight.has(entityId);
        TransformComponent transform = mT.getSafe(entityId, null);
        lightRotationBeforeRad = transform != null ? transform.rotationRad : 0f;
        lightRotationCurrentRad = lightRotationBeforeRad;
        float controlX = tmp2Vec.x, controlY = tmp2Vec.y;
        computeLightRadiusAnchorWorld(entityId, t, tmpLightAnchor);
        if (lightDragIsCone) {
            ConeLightGizmoGeometry.sectionPoint(tmpLightAnchor.x, tmpLightAnchor.y,
                    resolvedLightWorldRotation(entityId, t), 0f, lightRadiusBefore, tmp2Vec);
        } else LightGizmoGeometry.pointSectionPoint(tmpLightAnchor.x, tmpLightAnchor.y, 0f, lightRadiusBefore, tmp2Vec);
        lightRadiusHandleOffsetX = controlX - tmp2Vec.x;
        lightRadiusHandleOffsetY = controlY - tmp2Vec.y;
        float dx = mx - lightRadiusHandleOffsetX - tmpLightAnchor.x, dy = my - lightRadiusHandleOffsetY - tmpLightAnchor.y;
        lightRadiusPressDistance = LightGizmoGeometry.radiusFromScreenDelta(dx, dy);
        lightRadiusPressAngle = (float) Math.atan2(dy, dx);
        lightRadiusDragActive = true;
        return true;
    }

    private void onLightRadiusDragging(float mx, float my, boolean leftDown, boolean leftReleased) {
        int entityId = lightRadiusEntityId;
        TransformComponent t = mT.getSafe(entityId, null);
        if (entityId < 0 || t == null || !world.getEntityManager().isActive(entityId)) {
            lightRadiusDragActive = false;
            return;
        }

        if (!leftDown && !leftReleased) {
            cancelLightRadiusDrag();
            return;
        }
        computeLightRadiusAnchorWorld(entityId, t, tmpLightAnchor);
        float dx = mx - lightRadiusHandleOffsetX - tmpLightAnchor.x, dy = my - lightRadiusHandleOffsetY - tmpLightAnchor.y;
        float distance = LightGizmoGeometry.radiusFromScreenDelta(dx, dy);
        float radialDelta = distance - lightRadiusPressDistance;
        float newRadius = Math.abs(radialDelta) < 0.0001f ? lightRadiusBefore
                : EditLightRadiusCommand.clamp(lightRadiusBefore + radialDelta);
        float newRotationRad = lightDragIsCone
                ? lightRotationBeforeRad + wrappedAngleDelta(lightRadiusPressAngle,
                (float) Math.atan2(dy, dx))
                : lightRotationCurrentRad;
        applyLightOverlayLive(entityId, newRadius, newRotationRad, lightDragIsCone);
        lightRadiusCurrent = newRadius;
        lightRotationCurrentRad = newRotationRad;

        boolean shouldEnd = leftReleased || !leftDown;
        if (!shouldEnd) return;

        float after = lightRadiusCurrent;
        applyLightOverlayLive(entityId, lightRadiusBefore, lightRotationBeforeRad, lightDragIsCone);
        EditLightRadiusCommand cmd = lightDragIsCone
                ? new EditLightRadiusCommand(
                world,
                historyIds,
                entityId,
                lightRadiusBefore,
                after,
                lightRotationBeforeRad,
                lightRotationCurrentRad
        )
                : new EditLightRadiusCommand(world, historyIds, entityId, lightRadiusBefore, after);
        if (!cmd.isNoop()) historyManager.execute(cmd);
        lightRadiusDragActive = false;
        lightRadiusEntityId = -1;
        lightRadiusBefore = 0f;
        lightRadiusCurrent = 0f;
        lightRotationBeforeRad = 0f;
        lightRotationCurrentRad = 0f;
        lightDragIsCone = false;
        resetPressState();
    }

    private void applyLightOverlayLive(int entityId, float radius, float rotationRad, boolean editRotation) {
        EditLightRadiusCommand.applyLightOverlayValues(
                world,
                entityId,
                radius,
                rotationRad,
                editRotation,
                dirty
        );
        if (radius == lightRadiusBefore) {
            lightGeometryBefore.restore(world, entityId);
        }
    }

    private float readLightRadius(int entityId) {
        PointLightComponent point = mPointLight != null ? mPointLight.getSafe(entityId, null) : null;
        if (point != null) return point.radius;
        ConeLightComponent cone = mConeLight != null ? mConeLight.getSafe(entityId, null) : null;
        return cone != null ? cone.radius : 0f;
    }

    private void computeLightRadiusHandleWorld(int entityId, TransformComponent t, Vector2 out) {
        float radius = readLightRadius(entityId);
        computeLightRadiusAnchorWorld(entityId, t, out);
        float anchorX = out.x, anchorY = out.y;
        if (mConeLight != null && mConeLight.has(entityId)) {
            float angle = resolvedLightWorldRotation(entityId, t);
            ConeLightGizmoGeometry.sectionPoint(anchorX, anchorY, angle, 0f, radius, out);
        } else {
            LightGizmoGeometry.pointSectionPoint(anchorX, anchorY, 0f, radius, out);
        }

        float hx = out.x, hy = out.y;
        LightGizmoGeometry.radiusControl(anchorX, anchorY, hx, hy, coordSpaces.worldUnitsPerPixel(), out);
    }

    private void computeLightRadiusAnchorWorld(int entityId, TransformComponent t, Vector2 out) {
        resolveLightWorldPosition(entityId, t, out);
        LightGizmoGeometry.source(out.x, out.y, readLightHeight(entityId), out);
        applyDisplayOffset(entityId, out);
    }

    private void cancelLightRadiusDrag() {
        if (lightRadiusDragActive && lightRadiusEntityId >= 0 && world.getEntityManager().isActive(lightRadiusEntityId))
            applyLightOverlayLive(lightRadiusEntityId, lightRadiusBefore, lightRotationBeforeRad, lightDragIsCone);
        lightRadiusDragActive = false;
        lightRadiusEntityId = -1;
        resetPressState();
    }

    private void resolveLightWorldPosition(int entityId, TransformComponent transform, Vector2 out) {
        WorldTransformState state = gameObjectHierarchy != null
                ? gameObjectHierarchy.worldTransforms() : null;
        LightGizmoGeometry.ground(state, entityId, transform, mDim.getSafe(entityId, null), out);
    }

    private float readLightHeight(int e) {
        return EditLightingCommand.read(world, e, EditLightingCommand.Property.HEIGHT);
    }

    Color valueColor(int e, Property property) {
        if (hoveredValueEntity != e || hoveredValueProperty != property) {
            return EditorOverlayPalette.SPATIAL_NEUTRAL_COLOR;
        }
        return lightValueGesture.active() ? EditorOverlayPalette.WALL_SELECTED_COLOR : EditorOverlayPalette.WALL_HOVER_COLOR;
    }

    private boolean hoverLightingValue(float mx, float my, int e, boolean pressed) {
        if (!selectionService.isOnlySelected(e) || !isSelectableInViewport(e)) {
            return false;
        }
        Property property;
        if (isLightEntity(e)) {
            property = lightControl(mx, my, e, pressed);
        } else {
            VerticalHandle arrow = gizmoSystem != null ? gizmoSystem.altitudeHandle(e) : null;
            property = arrow != null && arrow.hit(mx, my) ? Property.ALTITUDE : null;
        }
        if (property == null) {
            return false;
        }
        if (pressed) {
            lightValueGesture.begin(e, property, Gdx.input.getX(), Gdx.input.getY(), inputState.isShift());
        }
        showValueHandle(e, property);
        return true;
    }

    private Property lightControl(float mx, float my, int e, boolean pressed) {
        TransformComponent transform = mT.getSafe(e, null);
        if (transform == null) {
            return null;
        }
        computeLightRadiusAnchorWorld(e, transform, tmp2Vec);
        float wpp = coordSpaces.worldUnitsPerPixel();
        float sourceX = tmp2Vec.x, sourceY = tmp2Vec.y;
        if (mConeLight.has(e)) {
            float direction = resolvedLightWorldRotation(e, transform);
            ConeLightGizmoGeometry.inclinationArcPoint(sourceX, sourceY, direction,
                    mConeLight.get(e).inclinationDeg, wpp, tmp2Vec);
            float hit = ConeLightGizmoGeometry.INCLINATION_PICK_PX * wpp;
            if (games.pixscape.studio.helper.RotationArc.hit(mx, my, tmp2Vec.x, tmp2Vec.y, hit)) {
                lightInclinationEdgeOn = ConeLightGizmoGeometry.inclinationEdgeOn(direction);
                if (pressed) {
                    lightInclinationDirection = direction;
                    if (!lightInclinationEdgeOn) {
                        lightInclinationPressAngle =
                                ConeLightGizmoGeometry.inclinationPointerAngle(sourceX, sourceY, direction, wpp, mx, my);
                    }
                }
                return Property.INCLINATION;
            }
        }
        if (LightGizmoGeometry.intensityHit((mx - sourceX) / wpp, (my - sourceY) / wpp)) {
            return Property.INTENSITY;
        }
        heightHandle.light(sourceX, sourceY, sourceY - readLightHeight(e), wpp);
        return heightHandle.hit(mx, my) ? Property.HEIGHT : null;
    }

    private void showValueHandle(int e, Property property) {
        hoveredValueEntity = e;
        hoveredValueProperty = property;
        boolean dragging = lightValueGesture.active();
        float value = EditLightingCommand.read(world, e, property);
        if (hintProperty != property || value != hintValue || dragging != hintDragging) {
            String name = switch (property) {
                case ALTITUDE -> "Altitude: ";
                case HEIGHT -> "Height: ";
                case INTENSITY -> "Intensity: ";
                case INCLINATION -> "Inclination: ";
                default -> throw new IllegalStateException("Unsupported lighting handle");
            };
            String unit = property == Property.INCLINATION ? "°" : property == Property.INTENSITY ? "" : " px";
            showLightValueHint(name + formatLightValue(value) + unit + (dragging ? "" : "  (Shift: fine)")
                    + (!dragging && property == Property.INCLINATION && lightInclinationEdgeOn ? "  drag up/down" : ""));
            hintProperty = property;
            hintValue = value;
            hintDragging = dragging;
        } else {
            positionLightValueHint();
        }
        showLightValueCursor(property == Property.INTENSITY);
    }

    private void processLightValueGesture() {
        int e = lightValueGesture.entity();
        boolean released = inputState.leftJustReleased();
        Property property = lightValueGesture.property();
        boolean validSelection = property == Property.ALTITUDE
                ? gizmoSystem != null && gizmoSystem.canDragAltitude(e)
                : selectionService != null && selectionService.isOnlySelected(e) && isSelectableInViewport(e);
        if (!validSelection || !lightValueGesture.valid() || isTiledModeActive() || isSpatialBlockModeActive()
                || (polygonDrawSession != null && polygonDrawSession.isActive())
                || Gdx.input.isKeyJustPressed(Input.Keys.ESCAPE)
                || !inputState.isLeftDown() && !released) {
            cancelLightValueGesture();
            return;
        }
        float delta;
        if (property == Property.INTENSITY) {
            // Relative exposure control, with no invented upper intensity limit.
            delta = (Gdx.input.getX() - lightValueGesture.pressX()) * .01f;
        } else if (property == Property.INCLINATION) {
            if (lightInclinationEdgeOn) {
                // A meridian viewed edge-on has no stable angular inverse.
                delta = lightValueGesture.pressY() - Gdx.input.getY();
            } else {
                TransformComponent transform = mT.get(e);
                computeLightRadiusAnchorWorld(e, transform, tmpLightAnchor);
                coordSpaces.screenToWorld(Gdx.input.getX(), Gdx.input.getY(), tmp2Vec);
                float angle = ConeLightGizmoGeometry.inclinationPointerAngle(tmpLightAnchor.x,
                        tmpLightAnchor.y, lightInclinationDirection, coordSpaces.worldUnitsPerPixel(), tmp2Vec.x, tmp2Vec.y);
                delta = wrappedAngleDelta(lightInclinationPressAngle, angle) * MathUtils.radiansToDegrees;
            }
        } else {
            coordSpaces.screenToWorld(lightValueGesture.pressX(), lightValueGesture.pressY(), tmp2Vec);
            float startY = tmp2Vec.y;
            coordSpaces.screenToWorld(Gdx.input.getX(), Gdx.input.getY(), tmp2Vec);
            delta = tmp2Vec.y - startY;
        }
        lightValueGesture.preview(delta);
        if (released) {
            lightValueGesture.commit();
            clearValueHandle();
        } else {
            showValueHandle(e, property);
        }
    }

    public void cancelLightValueGesture() {
        cancelLightRadiusDrag();
        if (lightValueGesture != null) {
            lightValueGesture.cancel();
        }
        clearValueHandle();
    }

    private void clearValueHandle() {
        hoveredValueEntity = -1;
        hoveredValueProperty = null;
        showLightValueHint(null);
        resetPressState();
    }

    private void showLightValueCursor(boolean intensity) {
        ctx.setHovered(InputManipulationContext.Handle.NONE);
        clearHoveredPolygonVertex();
        hoveredQuadVertexIndex = -1;
        clearPhysicsHover();
        lightValueCursor = true;
        if (gizmoSystem != null) {
            gizmoSystem.clearCursor();
        }
        osCursorHidden = false;
        setCursor(intensity ? Cursor.SystemCursor.HorizontalResize : Cursor.SystemCursor.VerticalResize);
    }

    private static String formatLightValue(float value) {
        return String.format(java.util.Locale.ROOT, "%.3f", value);
    }

    private void showLightValueHint(String text) {
        hintProperty = null;
        if (text == null) {
            if (lightValueCursor && !DragContext.get().active()) {
                setCursor(Cursor.SystemCursor.Arrow);
            }
            lightValueCursor = false;
            if (lightValueHint != null) {
                lightValueHint.remove();
            }
            lightValueHint = null;
        } else if (uiStage != null) {
            if (lightValueHint == null) {
                lightValueHint = new com.kotcrab.vis.ui.widget.VisLabel("");
                lightValueHint.setTouchable(com.badlogic.gdx.scenes.scene2d.Touchable.disabled);
                uiStage.addActor(lightValueHint);
            }
            lightValueHint.setText(text);
            lightValueHint.setWrap(false);
            lightValueHint.pack();
            positionLightValueHint();
        }
    }

    private void positionLightValueHint() {
        if (lightValueHint != null) {
            coordSpaces.screenToUi(Gdx.input.getX(), Gdx.input.getY(), tmpUi);
            lightValueHint.setPosition(
                    Math.max(12f, Math.min(tmpUi.x + 12f, uiStage.getWidth() - lightValueHint.getWidth() - 12f)),
                    Math.max(12f, tmpUi.y - lightValueHint.getHeight() - 12f));
        }
    }

    private float resolvedLightWorldRotation(int entityId, TransformComponent transform) {
        WorldTransformState state = gameObjectHierarchy != null
                ? gameObjectHierarchy.worldTransforms() : null;
        return state != null && state.isResolved(entityId)
                ? state.rotationRad[entityId] : transform.rotationRad;
    }

    private static float wrappedAngleDelta(float from, float to) {
        return games.pixscape.studio.helper.RotationArc.delta(from, to);
    }

    private boolean isLightEntity(int entityId) {
        return (mPointLight != null && mPointLight.has(entityId))
                || (mConeLight != null && mConeLight.has(entityId));
    }

    private boolean isParticleEntity(int entityId) {
        return mParticle != null && mParticle.has(entityId);
    }

    private float[] computeOBBWorldCorners(int e) {
        if (mGameObject.has(e)) {
            float half = coordSpaces.pixelsToWorld(8f);
            return gameObjectGizmoGeometry != null
                    && gameObjectGizmoGeometry.writeWorldCorners(e, half, tmpCorners)
                    ? tmpCorners : null;
        }
        OrientedBoundsComponent b = mOBB.getSafe(e, null);
        if (b == null) return null;

        OrientedBoundsHelper.toCorners(b, tmpCorners);
        applyDisplayOffset(e, tmpCorners);
        return tmpCorners;
    }

    private Integer findSelectedGameObjectHit(
            IntArray selection, float mouseX, float mouseY) {
        if (selection == null || selection.size != 1) return null;
        int entityId = selection.first();
        if (TiledEntityRole.of(world, entityId).translationOnly()) {
            if (!isSelectableInViewport(entityId)) {
                return null;
            }
            TransformComponent pose = AuthoredGeometryTransform.resolvedPose(world, entityId, authoredWorldPose);
            if (pose == null) {
                return null;
            }
            tmp2Vec.set(pose.x, pose.y);
            applyDisplayOffset(entityId, tmp2Vec);
            float radius = coordSpaces.pixelsToWorld(9f);
            return Vector2.dst2(mouseX, mouseY, tmp2Vec.x, tmp2Vec.y) <= radius * radius ? entityId : null;
        }
        if (!mGameObject.has(entityId) || !isSelectableInViewport(entityId)) return null;
        float[] corners = computeOBBWorldCorners(entityId);
        if (corners == null) return null;
        float tolerance = PICK_TOLERANCE_PX * coordSpaces.worldUnitsPerPixel();
        return isDisplayedObbHit(corners, mouseX, mouseY, tolerance) ? entityId : null;
    }

    private float[] computeQuadWorldCorners(int entityId, boolean applyDisplayOffset) {
        OrientedBoundsComponent bounds = mOBB.getSafe(entityId, null);
        TransformComponent transform = mT.getSafe(entityId, null);
        if (bounds == null || transform == null) return null;
        QuadGeometryHelper.toWorldCorners(
                bounds,
                transform,
                mQuadDeform.getSafe(entityId, null),
                tmpCorners);
        if (applyDisplayOffset) applyDisplayOffset(entityId, tmpCorners);
        return tmpCorners;
    }

    private void applyDisplayOffset(int entityId, float[] corners) {
        applyDisplayOffset(entityId, corners, corners != null ? corners.length / 2 : 0);
    }

    private void updateCursorForHover(InputManipulationContext.Handle hovered,
                                      boolean dragging,
                                      InputManipulationContext.Mode mode,
                                      InputManipulationContext.Handle activeHandle) {
        if (gizmoSystem != null) {
            gizmoSystem.clearCursor();
        }

        if (movingPolygonVertexActive || movingQuadVertexActive) {
            if (!osCursorHidden) {
                setCursor(Cursor.SystemCursor.None);
                osCursorHidden = true;
            }
            return;
        }

        float objectRotationRad = 0f;
        IntArray sel = selectionService.getSelectionSnapshot();
        if (sel.size == 1 && mT.has(sel.get(0))) {
            int selectedEntity = sel.get(0);
            WorldTransformState state = mGameObject.has(selectedEntity) && gameObjectHierarchy != null
                    ? gameObjectHierarchy.worldTransforms() : null;
            objectRotationRad = state != null && state.isResolved(selectedEntity)
                    ? state.rotationRad[selectedEntity]
                    : mT.get(selectedEntity).rotationRad;
        }

        if (dragging) {
            if (!osCursorHidden) {
                setCursor(Cursor.SystemCursor.None);
                osCursorHidden = true;
            }

            if (mode == InputManipulationContext.Mode.HANDLE_RESIZE && gizmoSystem != null) {
                float axisAngle = handleAxisAngle(activeHandle);
                Vector2 cursorPos = tmpMouseWorld;

                if (sel.size == 1) {
                    computeHandleWorldPosition(sel.get(0), activeHandle, tmp2Vec);
                    cursorPos = tmp2Vec;
                }
                gizmoSystem.setCursor(CursorKind.RESIZE, objectRotationRad + axisAngle, cursorPos);
            }

            return;
        }

        boolean hasCustomCursor = false;

        if (hoveredQuadVertexIndex >= 0 || hoveredPolygonVertexIndex >= 0) {
            if (gizmoSystem != null) {
                gizmoSystem.setCursor(
                        CursorKind.MOVE,
                        0f,
                        tmpMouseWorld
                );
                hasCustomCursor = true;
            }
        } else if (hovered == InputManipulationContext.Handle.ROTATE) {
            if (gizmoSystem != null) {
                gizmoSystem.setCursor(CursorKind.ROTATE, objectRotationRad, tmpMouseWorld);
                hasCustomCursor = true;
            }
        } else if (hovered != InputManipulationContext.Handle.NONE
                && !isExplicitPhysicsEditMode()
                && !isSpatialBlockModeActive()
                && sel.size == 1
                && GameObjectHierarchyCommandSupport.isPhysicsAncestorScaleLocked(
                world, sel.first())) {
            if (gizmoSystem != null) {
                gizmoSystem.setCursor(CursorKind.FORBIDDEN, 0f, tmpMouseWorld);
                hasCustomCursor = true;
            }
        } else if (hovered != InputManipulationContext.Handle.NONE) {
            if (gizmoSystem != null) {
                float axisAngle = handleAxisAngle(hovered);
                gizmoSystem.setCursor(CursorKind.RESIZE, objectRotationRad + axisAngle, tmpMouseWorld);
                hasCustomCursor = true;
            }
        }

        if (hasCustomCursor) {
            if (!osCursorHidden) {
                setCursor(Cursor.SystemCursor.None);
                osCursorHidden = true;
            }
        } else {
            if (osCursorHidden) {
                setCursor(Cursor.SystemCursor.Arrow);
                osCursorHidden = false;
            }
        }
    }

    /** Releases picking's hover without taking the OS cursor from an asset drag or light tool. */
    public void clearHoverState() {
        ctx.setHovered(InputManipulationContext.Handle.NONE);
        clearHoveredPolygonVertex();
        hoveredQuadVertexIndex = -1;
        clearPhysicsHover();
        if (gizmoSystem != null) {
            gizmoSystem.clearCursor();
        }
        if (osCursorHidden) {
            if (!DragContext.get().active() && !lightValueCursor) {
                setCursor(Cursor.SystemCursor.Arrow);
            }
            osCursorHidden = false;
            lastCursor = Cursor.SystemCursor.Arrow;
        }
    }

    private void setCursor(Cursor.SystemCursor c) {
        if (lastCursor != c) {
            Gdx.graphics.setSystemCursor(c);
            lastCursor = c;
        }
    }

    private static float handleAxisAngle(InputManipulationContext.Handle h) {
        return switch (h) {
            case E, W -> 0f;
            case N, S -> (float) Math.PI * 0.5f;
            case NE, SW -> (float) Math.PI * 0.25f;
            case NW, SE -> (float) -Math.PI * 0.25f;
            default -> 0f;
        };
    }

    private void computeHandleWorldPosition(int entityId,
                                            InputManipulationContext.Handle handle,
                                            Vector2 out) {
        float[] obb = computeOBBWorldCorners(entityId);
        if (obb == null) {
            out.set(tmpMouseWorld);
            return;
        }

        switch (handle) {
            case N -> out.set(HandleLayout.midNX(obb), HandleLayout.midNY(obb));
            case S -> out.set(HandleLayout.midSX(obb), HandleLayout.midSY(obb));
            case E -> out.set(HandleLayout.midEX(obb), HandleLayout.midEY(obb));
            case W -> out.set(HandleLayout.midWX(obb), HandleLayout.midWY(obb));
            case NE -> out.set(HandleLayout.neX(obb), HandleLayout.neY(obb));
            case NW -> out.set(HandleLayout.nwX(obb), HandleLayout.nwY(obb));
            case SE -> out.set(HandleLayout.seX(obb), HandleLayout.seY(obb));
            case SW -> out.set(HandleLayout.swX(obb), HandleLayout.swY(obb));
            default -> out.set(tmpMouseWorld);
        }
    }
}
