package games.pixscape.studio.automation;

import com.artemis.World;
import com.artemis.WorldConfigurationBuilder;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.studio.automation.StudioAutomation.Filter;
import games.pixscape.studio.automation.StudioAutomation.Read;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.service.SelectionService.SelectionSource;
import java.util.List;
import java.util.Map;
import games.pixscape.studio.automation.StudioAutomation.Edit;
import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.automation.StudioAutomation.Page;
import games.pixscape.studio.automation.StudioAutomation.Position;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

public class StudioAutomationTest {
    private final EditorDocumentManager documents = new EditorDocumentManager();
    private final Page page = new Page(0, 50);
    private final StudioAutomation studio = new StudioAutomation(documents, ctx -> true,
            () -> { throw new AssertionError("Unexpected write"); }, () -> false, null);
    private SceneEditorContext context;
    private Edit edit;

    @Before
    public void open() {
        context = new SceneEditorContext("scene", new StudioEditingModeService());
        context.initializeWorld(new World(new WorldConfigurationBuilder()
                        .with(new DirtyTrackerSystem(32), new GameObjectHierarchySystem(32)).build()),
                new TiledAllocatorService(),
                new SceneMeta("Scene", "scene.json"));
        context.layerService().addLayerTop("Layer");
        context.world().process();
        context.selectionService().setActivelayerId(context.layerService().getFirstLayerEntity());
        documents.openScene("scene", "Scene", context);
        context.attached();
        var scene = studio.scene(page);
        edit = new Edit(scene.sceneRef(), scene.activeLayer().layerRef(), scene.revision(), new Position(1, 2));
    }

    private int item(String name, EntityKind kind, int layer) {
        var world = context.world();
        int id = world.create();
        world.getMapper(EntityIndexComponent.class).create(id).layerIndex = layer;
        world.getMapper(EntityMetaComponent.class).create(id).kind = kind;
        world.getMapper(VisibilityComponent.class).create(id).visible = true;
        var transform = world.getMapper(TransformComponent.class).create(id);
        transform.scaleX = transform.scaleY = 1;
        context.identityRegistry().ensureStableId(id);
        context.identityRegistry().setName(id, name);
        return id;
    }

    private static Map<?, ?> first(Map<String, Object> output, String key) {
        return (Map<?, ?>) ((List<?>) output.get(key)).getFirst();
    }

    @Test
    public void filteredPagesSelectionAndHierarchyArePureAndDoNotGrantOwnership() {
        int a = item("same", EntityKind.SPRITE, 0);
        int b = item("same", EntityKind.SPRITE, 0);
        int root = item("parent", EntityKind.GAME_OBJECT, 0);
        int child = item("child", EntityKind.ANIMATION, 4);
        var world = context.world();
        world.getMapper(GameObjectComponent.class).create(root);
        world.getMapper(TransformComponent.class).get(root).x = 30;
        world.getMapper(TransformComponent.class).get(child).x = 5;
        world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId =
                context.identityRegistry().getStableId(root);
        var animation = world.getMapper(AnimationComponent.class).create(child);
        animation.fps = 12;
        animation.currentClip = "walk";
        int technical = world.create();
        world.getMapper(EntityIndexComponent.class).create(technical);
        world.process();
        var before = studio.scene(page);
        var read = new Read(edit.sceneRef(), before.revision());
        assertEquals(4, before.entityTotal());
        assertEquals(2, before.total());
        assertEquals(0, studio.selection(read, page).get("total"));
        var filter = new Filter(edit.layerRef(), "sprite", "AM");
        var one = studio.entities(read, filter, new Page(0, 1));
        var two = studio.entities(read, filter, new Page(1, 1));
        assertEquals(2, one.get("total"));
        assertEquals(1, one.get("nextOffset"));
        assertFalse(two.containsKey("nextOffset"));
        String ref = (String) first(one, "entities").get("entityRef");
        assertNotEquals(ref, first(two, "entities").get("entityRef"));
        assertEquals(one, studio.entities(read, filter, new Page(0, 1)));
        assertEquals("INVALID_REFERENCE", assertThrows(Failure.class, () -> studio.move(edit, ref)).getMessage());
        var children = studio.entities(read, new Filter(edit.layerRef(), null, "child"), page);
        var detail = (Map<?, ?>) studio.entity(read, (String) first(children, "entities").get("entityRef")).get("entity");
        assertEquals(new Position(35, 0), detail.get("worldPosition"));
        assertEquals(new Position(5, 0), detail.get("localPosition"));
        assertEquals("walk", detail.get("clip"));
        assertEquals(12f, detail.get("fps"));
        var parent = (Map<?, ?>) studio.entity(read, (String) detail.get("parentRef")).get("entity");
        assertEquals("parent", parent.get("name"));
        var selection = context.selectionService();
        selection.selectOnly(a, SelectionSource.TREE);
        assertEquals(ref, studio.selection(read, page).get("primaryRef"));
        selection.selectAdd(b, SelectionSource.TREE);
        var multiple = studio.selection(read, new Page(1, 1));
        assertEquals(2, multiple.get("total"));
        assertEquals(ref, multiple.get("primaryRef"));
        assertEquals(2, selection.getSelectionSnapshot().size);
        assertEquals(a, selection.getFirstSelectedEntityId());
        assertTrue(context.identityRegistry().getStableId(technical) <= 0);
        assertEquals(before, studio.scene(page));
    }

    @Test
    public void layersMapsAndCellsStayDistinct() {
        var service = context.layerService();
        int top = service.addLayerTop("Top");
        int layer = service.getLayerEntity(top);
        service.setLayerLocked(layer, true);
        service.setLayerVisible(layer, false);
        int id = item("map", EntityKind.TILED_MAP, top);
        var map = context.world().getMapper(TiledMapComponent.class).create(id);
        map.width = 17;
        map.height = 9;
        map.tileWidth = map.tileHeight = 32;
        context.world().getMapper(GameObjectComponent.class).create(id);
        map.projection = games.pixscape.runtime.tiled.TiledProjection.values()[0];
        context.world().process();
        var cells = context.spatialTileSelectionService();
        cells.beginDrag(id, 1, 2);
        cells.updateDrag(3, 4);
        cells.finishDrag();
        var read = new Read(edit.sceneRef(), null);
        var layers = studio.layers(read, new Page(0, 1));
        assertEquals(2, layers.get("total"));
        var row = first(layers, "layers");
        assertEquals("Top", row.get("name"));
        assertEquals(true, row.get("locked"));
        assertEquals(false, row.get("visible"));
        assertEquals(1, row.get("tiledMapCount"));
        var filter = new Filter((String) row.get("layerRef"), "TILED_MAP", null);
        var summary = first(studio.entities(read, filter, page), "entities");
        assertEquals(false, summary.get("editorVisible"));
        assertEquals(true, summary.get("visible"));
        String ref = (String) summary.get("entityRef");
        var detail = (Map<?, ?>) studio.entity(read, ref).get("entity");
        assertEquals(17, detail.get("widthCells"));
        assertEquals(9, detail.get("heightCells"));
        assertEquals(map.projection.name(), detail.get("projection"));
        var selected = studio.selection(read, page);
        assertEquals(0, selected.get("total"));
        assertEquals(ref, selected.get("cellMapRef"));
        assertEquals(9, ((Map<?, ?>) selected.get("cells")).get("count"));
        assertEquals(9, cells.getCellCount());
    }

    @Test
    public void deletedAndRecycledIdsAndReplacedDocumentsRejectReads() {
        int id = item("original", EntityKind.SPRITE, 0);
        context.world().process();
        var read = new Read(edit.sceneRef(), null);
        String ref = studio.scene(page).sprites().getFirst().entityRef();
        context.world().delete(id);
        context.world().process();
        assertThrows(Failure.class, () -> studio.entity(read, ref));
        assertEquals(id, item("original", EntityKind.SPRITE, 0));
        context.world().process();
        assertThrows(Failure.class, () -> studio.entity(read, ref));
        assertEquals("STALE_REVISION", assertThrows(Failure.class, () ->
                studio.selection(new Read(read.sceneRef(), 99L), page)).getMessage());
        context.detached();
        context.attached();
        assertThrows(Failure.class, () -> studio.layers(read, page));
        var next = studio.scene(page);
        assertThrows(Failure.class, () -> studio.entity(new Read(next.sceneRef(), null), ref));
        documents.closeNow(documents.activeKey());
        open();
        assertThrows(Failure.class, () -> studio.entities(read, new Filter(null, null, null), page));
    }

    @After
    public void close() {
        context.dispose();
    }

    private void refused(String code, Edit request) {
        var history = context.historyManager();
        int cursor = history.getCursor();
        long revision = history.getMutationRevision();
        assertEquals(code, assertThrows(Failure.class, () -> studio.move(request, "unknown")).getMessage());
        assertEquals(cursor, history.getCursor());
        assertEquals(revision, history.getMutationRevision());
        assertFalse(history.isDirty());
    }

    @Test
    public void hudDoesNotActivateAnExistingScene() {
        var hud = documents.openHudScreen("hud", "HUD");
        refused("NO_ACTIVE_SCENE", edit);
        assertSame(hud, documents.activeDocument());
    }

    @Test
    public void reopeningSameNameInvalidatesHandles() {
        var previous = edit;
        documents.closeNow(documents.activeKey());
        open();
        assertNotEquals(previous.sceneRef(), edit.sceneRef());
        refused("INVALID_REFERENCE", previous);
    }

    @Test
    public void replacementAndReattachmentRevokeSceneHandles() {
        context.detached();
        context.attached();
        var second = studio.scene(page);
        assertNotEquals(edit.sceneRef(), second.sceneRef());
        context.resetForSceneReplacement(0);
        context.bindSceneIdentity("scene");
        assertNotEquals(second.sceneRef(), studio.scene(page).sceneRef());
    }

    @Test
    public void changingLayerAndBackRevokesOldReference() {
        int initial = context.selectionService().getActivelayerId();
        int index = context.layerService().addLayerTop("Other");
        context.selectionService().setActivelayerId(context.layerService().getLayerEntity(index));
        context.selectionService().setActivelayerId(initial);
        assertNotEquals(edit.layerRef(), studio.scene(page).activeLayer().layerRef());
        refused("INVALID_REFERENCE", edit);
    }

    @Test
    public void lockAndSpatialLayerAreCheckedAtExecution() {
        int id = context.selectionService().getActivelayerId();
        context.layerService().setLayerLocked(id, true);
        assertTrue(studio.scene(page).activeLayer().locked());
        refused("LAYER_LOCKED", edit);
        context.layerService().setLayerLocked(id, false);
        context.world().getMapper(LayerComponent.class).get(id).spatialEnabled = true;
        refused("INCOMPATIBLE_LAYER", edit);
    }

    @Test
    public void staleRevisionUnknownEntityAndOpenGroupAreAtomic() {
        refused("STALE_REVISION", new Edit(edit.sceneRef(), edit.layerRef(), 99, edit.position()));
        refused("INVALID_REFERENCE", edit);
        context.historyManager().beginGroup("manual");
        refused("BUSY", edit);
        context.historyManager().endGroup();
    }

    @Test
    public void invalidCoordinatesAndPagesFailBeforeDispatch() {
        assertThrows(Failure.class, () -> new Position(Float.NaN, 0));
        assertThrows(Failure.class, () -> new Position(0, Float.POSITIVE_INFINITY));
        assertThrows(Failure.class, () -> new Page(-1, 1));
        assertThrows(Failure.class, () -> new Page(0, 101));
    }
}
