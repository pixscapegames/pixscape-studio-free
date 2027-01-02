package games.pixscape.studio.scene;

import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.studio.service.physics.PhysicsBodyLifecycleService;
import games.pixscape.studio.service.physics.PhysicsShapeEditService;
import games.pixscape.studio.service.physics.PhysicsJointEditService;
import games.pixscape.studio.service.physics.ScenePhysicsSettingsService;
import com.artemis.World;
import com.badlogic.gdx.utils.Disposable;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.event.Notifications;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.LayerService;
import games.pixscape.studio.service.SelectionService;
import games.pixscape.studio.service.StudioEditingMode;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.physics.PhysicsSelectionReconciler;
import games.pixscape.studio.service.physics.PhysicsSelectionService;
import games.pixscape.studio.service.property.EntityPropertyService;
import games.pixscape.studio.service.property.LayerPropertyService;
import games.pixscape.studio.service.spatial.SpatialBlockSelectionService;
import games.pixscape.studio.service.spatial.SpatialTileSelectionService;
import games.pixscape.studio.service.tiled.TiledAllocatorService;

import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.IntConsumer;

/**
 * Owns the mutable editor state for one open Scene or Game Object document.
 *
 * <p>The context remains alive while its document tab is open. Activation only attaches its
 * state to the shared WorldCanvas; it never reloads or disposes the World.</p>
 */
public final class SceneEditorContext implements Disposable {
    public static final int DEFAULT_HISTORY_CAPACITY = 1024;

    private final IntArray pendingGraphVisuals = new IntArray(false, 16);
    private final EntityPropertyService entityProperties = new EntityPropertyService(this);
    private boolean graphRefreshPending;
    private final Set<IntConsumer> expiryListeners = Collections.newSetFromMap(new WeakHashMap<>());

    /** Each observer owns its listener. Neither the document nor history retains a client. */
    public void observeReferenceExpiry(IntConsumer listener) {
        expiryListeners.add(listener);
    }

    /** Retire a public handle across observers, without changing its native history identity. */
    public void expireReferences(int stable) {
        var notifications = new Notifications();
        for (var listener : expiryListeners) {
            notifications.run(() -> listener.accept(stable));
        }
        notifications.check();
    }

    /** Graph creation and removal settle at the next ECS step of this document. */
    public IntArray queueGraphVisuals() {
        graphRefreshPending = true;
        return pendingGraphVisuals;
    }

    /** Inspect this document's additions without consuming the post-ECS projection. */
    public void visitPendingGraphVisuals(IntConsumer visit) {
        for (int i = 0; i < pendingGraphVisuals.size; i++) {
            visit.accept(pendingGraphVisuals.get(i));
        }
    }

    public IntArray takeGraphVisuals() {
        if (!graphRefreshPending) {
            return null;
        }
        graphRefreshPending = false;
        return pendingGraphVisuals;
    }

    private final HistoryManager historyManager;
    private final EditorDocumentType documentType;
    /**
     * Non-owning compatibility projection; HUD/document activation remains application-owned.
     */
    private final StudioEditingModeService editingModeService;
    private final PhysicsSelectionService physicsSelectionService;
    private final PhysicsSelectionReconciler physicsSelectionReconciler;
    private final SpatialBlockSelectionService spatialBlockSelectionService;
    private final SpatialTileSelectionService spatialTileSelectionService;
    private final EventFlow.SubscriptionScope activeEventScope;

    private World world;
    private SceneMeta sceneMeta;
    private IdentityRegistry identityRegistry;
    private LayerService layerService;
    private LayerPropertyService layerProperties;
    private SelectionService selectionService;
    private String sceneIdentity;
    private StudioEditingMode sceneSubmode = StudioEditingMode.NORMAL;
    private float cameraX;
    private float cameraY;
    private float cameraZoom = 1f;
    private boolean viewStateInitialized;
    private boolean explicitSaveRequired;
    private boolean active;
    private int attachCount;
    private int detachCount;
    private long processedFrameCount;
    private long geometryRevision = -1;
    private Runnable dirtyStateListener;
    private long observedRecoveryFailures;
    private long generation;
    private int resetCount;
    private int disposeCount;
    private boolean disposed;
    private int appliedAtlasPublicationRevision;
    private long atlasSynchronizationCount;

    public SceneEditorContext(String initialSceneIdentity,
                              StudioEditingModeService editingModeService) {
        this(initialSceneIdentity, editingModeService, EditorDocumentType.SCENE);
    }

    public SceneEditorContext(String initialSceneIdentity, StudioEditingModeService editingModeService,
                              EditorDocumentType documentType) {
        if (documentType != EditorDocumentType.SCENE && documentType != EditorDocumentType.GAME_OBJECT) {
            throw new IllegalArgumentException("A world editing context requires a Scene or Game Object document.");
        }
        this.documentType = documentType;
        this.editingModeService = Objects.requireNonNull(editingModeService, "editingModeService");
        activeEventScope = EventFlow.i().newSubscriptionScope(this::isActive);
        historyManager = new HistoryManager(DEFAULT_HISTORY_CAPACITY);
        physicsSelectionService = new PhysicsSelectionService(editingModeService);
        physicsSelectionReconciler = new PhysicsSelectionReconciler(physicsSelectionService);
        spatialBlockSelectionService = new SpatialBlockSelectionService(editingModeService);
        spatialTileSelectionService = new SpatialTileSelectionService();
        sceneIdentity = normalizeIdentity(initialSceneIdentity);
    }

    /**
     * Completes the single context after WorldCanvas has assembled the Runtime World.
     */
    public SelectionService initializeWorld(World ownedWorld,
                                            TiledAllocatorService tiledAllocatorService,
                                            SceneMeta sceneMeta) {
        ensureUsable();
        if (world != null) throw new IllegalStateException("Scene context already owns a World.");
        world = Objects.requireNonNull(ownedWorld, "ownedWorld");
        this.sceneMeta = sceneMeta;
        identityRegistry = new IdentityRegistry();
        identityRegistry.bind(world, sceneMeta);
        identityRegistry.rebuild();
        layerService = new LayerService(
                world,
                Objects.requireNonNull(tiledAllocatorService, "tiledAllocatorService"),
                historyManager.historyIds(),
                identityRegistry, documentType);
        layerProperties = new LayerPropertyService(layerService, historyManager,
                this::isActive, this::generation, this::attachCount);
        selectionService = new SelectionService(world, layerService, editingModeService);
        layerService.bindEditorVisibility(
                games.pixscape.studio.configuration.ProjectConfig.getInstance().projectDirectoryPath,
                sceneMeta != null ? sceneMeta.file : null);
        physicsSelectionReconciler.bindWorld(world);
        physicsSelectionService.setContextActive(false);
        spatialBlockSelectionService.setContextActive(false);
        spatialTileSelectionService.setContextActive(false);
        return selectionService;
    }

    /**
     * Clears per-Scene editor state at the existing single-Scene replacement boundary.
     */
    public void resetForSceneReplacement(int sourceTag) {
        ensureInitialized();
        boolean replacingMaterializedScene = sceneIdentity != null;
        selectionService.clearTiledMapEditingTarget();
        selectionService.clearSelection();
        physicsSelectionService.clear();
        spatialBlockSelectionService.clear();
        spatialTileSelectionService.clear();
        editingModeService.reset(sourceTag);
        sceneSubmode = StudioEditingMode.NORMAL;
        pendingGraphVisuals.clear();
        graphRefreshPending = false;
        geometryRevision = -1;
        historyManager.clear();
        historyManager.historyIds().clear();
        sceneIdentity = null;
        appliedAtlasPublicationRevision = 0;
        if (replacingMaterializedScene) {
            generation++;
            resetCount++;
        }
    }

    /**
     * Binds the canonical identity of the Scene loaded into this single live context.
     */
    public void bindSceneIdentity(String canonicalSceneIdentity) {
        ensureInitialized();
        sceneIdentity = Objects.requireNonNull(
                normalizeIdentity(canonicalSceneIdentity), "canonicalSceneIdentity");
    }

    public EditorDocumentType documentType() {
        return documentType;
    }

    public String sceneIdentity() {
        return sceneIdentity;
    }

    public long generation() {
        return generation;
    }

    public int appliedAtlasPublicationRevision() {
        return appliedAtlasPublicationRevision;
    }

    public long atlasSynchronizationCount() {
        return atlasSynchronizationCount;
    }

    /** Applies a newer publication once, acknowledging it only after every consumer succeeds. */
    public void synchronizeAtlasPublication(int revision, Runnable rebind) {
        ensureInitialized();
        if (!isActive() || documentType != EditorDocumentType.SCENE
                || revision <= appliedAtlasPublicationRevision) {
            return;
        }
        rebind.run();
        appliedAtlasPublicationRevision = revision;
        atlasSynchronizationCount++;
    }

    public int resetCount() {
        return resetCount;
    }

    public int disposeCount() {
        return disposeCount;
    }

    public boolean isDisposed() {
        return disposed;
    }

    public boolean isInitialized() {
        return world != null && !disposed;
    }

    public boolean isActive() {
        return active && !disposed;
    }

    public int attachCount() {
        return attachCount;
    }

    public int detachCount() {
        return detachCount;
    }

    public long processedFrameCount() {
        return processedFrameCount;
    }

    public World world() {
        ensureInitialized();
        return world;
    }

    /**
     * Technical settings belong to this World, including standalone asset editing Worlds.
     */
    public SceneMeta sceneMeta() {
        ensureInitialized();
        return sceneMeta;
    }

    public LayerPropertyService layerProperties() {
        ensureInitialized();
        return layerProperties;
    }

    public EntityPropertyService entityProperties() {
        ensureInitialized();
        return entityProperties;
    }

    private ScenePhysicsSettingsService scenePhysics;

    private PhysicsBodyLifecycleService bodies;
    private PhysicsShapeEditService shapes;
    private PhysicsJointEditService joints;

    public PhysicsJointEditService joints() {
        return joints;
    }

    public PhysicsShapeEditService shapes() {
        return shapes;
    }


    public PhysicsBodyLifecycleService bodies() {
        return bodies;
    }

    public void bindScenePhysics(ScenePhysicsSettingsService.Binding binding, PhysicsService physics) {
        bindScenePhysics(binding);
        if (scenePhysics != null) {
            bodies = new PhysicsBodyLifecycleService(world, historyManager, scenePhysics, physics, layerService);
            joints = new PhysicsJointEditService(world, historyManager, bodies, physics, physicsSelectionReconciler);
            shapes = new PhysicsShapeEditService(world, historyManager, bodies, physics,
                    physicsSelectionService, physicsSelectionReconciler);
        }
    }

    public void bindScenePhysics(ScenePhysicsSettingsService.Binding binding) {
        bodies = null;
        shapes = null;
        ensureInitialized();
        if (documentType == EditorDocumentType.SCENE) {
            scenePhysics = new ScenePhysicsSettingsService(world, sceneMeta, historyManager, binding);
        }
    }

    public ScenePhysicsSettingsService scenePhysics() {
        return scenePhysics;
    }

    public HistoryManager historyManager() {
        ensureUsable();
        return historyManager;
    }

    /** Native layer-row activation. Callers decide whether reselecting a row is intentional. */
    public void activateLayer(int layer) {
        ensureInitialized();
        selectionService.clearSelection();
        physicsSelectionService.clear();
        selectionService.setActivelayerId(layer);
    }

    public SelectionService selectionService() {
        ensureInitialized();
        return selectionService;
    }

    public LayerService layerService() {
        ensureInitialized();
        return layerService;
    }

    public IdentityRegistry identityRegistry() {
        ensureInitialized();
        return identityRegistry;
    }

    public PhysicsSelectionService physicsSelectionService() {
        ensureUsable();
        return physicsSelectionService;
    }

    public PhysicsSelectionReconciler physicsSelectionReconciler() {
        ensureUsable();
        return physicsSelectionReconciler;
    }

    public SpatialBlockSelectionService spatialBlockSelectionService() {
        ensureUsable();
        return spatialBlockSelectionService;
    }

    public SpatialTileSelectionService spatialTileSelectionService() {
        ensureUsable();
        return spatialTileSelectionService;
    }

    public StudioEditingMode sceneSubmode() {
        return sceneSubmode;
    }

    public void rememberSceneSubmode(StudioEditingMode mode) {
        if (mode != null && mode != StudioEditingMode.HUD) sceneSubmode = mode;
    }

    public void captureView(float x, float y, float zoom) {
        ensureUsable();
        cameraX = x;
        cameraY = y;
        cameraZoom = zoom > 0f ? zoom : 1f;
        viewStateInitialized = true;
    }

    public boolean hasViewState() {
        return viewStateInitialized;
    }

    public float cameraX() {
        return cameraX;
    }

    public float cameraY() {
        return cameraY;
    }

    public float cameraZoom() {
        return cameraZoom;
    }

    public void markExplicitSaveRequired() {
        ensureUsable();
        explicitSaveRequired = true;
        notifyDirtyStateChanged();
    }

    public void markSaved() {
        ensureUsable();
        historyManager.markSaved();
        explicitSaveRequired = false;
        notifyDirtyStateChanged();
    }

    public boolean isDirty() {
        ensureUsable();
        return historyManager.isDirty() || explicitSaveRequired;
    }

    public void setDirtyStateListener(Runnable listener) {
        dirtyStateListener = listener;
        historyManager.setListener((undoSize, redoSize, undoLabel, redoLabel, dirty) -> {
            if (observedRecoveryFailures != historyManager.getRecoveryFailures()) {
                observedRecoveryFailures = historyManager.getRecoveryFailures();
                refreshAfterFailedRecovery();
            }
            notifyDirtyStateChanged();
        });
    }

    private void refreshAfterFailedRecovery() {
        if (!isActive() || !isInitialized()) {
            return;
        }
        // AtomicCommand discarded the staged events. Show the surviving model without reapplying a step.
        var events = EventFlow.i();
        int tag = EventFlow.tag(this);
        events.publish(new EventFlow.LayerOrderChanged(tag));
        if (selectionService.getSelectionSnapshot().size > 0) {
            selectionService.publishCurrentSelection();
        } else if (selectionService.peekTiledMapEditingTarget() < 0) {
            events.publish(new EventFlow.CurrentLayerChanged(selectionService.getActivelayerId(),
                    SelectionService.SelectionSource.PROGRAMMATIC, tag));
        }
    }

    private void notifyDirtyStateChanged() {
        if (dirtyStateListener != null) dirtyStateListener.run();
    }

    /**
     * Lifecycle hook called only by the shared canvas attachment seam.
     */
    public void attached() {
        ensureInitialized();
        if (active) return;
        active = true;
        geometryRevision = -1;
        attachCount++;
        physicsSelectionService.setContextActive(true);
        spatialBlockSelectionService.setContextActive(true);
        spatialTileSelectionService.setContextActive(true);
    }

    /**
     * Suspension preserves all Scene-owned state.
     */
    public void detached() {
        if (!active) return;
        active = false;
        detachCount++;
        physicsSelectionService.setContextActive(false);
        spatialBlockSelectionService.setContextActive(false);
        spatialTileSelectionService.setContextActive(false);
    }

    public void recordProcessedFrame() {
        ensureInitialized();
        if (!active) throw new IllegalStateException("Inactive Scene context cannot process.");
        if (bodies != null) {
            bodies.afterFrame();
        }
        processedFrameCount++;
        geometryRevision = historyManager.getMutationRevision();
    }

    /** Reject reads between an authored edit and the next completed world step. */
    public boolean hasCurrentGeometry() {
        return active && geometryRevision == historyManager.getMutationRevision();
    }

    public void collectActiveUiSubscriptions(Runnable registration) {
        activeEventScope.run(registration);
    }

    @Override
    public void dispose() {
        if (disposed) return;
        disposed = true;
        disposeCount++;
        detached();
        physicsSelectionReconciler.bindWorld(null);
        physicsSelectionService.dispose();
        spatialBlockSelectionService.dispose();
        spatialTileSelectionService.dispose();
        activeEventScope.close();
        expiryListeners.clear();
        if (identityRegistry != null) identityRegistry.bind(null, null);
        if (world != null) world.dispose();
        world = null;
        bodies = null;
        shapes = null;
        scenePhysics = null;
        sceneMeta = null;
        selectionService = null;
        layerService = null;
        identityRegistry = null;
        sceneIdentity = null;
    }

    private void ensureInitialized() {
        ensureUsable();
        if (world == null) throw new IllegalStateException("Scene context has no World yet.");
    }

    private void ensureUsable() {
        if (disposed) throw new IllegalStateException("Scene context is disposed.");
    }

    private static String normalizeIdentity(String identity) {
        if (identity == null) return null;
        String normalized = identity.trim();
        return normalized.isEmpty() ? null : normalized;
    }
}
