package games.pixscape.studio.service;

import com.artemis.World;
import com.badlogic.gdx.scenes.scene2d.Stage;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.ParticleEmitterComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.studio.component.LayerMetaComponent;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.ui.modal.LightingConversionDialog;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.DeleteEntitiesCommandFactory;
import games.pixscape.studio.service.entitygraph.*;
import games.pixscape.studio.ui.main.WorldCanvas;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;

import java.util.Objects;
import java.util.function.BooleanSupplier;

public final class ClipboardService {

    private static final float PASTE_STEP_X = 16f;
    private static final float PASTE_STEP_Y = -16f;

    private final WorldCanvas canvas;
    private final World world;
    private final games.pixscape.studio.scene.SceneEditorContext editingContext;
    private final ProjectConfig project = ProjectConfig.getInstance();
    private final SelectionService selectionService;
    private final HistoryManager historyManager;
    private final SceneClipboard content;
    private final IntArray pendingVisuals = new IntArray(false, 16);

    private final EntityGraphCaptureService graphCaptureService;
    private final ClipboardSelectionNormalizer selectionNormalizer;
    private final EntityGraphInstantiationService graphInstantiationService;

    public ClipboardService(WorldCanvas canvas, IdentityRegistry identityRegistry) {
        this(canvas, identityRegistry, new SceneClipboard());
    }

    public ClipboardService(WorldCanvas canvas, IdentityRegistry identityRegistry, SceneClipboard content) {
        this.content = content;
        this.canvas = canvas;
        this.world = canvas.getEcsWorld();
        this.selectionService = canvas.getSelectionService();
        this.historyManager = canvas.getHistoryManager();

        if (identityRegistry == null) {
            throw new IllegalArgumentException("identityRegistry must not be null.");
        }

        this.graphCaptureService = new EntityGraphCaptureService(world);
        this.selectionNormalizer = new ClipboardSelectionNormalizer(world);
        editingContext = canvas.getSceneEditorContext();
        this.graphInstantiationService = new EntityGraphInstantiationService(
                world, historyManager, identityRegistry, canvas.getPhysicsService(),
                () -> editingContext.sceneMeta() != null && editingContext.sceneMeta().physicsEnabled,
                this::created,
                editingContext.layerService().documentType());

    }

    private void created(int entity) {
        canvas.requestParticleRuntimeAvailabilityRefreshIfParticleEntity(editingContext, entity);
        if (world.getMapper(AssetRefComponent.class).has(entity)
                || world.getMapper(TiledLayerComponent.class).has(entity)
                || world.getMapper(AnimationComponent.class).has(entity)
                || world.getMapper(ParticleEmitterComponent.class).has(entity)) {
            pendingVisuals.add(entity);
        }
    }

    /** Consume after ECS subscriptions settle, including rollback, undo and redo. */
    public void publishCreatedVisuals() {
        if (pendingVisuals.isEmpty() || !current()) {
            return;
        }
        try {
            for (int i = pendingVisuals.size - 1; i >= 0; i--) {
                if (!world.getEntityManager().isActive(pendingVisuals.get(i))) {
                    pendingVisuals.removeIndex(i);
                }
            }
            if (!pendingVisuals.isEmpty()) {
                canvas.refreshClipboardVisuals(pendingVisuals);
            }
        } finally {
            pendingVisuals.clear();
        }
    }

    public boolean hasContent() {
        return current() && !content.graph().isEmpty();
    }

    public void clear() {
        if (current()) {
            content.replace(EntityGraph.empty(), null);
        }
    }

    public boolean copySelection() {
        return copySelection(false);
    }

    public boolean copyVisualSelection() {
        return copySelection(true);
    }

    private boolean copySelection(boolean visualOnly) {
        if (!current()) {
            return false;
        }
        IntArray normalized = normalizeClipboardSelection();
        if (normalized == null) {
            return false;
        }
        try {
            var candidate = graphCaptureService.captureNormalizedClipboard(normalized, visualOnly);
            if (candidate.isEmpty()) {
                return false;
            }
            SpatialActorAdmission.requireGraphDestination(world, candidate, -1, EditorDocumentType.GAME_OBJECT);
            content.replace(candidate, editingContext.sceneIdentity());
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            report(rejected);
            return false;
        }
        return true;
    }

    public boolean cutSelection() {
        if (!current()) {
            return false;
        }
        IntArray normalized = normalizeClipboardSelection();
        if (normalized == null) {
            return false;
        }
        EntityGraph candidate;
        try {
            candidate = graphCaptureService.captureNormalizedClipboard(normalized);
            SpatialActorAdmission.requireGraphDestination(world, candidate, -1, EditorDocumentType.GAME_OBJECT);
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            report(rejected);
            return false;
        }
        if (candidate.isEmpty()) {
            return false;
        }

        IntArray cutEntities;
        try {
            cutEntities = graphCaptureService.captureNormalizedClipboardCutEntities(normalized);
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            report(rejected);
            return false;
        }
        historyManager.execute(DeleteEntitiesCommandFactory.create(
                world,
                historyManager.historyIds(),
                cutEntities,
                entityId -> canvas.requestParticleRuntimeAvailabilityRefreshIfParticleEntity(
                        editingContext, entityId)));
        content.replace(candidate, editingContext.sceneIdentity());
        selectionService.clearSelection();
        return true;
    }

    public boolean canPasteIntoSelection() {
        if (!hasContent()) {
            return false;
        }
        var selection = selectionService.getSelectionSnapshot();
        return selection.size == 1 && world.getMapper(GameObjectComponent.class).has(selection.first());
    }

    /** Capture the document incarnation and the targets of a menu or modal action. */
    public BooleanSupplier actionGuard() {
        var selection = selectionService.getSelectionSnapshot();
        var layer = resolveClipboardDestination();
        int attachment = editingContext.attachCount();
        String scene = editingContext.sceneIdentity();
        long revision = content.revision();
        long history = historyManager.getMutationRevision();
        int step = content.step(scene);
        return () -> current() && attachment == editingContext.attachCount()
                && Objects.equals(scene, editingContext.sceneIdentity())
                && revision == content.revision() && step == content.step(scene)
                && history == historyManager.getMutationRevision()
                && Objects.equals(layer, resolveClipboardDestination())
                && selection.equals(selectionService.getSelectionSnapshot());
    }

    public void pasteIntoSelection(Stage stage) {
        if (!canPasteIntoSelection()) {
            return;
        }
        if (resolveClipboardDestination() == null) {
            canvas.showCompositionDiagnostic("Choose an existing, unlocked destination layer before pasting.");
            return;
        }
        try {
            var guard = actionGuard();
            int step = content.step(editingContext.sceneIdentity());
            var graph = content.forDestination(editingContext.sceneIdentity());
            canvas.validateClipboardAssets(graph);
            var intent = graphInstantiationService.preparePasteInto(graph,
                    selectionService.getFirstSelectedEntityId(), step * PASTE_STEP_X, step * PASTE_STEP_Y);
            LightingConversionDialog.insert(stage, intent, "paste",
                    () -> {
                        if (!guard.getAsBoolean() || !canPasteIntoSelection()) {
                            return false;
                        }
                        canvas.validateClipboardAssets(graph);
                        return true;
                    }, this::selectPaste);
        } catch (RuntimeException rejected) {
            report(rejected);
        }
    }

    public boolean paste() {
        if (!hasContent()) {
            return false;
        }
        var destination = resolveClipboardDestination();
        if (destination == null) {
            canvas.showCompositionDiagnostic("Choose an existing, unlocked destination layer before pasting.");
            return false;
        }
        if (!graphInstantiationService.isInstantiationAllowed(content.graph())) {
            canvas.showCompositionDiagnostic("This clipboard content requires scene Physics.");
            return false;
        }
        try {
            var graph = content.forDestination(editingContext.sceneIdentity());
            canvas.validateClipboardAssets(graph);
            SpatialActorAdmission.requireGraphDestination(
                    world, graph, destination.layerIndex(), editingContext.layerService().documentType());
            var guard = actionGuard();
            if (!historyManager.prepareLightCreation(graph.activeLightCount(), () -> {
                if (guard.getAsBoolean()) {
                    paste();
                }
            })) {
                return false;
            }
            int step = content.step(editingContext.sceneIdentity());
            return selectPaste(graphInstantiationService.instantiate(graph, destination.layerIndex(),
                    step * PASTE_STEP_X, step * PASTE_STEP_Y, "Paste"));
        } catch (RuntimeException rejected) {
            report(rejected);
            return false;
        }
    }

    private boolean selectPaste(EntityGraphInstantiationResult result) {
        if (result.createdRootIds().size == 0) {
            return false;
        }

        content.pasted(editingContext.sceneIdentity());
        selectionService.clearSelection();
        selectionService.selectOnly(result.createdRootIds().get(0));
        for (int i = 1; i < result.createdRootIds().size; i++) {
            selectionService.selectAdd(result.createdRootIds().get(i));
        }

        return true;
    }

    private IntArray normalizeClipboardSelection() {
        if (selectionService.getInspectedFootprintOwner() >= 0) {
            return null;
        }
        try {
            return selectionNormalizer.normalize(selectionService.getSelectionSnapshot());
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            report(rejected);
            return null;
        }
    }

    private void report(RuntimeException failure) {
        Throwable reason = failure.getCause() != null ? failure.getCause() : failure;
        String message = reason.getMessage();
        canvas.showCompositionDiagnostic(message == null || message.isBlank()
                ? "The clipboard operation could not be completed." : message);
    }

    private boolean current() {
        return ProjectConfig.getInstance() == project && editingContext == canvas.getAttachedSceneContext();
    }

    private ResolvedClipboardDestination resolveClipboardDestination() {
        LayerService layers = editingContext.layerService();
        if (layers == null) return null;

        int layerEntityId = selectionService.getActivelayerId();
        if (layerEntityId < 0
                || !world.getEntityManager().isActive(layerEntityId)) {
            return null;
        }

        LayerComponent layer = world.getMapper(LayerComponent.class).getSafe(layerEntityId, null);
        if (layer == null || layers.getLayerEntity(layer.layerIndex) != layerEntityId) {
            return null;
        }

        var meta = world.getMapper(LayerMetaComponent.class).getSafe(layerEntityId, null);
        if (meta != null && meta.locked) {
            return null;
        }
        return new ResolvedClipboardDestination(layerEntityId, layer.layerIndex, layer);
    }

    private record ResolvedClipboardDestination(int entity, int layerIndex, LayerComponent component) {
    }
}
