package games.pixscape.studio.automation;

import com.artemis.World;
import com.artemis.WorldConfigurationBuilder;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.TiledMapLayerComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.runtime.tiled.TiledMapHierarchy;
import games.pixscape.runtime.tiled.TiledProjection;
import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.automation.StudioAutomation.Page;
import games.pixscape.studio.automation.StudioAutomation.Read;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.initializer.TiledMapInitializer;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.SelectionService.SelectionSource;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.property.LayerPropertyService.Patch;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
import games.pixscape.studio.service.tiled.TiledPaintService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class SceneLayersTest {
    private final SceneEditorContext context = new SceneEditorContext("scene", new StudioEditingModeService());
    private final World world = new World(new WorldConfigurationBuilder()
            .with(new DirtyTrackerSystem(32), new GameObjectHierarchySystem(32)).build());
    private final EditorDocumentManager documents = new EditorDocumentManager();
    private final Page page = new Page(0, 100);
    private boolean idle = true;
    private final StudioAutomation studio = new StudioAutomation(documents, ctx -> true, () -> null, () -> {
        context.historyManager().undo();
        return true;
    }, null, () -> true, () -> false, () -> idle);
    private String scene;

    @Before
    public void open() {
        context.initializeWorld(world, new TiledAllocatorService(), new SceneMeta("Scene", "scene.json"));
        documents.openScene("scene", "Scene", context);
        context.attached();
        scene = studio.scene(page).sceneRef();
    }

    @After
    public void close() {
        context.dispose();
        EventFlow.i().discardPending();
    }

    private long revision() {
        return context.historyManager().getMutationRevision();
    }

    private int layer(int index) {
        return context.layerService().getLayerEntity(index);
    }

    private int item(int index) {
        int id = world.create();
        world.getMapper(EntityIndexComponent.class).create(id).layerIndex = index;
        var transform = world.getMapper(TransformComponent.class).create(id);
        transform.scaleX = transform.scaleY = 1;
        context.identityRegistry().ensureStableId(id);
        return id;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> rows(boolean detailed) {
        return (List<Map<String, Object>>) studio.layers(new Read(scene, revision()), page, detailed).get("layers");
    }

    private List<String> order() {
        return rows(false).reversed().stream().map(row -> (String) row.get("layerRef")).toList();
    }

    private List<String> setupLayers() {
        for (int i = 0; i < 4; i++) {
            context.layerService().addLayerTop("Same");
        }
        world.process();
        context.selectionService().setActivelayerId(layer(1));
        return order();
    }

    private void refused(String code, Runnable action) {
        long revision = revision();
        int cursor = context.historyManager().getCursor();
        var before = order();
        assertEquals(code, assertThrows(Failure.class, action::run).getMessage());
        assertEquals(revision, revision());
        assertEquals(cursor, context.historyManager().getCursor());
        assertEquals(before, order());
    }

    @Test
    public void firstLayerAndAnchorsUseNativeHistoryAndRevokeRemovedReferences() {
        var history = context.historyManager();
        var first = studio.createLayer(scene, 0, " First ", null, null);
        var ref = (String) first.get("layerRef");
        assertEquals(0, first.get("index"));
        assertEquals("First", rows(false).getFirst().get("name"));
        var result = studio.undo(scene, 1, (String) first.get("undoToken"));
        assertEquals(new StudioAutomation.LayerUndone(ref, false, 2), result);
        assertNull(studio.scene(page).activeLayer());
        refused("INVALID_REFERENCE", () -> studio.setActiveLayer(scene, 2, ref));
        history.redo();
        world.process();
        String restored = studio.scene(page).activeLayer().layerRef();
        assertNotEquals(restored, ref);
        assertEquals(0, studio.createLayer(scene, 3, "Bottom", null, restored).get("index"));
        assertEquals(1, studio.createLayer(scene, 4, "Middle", null, null).get("index"));
        history.undo();
        assertEquals(layer(0), context.selectionService().getActivelayerId());
        history.redo();
        assertEquals(layer(1), context.selectionService().getActivelayerId());
        assertEquals(2, studio.createLayer(scene, 7, "Extra", order().get(1), null).get("index"));
    }

    @Test
    public void allTwentyFourAnchorPairsKeepOwnershipSelectionAndIdentity() {
        var refs = setupLayers();
        var roots = List.of(item(0), item(1), item(2), item(3));
        world.getMapper(GameObjectComponent.class).create(roots.get(2));
        int child = item(1);
        world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId =
                context.identityRegistry().getStableId(roots.get(2));
        world.getMapper(LayerComponent.class).get(layer(3)).spatialEnabled = true;
        world.process();
        int active = layer(1);
        context.selectionService().selectOnly(roots.get(1), SelectionSource.TREE);
        int noops = 0;
        for (String source : refs) {
            for (String anchor : refs) {
                if (anchor.equals(source)) {
                    continue;
                }
                for (boolean above : List.of(true, false)) {
                    var expected = new ArrayList<>(refs);
                    expected.remove(source);
                    expected.add(expected.indexOf(anchor) + (above ? 1 : 0), source);
                    long revision = revision();
                    boolean redo = context.historyManager().canRedo();
                    var result = studio.reorderLayer(scene, revision, source, above ? anchor : null, above ? null : anchor);
                    world.process();
                    assertEquals(expected, order());
                    assertEquals(refs.indexOf(source), result.get("previousIndex"));
                    assertEquals(expected.indexOf(source), result.get("index"));
                    assertEquals(active, context.selectionService().getActivelayerId());
                    assertTrue(context.selectionService().isOnlySelected(roots.get(1)));
                    for (int i = 0; i < roots.size(); i++) {
                        assertEquals(expected.indexOf(refs.get(i)), context.layerService().getEffectiveLayerIndex(roots.get(i)));
                    }
                    assertEquals(expected.indexOf(refs.get(2)), context.layerService().getEffectiveLayerIndex(child));
                    assertEquals(1, world.getMapper(EntityIndexComponent.class).get(child).layerIndex);
                    assertTrue(world.getMapper(LayerComponent.class).get(layer(expected.indexOf(refs.get(3)))).spatialEnabled);
                    if (expected.equals(refs)) {
                        noops++;
                        assertFalse(result.containsKey("undoToken"));
                        assertEquals(redo, context.historyManager().canRedo());
                        assertEquals(revision, revision());
                    } else {
                        assertEquals(revision + 1, revision());
                        var undo = studio.undo(scene, revision(), (String) result.get("undoToken"));
                        assertEquals(new StudioAutomation.LayerUndone(source, true, revision + 2), undo);
                        world.process();
                        assertEquals(refs, order());
                    }
                }
            }
        }
        assertEquals(6, noops);
        assertEquals(36, revision());
        assertEquals(0, context.historyManager().getCursor());
    }

    @Test
    public void pendingRootMovesWithOwnerAndPhysicsFocusBlocksActivation() {
        var refs = setupLayers();
        int pending = item(0);
        context.physicsSelectionService().focusBody(pending);
        refused("BUSY", () -> studio.setActiveLayer(scene, 0, refs.get(0)));
        assertEquals(pending, context.physicsSelectionService().getFocusedBodyEid());
        context.physicsSelectionService().clear();
        var change = studio.reorderLayer(scene, 0, refs.get(0), refs.get(3), null);
        assertEquals(3, context.layerService().getEffectiveLayerIndex(pending));
        world.process();
        studio.undo(scene, 1, (String) change.get("undoToken"));
        assertEquals(0, context.layerService().getEffectiveLayerIndex(pending));
        var ids = context.historyManager().historyIds();
        ids.bind(layer(1), ids.allocateHistoryId());
        var active = studio.scene(page).activeLayer().layerRef();
        assertNotEquals(refs.get(1), active);
        assertEquals(active, order().get(1));
    }

    @Test
    public void activationAndRevocationDoNotTurnIntoDocumentEdits() {
        var refs = setupLayers();
        int entity = item(1);
        world.process();
        context.selectionService().selectOnly(entity, SelectionSource.TREE);
        var same = studio.setActiveLayer(scene, 0, refs.get(1));
        assertEquals(false, same.get("changed"));
        assertTrue(context.selectionService().isOnlySelected(entity));
        assertEquals(true, studio.setActiveLayer(scene, 0, refs.get(2)).get("changed"));
        assertEquals(0, context.selectionService().getSelectionSnapshot().size);
        refused("INVALID_REFERENCE", () -> studio.setActiveLayer(scene, 0, refs.get(1)));
        assertNotEquals(refs.get(1), order().get(1));
        assertEquals(0, revision());
        assertFalse(context.isDirty());
        var created = studio.createLayer(scene, 0, "Extra", null, null);
        studio.setActiveLayer(scene, 1, refs.get(0));
        studio.undo(scene, 1, (String) created.get("undoToken"));
        assertEquals(layer(0), context.selectionService().getActivelayerId());
    }

    @Test
    public void explicitUnlockOnlyAndUndoWithoutGrantingContentAccess() {
        var refs = setupLayers();
        String ref = refs.get(2);
        var change = studio.setLayerProperties(scene, 0, ref, new Patch("Same", "hello", false, true, true, 0f, 10f));
        assertFalse(rows(false).get(1).containsKey("properties"));
        var properties = (Map<?, ?>) rows(true).get(1).get("properties");
        assertEquals(Map.of("enabled", true, "factorX", 0f, "factorY", 10f), properties.get("parallax"));
        assertEquals("hello", properties.get("description"));
        studio.setActiveLayer(scene, 1, ref);
        refused("LAYER_LOCKED", () -> studio.setLayerProperties(scene, 1, ref,
                new Patch("bad", null, null, false, null, null, null)));
        refused("LAYER_LOCKED", () -> studio.reorderLayer(scene, 1, ref, null, refs.get(0)));
        refused("LAYER_LOCKED", () -> studio.setLayerProperties(scene, 1, ref, Patch.visibility(true)));
        studio.undo(scene, 1, (String) change.get("undoToken"));
        assertFalse(context.layerService().meta(2).locked);
        assertEquals(layer(2), context.selectionService().getActivelayerId());
        studio.setLayerProperties(scene, 2, ref, Patch.lock(true));
        studio.setLayerProperties(scene, 3, ref, Patch.lock(false));
        assertFalse(context.layerService().meta(2).locked);
    }

    @Test
    public void invalidChangesAndAdjacentNoopKeepTokenAndState() {
        var refs = setupLayers();
        String ref = refs.get(0);
        var change = studio.setLayerProperties(scene, 0, ref, Patch.visibility(false));
        refused("STALE_REVISION", () -> studio.setActiveLayer(scene, 0, ref));
        refused("INVALID_ANCHOR", () -> studio.reorderLayer(scene, 1, ref, ref, null));
        refused("INVALID_ANCHOR", () -> studio.reorderLayer(scene, 1, ref, null, null));
        refused("INVALID_ANCHOR", () -> studio.createLayer(scene, 1, "X", ref, refs.get(1)));
        refused("INVALID_NAME", () -> studio.createLayer(scene, 1, "   ", null, null));
        refused("INVALID_NAME", () -> studio.setLayerProperties(scene, 1, ref,
                new Patch("a/b", "", true, true, null, null, null)));
        refused("PARALLAX_DISABLED", () -> studio.setLayerProperties(scene, 1, ref,
                new Patch("x", "", true, true, false, 1f, 1f)));
        for (float value : List.of(-1f, 11f, Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)) {
            refused("INVALID_FACTOR", () -> studio.setLayerProperties(scene, 1, ref,
                    new Patch("x", "", true, true, true, .3f, value)));
        }
        assertEquals(false, studio.setLayerProperties(scene, 1, ref, Patch.visibility(false)).get("changed"));
        assertEquals(false, studio.reorderLayer(scene, 1, ref, null, refs.get(1)).get("changed"));
        assertEquals(false, rows(true).getLast().get("visible"));
        studio.undo(scene, 1, (String) change.get("undoToken"));
        assertEquals(true, rows(true).getLast().get("visible"));
    }

    @Test
    public void staleHandlesInteractionAndTiledFocus() {
        var refs = setupLayers();
        String ref = refs.get(0);
        refused("INVALID_REFERENCE", () -> studio.setActiveLayer(scene, 0, "HUD"));
        idle = false;
        refused("BUSY", () -> studio.createLayer(scene, 0, "X", null, null));
        idle = true;
        int tile = item(1);
        world.getMapper(TiledLayerComponent.class).create(tile);
        world.process();
        context.selectionService().setTiledMapEditingTarget(tile, SelectionSource.TREE);
        refused("BUSY", () -> studio.setActiveLayer(scene, 0, ref));
        assertEquals(tile, context.selectionService().peekTiledMapEditingTarget());
        context.selectionService().clearTiledMapEditingTarget();
        context.detached();
        context.attached();
        String next = studio.scene(page).sceneRef();
        assertNotEquals(next, scene);
        assertEquals("INVALID_REFERENCE", assertThrows(Failure.class, () -> studio.setActiveLayer(scene, 0, ref)).getMessage());
        scene = next;
        refused("INVALID_REFERENCE", () -> studio.setActiveLayer(next, 0, ref));
        var current = order().getFirst();
        var ids = context.historyManager().historyIds();
        ids.bind(layer(0), ids.allocateHistoryId());
        assertEquals("INVALID_REFERENCE", assertThrows(Failure.class, () -> studio.setActiveLayer(next, 0, current)).getMessage());
    }

    @Test
    public void unrecordedContentAndStateChangesPreventDestructiveUndo() {
        setupLayers();
        var created = studio.createLayer(scene, 0, "Mist", null, null);
        String token = (String) created.get("undoToken");
        int root = item(2);
        refused("UNDO_CONFLICT", () -> studio.undo(scene, 1, token));
        world.process();
        assertEquals(2, context.layerService().getEffectiveLayerIndex(root));
        assertEquals(5, context.layerService().count());
        var edit = studio.setLayerProperties(scene, 1, (String) created.get("layerRef"), Patch.visibility(false));
        context.layerService().meta(2).description = "External";
        refused("UNDO_CONFLICT", () -> studio.undo(scene, 2, (String) edit.get("undoToken")));
    }

    private Map<String, Object> previewLayer(String layer) {
        return studio.deleteLayer(scene, layer, revision(), true, null);
    }

    private List<?> affected(Map<String, Object> result) {
        return ((List<?>) result.get("affected")).stream().map(row -> ((Map<?, ?>) row).get("entityRef")).toList();
    }

    @Test
    public void evenEmptyLayersRequireTheirOwnPreviewAndExactConfirmation() {
        var refs = setupLayers();
        var layer = refs.get(2);
        refused("PREVIEW_REQUIRED", () -> studio.deleteLayer(scene, layer, 0, false, List.of()));
        var preview = previewLayer(layer);
        assertEquals(0, preview.get("affectedCount"));
        assertEquals(false, preview.get("changed"));
        assertFalse(preview.containsKey("undoToken"));
        assertEquals(refs.get(1), preview.get("activeLayerRefAfter"));
        refused("INVALID_CONFIRMATION", () -> studio.deleteLayer(scene, layer, 0, true, List.of()));
        refused("INVALID_CONFIRMATION", () -> studio.deleteLayer(scene, layer, 0, false, null));
        previewLayer(refs.get(0));
        refused("PREVIEW_REQUIRED", () -> studio.deleteLayer(scene, layer, 0, false, List.of()));
        previewLayer(layer);
        var other = new StudioAutomation(documents, ctx -> true, () -> null, () -> false, null);
        var foreign = other.scene(page);
        refused("INVALID_REFERENCE", () -> other.deleteLayer(scene, layer, 0, false, List.of()));
        refused("PREVIEW_REQUIRED", () -> other.deleteLayer(foreign.sceneRef(), foreign.activeLayer().layerRef(),
                0, false, List.of()));
        var deleted = studio.deleteLayer(scene, layer, 0, false, List.of());
        assertEquals(false, deleted.get("exists"));
        assertEquals(refs.get(1), studio.scene(page).activeLayer().layerRef());
        refused("STALE_REVISION", () -> studio.deleteLayer(scene, layer, 0, false, List.of()));
        refused("INVALID_REFERENCE", () -> previewLayer(layer));
        var undone = (StudioAutomation.LayerUndone) studio.undo(scene, 1, (String) deleted.get("undoToken"));
        assertTrue(undone.exists());
        assertNotEquals(layer, undone.layerRef());
        assertEquals(undone.layerRef(), order().get(2));
        refused("PREVIEW_REQUIRED", () -> studio.deleteLayer(scene, undone.layerRef(), 2, false, List.of()));
    }

    @Test
    public void previewIsColdAndDetectsUnpublishedChangesWithoutRevision() {
        var ref = setupLayers().getFirst();
        int a = item(0);
        var ids = context.historyManager().historyIds();
        assertEquals(-1L, ids.historyIdOfEntity(a));
        var first = affected(previewLayer(ref));
        assertEquals(-1L, ids.historyIdOfEntity(a));
        assertEquals(1, first.size());
        int b = item(0);
        refused("PREVIEW_REQUIRED", () -> studio.deleteLayer(scene, ref, 0, false, first));
        assertEquals(-1L, ids.historyIdOfEntity(b));
        var two = affected(previewLayer(ref));
        assertEquals(2, two.size());
        for (var wrong : List.of(first, List.of(two.get(0), two.get(0)), List.of(two.get(0), "alien"),
                List.of(two.get(0), two.get(1), "extra"))) {
            previewLayer(ref);
            refused("IMPACT_MISMATCH", () -> studio.deleteLayer(scene, ref, 0, false, wrong));
        }
        previewLayer(ref);
        context.layerService().meta(0).description = "Out of band";
        refused("PREVIEW_REQUIRED", () -> studio.deleteLayer(scene, ref, 0, false, two));
        previewLayer(ref);
        context.selectionService().setActivelayerId(layer(3));
        refused("PREVIEW_REQUIRED", () -> studio.deleteLayer(scene, ref, 0, false, two));
        assertEquals(-1L, ids.historyIdOfEntity(a));
        previewLayer(ref);
        var deleted = studio.deleteLayer(scene, ref, 0, false, two.reversed());
        assertEquals(3, order().size());
        studio.undo(scene, 1, (String) deleted.get("undoToken"));
        assertEquals(2, affected(previewLayer(order().getFirst())).size());
    }

    @Test
    public void activeHiddenSpatialAndLastLayerFollowNativeFallbackAndVoluntaryActivation() {
        var refs = setupLayers();
        var target = refs.get(1);
        world.getMapper(LayerComponent.class).get(layer(1)).spatialEnabled = true;
        studio.setLayerProperties(scene, 0, target, new Patch("Trees", "Notes", false, null, true, .3f, .75f));
        assertEquals(refs.get(2), previewLayer(target).get("activeLayerRefAfter"));
        var deleted = studio.deleteLayer(scene, target, 1, false, List.of());
        assertEquals(refs.get(2), studio.scene(page).activeLayer().layerRef());
        studio.setActiveLayer(scene, 2, refs.get(3));
        var undo = (StudioAutomation.LayerUndone) studio.undo(scene, 2, (String) deleted.get("undoToken"));
        assertEquals(refs.get(3), studio.scene(page).activeLayer().layerRef());
        var row = rows(true).get(2);
        assertEquals(undo.layerRef(), row.get("layerRef"));
        assertEquals(true, row.get("spatialEnabled"));
        assertEquals("Trees", row.get("name"));
        assertEquals(false, row.get("visible"));
        var props = (Map<?, ?>) row.get("properties");
        assertEquals("Notes", props.get("description"));
        assertEquals(Map.of("enabled", true, "factorX", .3f, "factorY", .75f), props.get("parallax"));
        context.historyManager().redo();
        assertEquals(refs.get(3), studio.scene(page).activeLayer().layerRef());
        while (!order().isEmpty()) {
            String ref = order().getLast();
            previewLayer(ref);
            var result = studio.deleteLayer(scene, ref, revision(), false, List.of());
            if (order().isEmpty()) {
                assertEquals(false, result.get("hasActiveLayerAfter"));
                assertNull(studio.scene(page).activeLayer());
                studio.undo(scene, revision(), (String) result.get("undoToken"));
                assertNotNull(studio.scene(page).activeLayer());
                return;
            }
        }
        fail();
    }

    @Test
    public void exactImpactLimitBusyTiledAndForeignContextPreserveHistory() {
        var refs = setupLayers();
        String ref = refs.getFirst();
        for (int i = 0; i < 100; i++) {
            item(0);
        }
        world.process();
        var token = studio.setLayerProperties(scene, 0, refs.getLast(), Patch.lock(true));
        refused("LAYER_LOCKED", () -> previewLayer(refs.getLast()));
        refused("INVALID_REFERENCE", () -> previewLayer("HUD"));
        var list = affected(previewLayer(ref));
        assertEquals(100, list.size());
        idle = false;
        refused("BUSY", () -> studio.deleteLayer(scene, ref, 1, false, list));
        idle = true;
        int tile = item(1);
        world.getMapper(TiledLayerComponent.class).create(tile);
        world.process();
        context.selectionService().setTiledMapEditingTarget(tile, SelectionSource.TREE);
        refused("BUSY", () -> previewLayer(ref));
        context.selectionService().clearTiledMapEditingTarget();
        item(0);
        refused("IMPACT_LIMIT", () -> previewLayer(ref));
        studio.undo(scene, 1, (String) token.get("undoToken"));
        assertTrue(context.historyManager().canRedo());
        refused("IMPACT_LIMIT", () -> previewLayer(ref));
        assertTrue(context.historyManager().canRedo());
        previewLayer(refs.getLast());
        context.detached();
        context.attached();
        String old = scene;
        scene = studio.scene(page).sceneRef();
        refused("INVALID_REFERENCE", () -> studio.deleteLayer(old, refs.getLast(), 2, false, List.of()));
    }

    @Test
    public void completeTiledMapRestoresTileDataAndSpatialOverridesWithoutIndividualTileTargets() {
        var refs = setupLayers();
        var ids = context.identityRegistry();
        var layers = context.layerService();
        int map = TiledMapHierarchy.createMap(world, ids, "Map", 2, 0, TiledProjection.ISO, 48, 24, 17, 19);
        var initializer = new TiledMapInitializer(world, layers.getTiledAllocatorService())
                .configureNew(2, 17, 19, "scene1", TiledProjection.ISO, 48, 24, 16);
        var previous = ProjectConfig.getInstance();
        int tile;
        try {
            var project = new ProjectConfig();
            project.createSceneMeta("Scene");
            ProjectConfig.setInstance(project);
            tile = layers.insertTiledMap(initializer, -1);
        } finally {
            ProjectConfig.setInstance(previous);
        }
        TiledMapHierarchy.attachLayer(world, ids, map, tile, TiledMapLayerComponent.Kind.TILE, 0);
        var tiled = world.getMapper(TiledLayerComponent.class).get(tile);
        tiled.data.spatialEnabled = tiled.spatialEnabled = true;
        var paint = new TiledPaintService();
        paint.setActiveTileAssetId(404);
        paint.paintTile(tiled, 2, 1);
        tiled.setSparseSpatialOverride(0, 6f, 11f, 3);
        world.process();
        int key = ids.getStableId(tile);
        var target = refs.get(2);
        var list = affected(previewLayer(target));
        assertEquals(2, list.size());
        for (Object part : list) {
            refused("INVALID_REFERENCE", () -> previewLayer((String) part));
        }
        previewLayer(target);
        var result = studio.deleteLayer(scene, target, 0, false, list);
        world.process();
        assertEquals(-1, ids.findByStableId(key));
        studio.undo(scene, 1, (String) result.get("undoToken"));
        world.process();
        var restored = world.getMapper(TiledLayerComponent.class).get(ids.findByStableId(key));
        assertEquals(404, restored.data.getTile(2, 1));
        assertTrue(restored.spatialEnabled);
        assertEquals(11f, restored.sparseTileHeight(0), 0);
        assertEquals(2, layers.getEffectiveLayerIndex(ids.findByStableId(key)));
    }

    @Test
    public void observerFailureKeepsTheLayerPropertyAndItsInverseOnTheRightSide() {
        var key = setupLayers().get(1);
        var history = context.historyManager();
        history.markSaved();
        history.setListener((u, r, name, next, dirty) -> {
            throw new IllegalStateException("private observer");
        });
        var error = assertThrows(Failure.class, () -> studio.setLayerProperties(scene, 0, key, Patch.lock(true)));
        assertEquals("OUTCOME_UNKNOWN", error.getMessage());
        assertEquals(1, history.getCursor());
        assertTrue(context.layerProperties().read(context.layerProperties().target(layer(1))).locked());
        assertThrows(IllegalStateException.class, history::undo);
        assertFalse(history.isDirty());
        assertTrue(history.canRedo());
        assertFalse(context.layerProperties().read(context.layerProperties().target(layer(1))).locked());
        history.setListener(null);
        history.redo();
        assertEquals(3, revision());
        assertTrue(context.layerProperties().read(context.layerProperties().target(layer(1))).locked());
    }

    @Test
    public void interruptedRemovalAndRestorationPreserveActivationAndIdentity() {
        var key = setupLayers().get(1);
        var ids = context.identityRegistry();
        var history = context.historyManager();
        int stable = ids.getStableId(layer(1));
        long binding = history.historyIds().historyIdOfEntity(layer(1));
        previewLayer(key);
        history.setListener((u, r, name, next, dirty) -> {
            throw new IllegalStateException("private observer");
        });
        var error = assertThrows(Failure.class, () -> studio.deleteLayer(scene, key, 0, false, List.of()));
        assertEquals("OUTCOME_UNKNOWN", error.getMessage());
        assertEquals(-1, ids.findByStableId(stable));
        assertEquals(1, history.getCursor());
        var command = history.undoHead();
        world.process();
        assertThrows(IllegalStateException.class, history::undo);
        world.process();
        assertTrue(history.canRedo());
        assertEquals(0, history.getCursor());
        assertEquals(layer(1), ids.findByStableId(stable));
        assertEquals(layer(1), history.historyIds().entityOfHistoryId(binding));
        assertEquals(layer(1), context.selectionService().getActivelayerId());
        assertThrows(IllegalStateException.class, history::redo);
        world.process();
        assertSame(command, history.undoHead());
        assertEquals(-1, ids.findByStableId(stable));
        history.setListener(null);
        history.undo();
        world.process();
        assertEquals(4, revision());
        assertEquals(layer(1), ids.findByStableId(stable));
        assertFalse(history.isDirty());
    }

    @Test
    public void manualInterventionsGuardBothPreviewAndUndo() {
        var refs = setupLayers();
        var ref = refs.get(2);
        previewLayer(ref);
        var edit = context.layerProperties();
        edit.apply(edit.target(layer(0)), Patch.visibility(false));
        refused("STALE_REVISION", () -> studio.deleteLayer(scene, ref, 0, false, List.of()));
        previewLayer(ref);
        var change = studio.deleteLayer(scene, ref, 1, false, List.of());
        edit.apply(edit.target(layer(0)), Patch.visibility(true));
        refused("UNDO_CONFLICT", () -> studio.undo(scene, 3, (String) change.get("undoToken")));
        context.historyManager().undo();
        assertEquals(3, order().size());
        context.historyManager().undo();
        assertEquals(4, order().size());
    }

    private Map<String, Object> layersBatch(boolean dry, List<?> operations) {
        return studio.batch(scene, revision(), "Build layers", dry, operations);
    }

    private Map<String, Object> createLayer(String alias) {
        return Map.of("operation", "create_layer", "name", "Same", "resultRef", alias);
    }

    private Map<String, Object> layerEdit(String layer, String property, Object value) {
        return Map.of("operation", "set_layer_properties", "layerRef", layer, "properties", Map.of(property, value));
    }

    @Test
    public void sequentialLayerProjectionUsesOneNativeHistoryEntryEvenInAnEmptyScene() {
        var ops = List.of(createLayer("$a"), createLayer("$b"),
                layerEdit("$a", "parallax", Map.of("enabled", true, "factorX", .25)),
                layerEdit("$a", "parallax", Map.of("factorY", .75)),
                Map.of("operation", "reorder_layer", "layerRef", "$b", "below", "$a"),
                layerEdit("$b", "locked", true));
        var dry = layersBatch(true, ops);
        assertEquals(0, revision());
        assertTrue(order().isEmpty());
        assertFalse(dry.containsKey("undoToken"));
        assertFalse(dry.containsKey("layerAliases"));
        assertNull(studio.scene(page).activeLayer());
        var applied = layersBatch(false, ops);
        assertEquals(dry.get("cost"), applied.get("cost"));
        assertEquals(2, ((Map<?, ?>) dry.get("cost")).get("createdLayers"));
        assertEquals(0, ((Map<?, ?>) dry.get("cost")).get("copies"));
        var aliases = (Map<?, ?>) applied.get("layerAliases");
        assertEquals(List.of(aliases.get("$b"), aliases.get("$a")), order());
        assertEquals(aliases.get("$b"), studio.scene(page).activeLayer().layerRef());
        assertEquals(true, rows(true).getLast().get("locked"));
        var properties = (Map<?, ?>) rows(true).getFirst().get("properties");
        assertEquals(Map.of("enabled", true, "factorX", .25f, "factorY", .75f), properties.get("parallax"));
        assertEquals(1, context.historyManager().getCursor());
        assertEquals(new StudioAutomation.LayerUndone((String) aliases.get("$a"), false, 2),
                studio.undo(scene, 1, (String) applied.get("undoToken")));
        assertTrue(order().isEmpty());
        assertNull(studio.scene(page).activeLayer());
        context.historyManager().redo();
        world.process();
        assertEquals(2, order().size());
        assertFalse(order().contains(aliases.get("$a")));
        assertEquals(layer(0), context.selectionService().getActivelayerId());
        context.historyManager().undo();
        assertTrue(order().isEmpty());
    }

    @Test
    public void projectedLocksTypedAliasesAndNoopsPreserveUndoAndLayerInspection() {
        var refs = setupLayers();
        var key = refs.getFirst();
        var token = layersBatch(false, List.of(layerEdit(key, "locked", true)));
        var unlock = layerEdit(key, "locked", false);
        var edit = layerEdit(key, "description", "Forest");
        for (boolean dry : List.of(true, false)) {
            refused("LAYER_LOCKED", () -> layersBatch(dry, List.of(edit)));
            refused("DUPLICATE_ALIAS", () -> layersBatch(dry, List.of(createLayer("$a"), createLayer("$a"))));
            refused("ALIAS_TYPE", () -> layersBatch(dry, List.of(createLayer("$a"),
                    Map.of("operation", "duplicate_entity", "entityRef", "$a"))));
            refused("UNKNOWN_ALIAS", () -> layersBatch(dry, List.of(Map.of("operation", "create_layer",
                    "above", "$x", "resultRef", "$x", "name", "Test"))));
            refused("INVALID_ANCHOR", () -> layersBatch(dry, List.of(unlock,
                    Map.of("operation", "reorder_layer", "layerRef", key, "above", key))));
            refused("INVALID_OPERATION", () -> layersBatch(dry, List.of(Map.of("operation", "delete_layer",
                    "layerRef", key, "previewOnly", false, "expectedAffectedRefs", List.of()))));
        }
        var noop = List.of(Map.of("operation", "reorder_layer", "layerRef", refs.get(1), "above", key));
        assertEquals(false, layersBatch(false, noop).get("changed"));
        assertEquals(new StudioAutomation.LayerUndone(key, true, 2),
                studio.undo(scene, 1, (String) token.get("undoToken")));
        assertTrue(context.historyManager().canRedo());
        previewLayer(key);
        layersBatch(true, List.of(createLayer("$future")));
        layersBatch(false, noop);
        assertTrue(context.historyManager().canRedo());
        var deletion = studio.deleteLayer(scene, key, revision(), false, List.of());
        studio.undo(scene, revision(), (String) deletion.get("undoToken"));
        var other = refs.get(2);
        previewLayer(other);
        layersBatch(false, List.of(createLayer("$new")));
        refused("PREVIEW_REQUIRED", () -> studio.deleteLayer(scene, other, revision(), false, List.of()));
    }

    @Test
    public void activationAndUnexpectedContentProtectCreatedLayerOnUndo() {
        var refs = setupLayers();
        var prior = refs.get(1);
        var applied = layersBatch(false, List.of(Map.of("operation", "create_layer", "name", "New"),
                layerEdit(prior, "description", "Old active")));
        var created = (String) ((Map<?, ?>) ((List<?>) applied.get("operations")).getFirst()).get("layerRef");
        assertEquals(created, order().get(2));
        refused("INVALID_REFERENCE", () -> studio.setActiveLayer(scene, revision(), prior));
        studio.setActiveLayer(scene, revision(), refs.getLast());
        int added = item(2);
        refused("UNDO_CONFLICT", () -> studio.undo(scene, 1, (String) applied.get("undoToken")));
        assertTrue(world.getEntityManager().isActive(added));
        world.getMapper(EntityIndexComponent.class).get(added).layerIndex = 0;
        studio.undo(scene, 1, (String) applied.get("undoToken"));
        assertEquals(refs.getLast(), studio.scene(page).activeLayer().layerRef());
    }

    @Test
    public void nativeLayerCommandsAndProjectedCommandsHaveTheSameResult() {
        var refs = setupLayers();
        studio.createLayer(scene, 0, "A", null, refs.getFirst());
        var b = studio.createLayer(scene, 1, "B", null, null);
        String second = (String) b.get("layerRef");
        String first = order().getFirst();
        studio.setLayerProperties(scene, 2, first, new Patch(null, null, null, null, true, .5f, null));
        studio.setLayerProperties(scene, 3, first, new Patch(null, "Forest", null, null, null, null, .3f));
        studio.reorderLayer(scene, 4, second, refs.getLast(), null);
        studio.setLayerProperties(scene, 5, second, Patch.lock(true));
        var nativeOrder = rows(true).stream().map(row -> row.get("properties")).toList();
        for (int i = 0; i < 6; i++) {
            context.historyManager().undo();
            world.process();
        }
        var ops = List.of(Map.of("operation", "create_layer", "below", refs.getFirst(), "name", "A", "resultRef", "$a"),
                Map.of("operation", "create_layer", "name", "B", "resultRef", "$b"),
                layerEdit("$a", "parallax", Map.of("enabled", true, "factorX", .5)),
                Map.of("operation", "set_layer_properties", "layerRef", "$a",
                        "properties", Map.of("description", "Forest", "parallax", Map.of("factorY", .3))),
                Map.of("operation", "reorder_layer", "layerRef", "$b", "above", refs.getLast()),
                layerEdit("$b", "locked", true));
        layersBatch(false, ops);
        assertEquals(nativeOrder, rows(true).stream().map(row -> row.get("properties")).toList());
        assertEquals(layer(5), context.selectionService().getActivelayerId());
        assertEquals(1, context.historyManager().getCursor());
    }

    @Test
    public void projectedLayerLimitCountsExistingAndFutureLayers() {
        context.layerService().addLayerTop("Initial");
        var operation = Map.of("operation", "create_layer", "name", "Test");
        assertEquals(true, layersBatch(true, java.util.Collections.nCopies(127, operation)).get("changed"));
        refused("LAYER_LIMIT", () -> layersBatch(false, java.util.Collections.nCopies(128, operation)));
        assertEquals(1, order().size());
    }

    @Test
    public void expandedReadIsOptInPaginatedAndNeverReturnsTruncatedText() {
        setupLayers();
        context.layerService().meta(3).description = "X".repeat(2049);
        assertEquals(4, rows(false).size());
        refused("DATA_LIMIT", () -> rows(true));
        var second = studio.layers(new Read(scene, 0L), new Page(1, 1), true);
        assertEquals(2, second.get("nextOffset"));
        assertEquals(4, second.get("total"));
        assertEquals(0, revision());
    }
}
