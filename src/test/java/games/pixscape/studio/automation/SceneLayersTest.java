package games.pixscape.studio.automation;

import com.artemis.World;
import com.artemis.WorldConfigurationBuilder;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.automation.StudioAutomation.Page;
import games.pixscape.studio.automation.StudioAutomation.Read;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.SelectionService.SelectionSource;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.property.LayerPropertyService.Patch;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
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
