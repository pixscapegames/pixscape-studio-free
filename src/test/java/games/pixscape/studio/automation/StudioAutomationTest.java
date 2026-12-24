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
import java.util.LinkedHashMap;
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
    private SceneEditorContext context;
    private final StudioAutomation studio = new StudioAutomation(documents, ctx -> true,
            () -> { throw new AssertionError("Unexpected write"); }, () -> {
                context.historyManager().undo();
                return true;
            }, null);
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

    private TiledMapComponent tiledMap(int id) {
        var map = context.world().getMapper(TiledMapComponent.class).create(id);
        map.width = 17;
        map.height = 9;
        map.tileWidth = map.tileHeight = 32;
        context.world().getMapper(GameObjectComponent.class).create(id);
        map.projection = games.pixscape.runtime.tiled.TiledProjection.values()[0];
        return map;
    }

    @Test
    public void layersMapsAndCellsStayDistinct() {
        var service = context.layerService();
        int top = service.addLayerTop("Top");
        int layer = service.getLayerEntity(top);
        service.setLayerLocked(layer, true);
        service.setLayerVisible(layer, false);
        int id = item("map", EntityKind.TILED_MAP, top);
        var map = tiledMap(id);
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

    private String reference(String name) {
        context.world().process();
        return (String) first(studio.entities(new Read(edit.sceneRef(), null),
                new Filter(null, null, name), page), "entities").get("entityRef");
    }

    private Map<?, ?> descriptor(String ref, String key) {
        var result = studio.editableProperties(new Read(edit.sceneRef(), null), ref);
        return ((List<?>) result.get("properties")).stream().map(Map.class::cast)
                .filter(row -> key.equals(row.get("key"))).findFirst().orElseThrow();
    }

    private Map<String, Object> write(String ref, Map<?, ?> values) {
        return studio.setProperties(edit.sceneRef(), ref, context.historyManager().getMutationRevision(), values);
    }

    @Test
    public void lightRefusalsAndCanonicalReadBackPreserveTokenAndRedo() {
        int id = item("source", EntityKind.POINT_LIGHT, 0);
        var light = context.world().getMapper(games.pixscape.runtime.component.light.PointLightComponent.class).create(id);
        light.r = .1254321f;
        light.g = light.b = 1;
        light.radius = 32;
        String ref = reference("source");
        var history = context.historyManager();
        String key = "light.color";
        assertEquals("#RRGGBB", descriptor(ref, key).get("domain"));
        assertEquals("WORLD_PIVOT", descriptor(ref, "transform.x").get("unit"));
        var result = write(ref, Map.of(key, "#feab60"));
        assertEquals(Map.of(key, "#FEAB60"), result.get("after"));
        assertFalse(write(ref, Map.of(key, "#FEAB60")).containsKey("undoToken"));
        var invalid = assertThrows(Failure.class, () -> write(ref, Map.of("light.radius", 0)));
        assertEquals("INVALID_VALUE", invalid.getMessage());
        assertEquals(descriptor(ref, "light.radius").get("domain"), invalid.domain);
        assertThrows(Failure.class, () -> write(ref, Map.of(key, "#000000", "light.radius", 12)));
        assertThrows(Failure.class, () -> write(ref, Map.of("light.coneAngleDeg", 90)));
        assertEquals(32, light.radius, 0);
        assertEquals(1, history.getMutationRevision());
        studio.undo(edit.sceneRef(), 1, (String) result.get("undoToken"));
        assertEquals(.1254321f, light.r, 0);
        assertEquals(false, write(ref, Map.of(key, descriptor(ref, key).get("value"))).get("changed"));
        assertThrows(Failure.class, () -> write(ref, Map.of("light.shadowResolution", 513)));
        assertFalse(history.isDirty());
        assertTrue(history.canRedo());
        history.redo();
        assertEquals("#FEAB60", descriptor(ref, key).get("value"));
    }

    @Test
    public void coneMovesAtomicallyAndUsesActualAzimuth() {
        int id = item("beam", EntityKind.CONE_LIGHT, 0);
        var world = context.world();
        var cone = world.getMapper(games.pixscape.runtime.component.light.ConeLightComponent.class).create(id);
        cone.rotationDeg = -70;
        String ref = reference("beam");
        var move = write(ref, Map.of("transform.y", 9, "transform.x", -12));
        assertEquals(Map.of("transform.x", -12f, "transform.y", 9f), move.get("after"));
        assertEquals(1, context.historyManager().getCursor());
        studio.undo(edit.sceneRef(), 1, (String) move.get("undoToken"));
        assertEquals("AZIMUTH_DEGREES", descriptor(ref, "transform.rotation").get("unit"));
        var turn = write(ref, Map.of("transform.rotation", 30));
        assertEquals(Math.PI / 6, world.getMapper(TransformComponent.class).get(id).rotationRad, .000001);
        assertEquals(-70, cone.rotationDeg, 0);
        studio.undo(edit.sceneRef(), 3, (String) turn.get("undoToken"));
        assertFalse(context.historyManager().isDirty());
    }

    @Test
    public void discoveryDoesNotSelectAllocateOrGrantMoveRights() {
        int id = item("tree", EntityKind.SPRITE, 0);
        context.world().getMapper(DimensionsComponent.class).create(id).width = 56;
        String ref = reference("tree");
        var history = context.historyManager();
        long identity = history.historyIds().historyIdOfEntity(id);
        var sx = descriptor(ref, "transform.scaleX");
        assertEquals("number", sx.get("type"));
        assertEquals("RATIO", sx.get("unit"));
        assertEquals(sx.get("group"), descriptor(ref, "transform.scaleY").get("group"));
        assertEquals("READ_ONLY", descriptor(ref, "dimensions.width").get("reason"));
        assertEquals(identity, history.historyIds().historyIdOfEntity(id));
        assertEquals(0, context.selectionService().getSelectionSnapshot().size);
        assertEquals(0, history.getMutationRevision());
        studio.select(edit.sceneRef(), 0, List.of(ref));
        assertEquals("INVALID_REFERENCE", assertThrows(Failure.class, () -> studio.move(edit, ref)).getMessage());
    }

    @Test
    public void pairUsesOneSnapshotEvenIfAnotherObjectIsSelected() {
        int tree = item("tree", EntityKind.SPRITE, 0);
        int other = item("other", EntityKind.SPRITE, 0);
        String ref = reference("tree");
        String second = reference("other");
        var pose = context.world().getMapper(TransformComponent.class);
        var history = context.historyManager();
        studio.select(edit.sceneRef(), 0, List.of(second));
        var pair = Map.of("transform.scaleY", 1.5, "transform.scaleX", 1.25);
        var change = write(ref, pair);
        assertEquals(Map.of("transform.scaleX", 1f, "transform.scaleY", 1f), change.get("before"));
        assertEquals(Map.of("transform.scaleX", 1.25f, "transform.scaleY", 1.5f), change.get("after"));
        assertEquals(1, history.getCursor());
        assertEquals(1L, change.get("revision"));
        assertEquals(1f, pose.get(other).scaleX, 0);
        assertTrue(context.selectionService().isOnlySelected(other));
        assertFalse(write(ref, pair).containsKey("undoToken"));
        studio.select(edit.sceneRef(), 1, List.of());
        studio.undo(edit.sceneRef(), 1, (String) change.get("undoToken"));
        assertEquals(1f, pose.get(tree).scaleX, 0);
        assertEquals(1f, pose.get(tree).scaleY, 0);
        assertFalse(history.isDirty());
        history.redo();
        assertEquals(1.25f, pose.get(tree).scaleX, 0);
        assertEquals(1.5f, pose.get(tree).scaleY, 0);
        assertEquals(1, history.getCursor());
    }

    @Test
    public void positionAndOriginPairsKeepInspectorUnitsAndMissingAxes() {
        int id = item("tree", EntityKind.SPRITE, 0);
        context.world().getMapper(AssetRefComponent.class).create(id);
        String ref = reference("tree");
        write(ref, Map.of("transform.originX", 7, "transform.originY", 19));
        var change = write(ref, Map.of("transform.y", 8, "transform.x", 4));
        assertEquals(Map.of("transform.x", -7f, "transform.y", -19f), change.get("before"));
        var pose = context.world().getMapper(TransformComponent.class).get(id);
        assertEquals(11, pose.x, 0);
        assertEquals(27, pose.y, 0);
        write(ref, Map.of("transform.x", 5));
        assertEquals(12, pose.x, 0);
        assertEquals(27, pose.y, 0);
        assertEquals(3, context.historyManager().getCursor());
    }

    @Test
    public void invalidSecondAxisCannotConsumeRedoOrPublishPartialState() {
        int id = item("tree", EntityKind.SPRITE, 0);
        context.world().getMapper(DimensionsComponent.class).create(id);
        String ref = reference("tree");
        write(ref, Map.of("name", "changed"));
        var history = context.historyManager();
        history.undo();
        var pair = new LinkedHashMap<String, Object>();
        pair.put("transform.scaleX", 4);
        for (var entry : Map.of("transform.scaleY", "1.5", "transform.y", 4,
                "dimensions.width", 12, "unknown", 1, "visible", "true").entrySet()) {
            pair.put(entry.getKey(), entry.getValue());
            assertEquals(entry.getKey(), assertThrows(Failure.class, () -> write(ref, pair)).key);
            pair.remove(entry.getKey());
        }
        pair.put("transform.scaleY", 1e100);
        assertEquals("INVALID_VALUE", assertThrows(Failure.class, () -> write(ref, pair)).getMessage());
        assertEquals(false, write(ref, Map.of("transform.scaleX", 1)).get("changed"));
        assertEquals(1f, context.world().getMapper(TransformComponent.class).get(id).scaleX, 0);
        assertEquals(2, history.getMutationRevision());
        assertEquals(0, history.getCursor());
        history.redo();
        assertEquals("changed", descriptor(ref, "name").get("value"));
    }

    @Test
    public void rejectedPairAndNoOpKeepTokenButAnInspectorCommandInvalidatesIt() {
        int id = item("tree", EntityKind.SPRITE, 0);
        String ref = reference("tree");
        String token = (String) write(ref, Map.of("visible", false)).get("undoToken");
        assertThrows(Failure.class, () -> write(ref, Map.of("transform.x", 1, "transform.y", false)));
        assertEquals(false, write(ref, Map.of("visible", false)).get("changed"));
        studio.undo(edit.sceneRef(), 1, token);
        assertEquals(true, descriptor(ref, "visible").get("value"));
        write(ref, Map.of("visible", false));
        var again = write(ref, Map.of("visible", true));
        context.entityProperties().target(id).write(
                games.pixscape.studio.service.property.EntityPropertyService.NAME, "manual");
        assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () ->
                studio.undo(edit.sceneRef(), 5, (String) again.get("undoToken"))).getMessage());
        assertEquals("manual", descriptor(ref, "name").get("value"));
    }

    @Test
    public void selectionValidatesEveryEntryBeforeReplacingAndClearsExplicitly() {
        int a = item("oak", EntityKind.SPRITE, 0);
        int b = item("pine", EntityKind.SPRITE, 0);
        int index = context.layerService().addLayerTop("Locked");
        item("birch", EntityKind.SPRITE, index);
        String first = reference("oak");
        String second = reference("pine");
        String locked = reference("birch");
        context.layerService().setLayerLocked(context.layerService().getLayerEntity(index), true);
        String scene = edit.sceneRef();
        studio.select(scene, 0, List.of(first));
        for (var refs : List.of(List.of(second, locked), List.of(second, second), List.of(second, "stale"),
                java.util.Collections.nCopies(101, second))) {
            assertThrows(Failure.class, () -> studio.select(scene, 0, refs));
            assertTrue(context.selectionService().isOnlySelected(a));
        }
        var multiple = studio.select(scene, 0, List.of(second, first));
        assertEquals(second, multiple.get("primaryRef"));
        assertEquals(2, multiple.get("total"));
        assertEquals(b, context.selectionService().getFirstSelectedEntityId());
        var cleared = studio.select(scene, 0, List.of());
        assertEquals(0, cleared.get("total"));
        assertFalse(cleared.containsKey("primaryRef"));
        assertEquals(0, context.historyManager().getMutationRevision());
    }

    @Test
    public void inheritedLayerLockIsRecheckedForWritesAndUndo() {
        int root = item("parent", EntityKind.GAME_OBJECT, 0);
        var layers = context.layerService();
        int other = layers.addLayerTop("Other");
        int child = item("child", EntityKind.SPRITE, other);
        var world = context.world();
        world.getMapper(GameObjectComponent.class).create(root);
        world.getMapper(TransformComponent.class).get(root).x = 100;
        world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId =
                context.identityRegistry().getStableId(root);
        String ref = reference("child");
        assertEquals("LOCAL_PIVOT", descriptor(ref, "transform.x").get("unit"));
        var change = write(ref, Map.of("transform.x", 9));
        assertEquals(9f, world.getMapper(TransformComponent.class).get(child).x, 0);
        layers.setLayerLocked(layers.getLayerEntity(0), true);
        assertEquals("LAYER_LOCKED", descriptor(ref, "name").get("reason"));
        assertEquals("LAYER_LOCKED", assertThrows(Failure.class, () -> write(ref, Map.of("visible", false))).getMessage());
        String token = (String) change.get("undoToken");
        assertThrows(Failure.class, () -> studio.undo(edit.sceneRef(), 1, token));
        assertThrows(Failure.class, () -> studio.select(edit.sceneRef(), 1, List.of(ref)));
        layers.setLayerLocked(layers.getLayerEntity(0), false);
        assertTrue(studio.undo(edit.sceneRef(), 1, token).exists());
    }

    @Test
    public void staleRevisionRecycledHandleAndReattachmentCannotTargetAnotherObject() {
        int id = item("tree", EntityKind.SPRITE, 0);
        String ref = reference("tree");
        String scene = edit.sceneRef();
        assertThrows(Failure.class, () -> studio.setProperties(scene, ref, 1, Map.of("visible", false)));
        assertThrows(Failure.class, () -> studio.select(scene, 1, List.of(ref)));
        assertThrows(Failure.class, () -> studio.editableProperties(new Read(scene, 1L), ref));
        context.world().delete(id);
        context.world().process();
        assertEquals(id, item("new", EntityKind.SPRITE, 0));
        String next = reference("new");
        assertThrows(Failure.class, () -> write(ref, Map.of("visible", false)));
        assertThrows(Failure.class, () -> studio.select(scene, 0, List.of(ref)));
        context.detached();
        context.attached();
        assertThrows(Failure.class, () -> write(next, Map.of("visible", false)));
        assertThrows(Failure.class, () -> studio.select(scene, 0, List.of(next)));
        assertEquals(0, context.historyManager().getMutationRevision());
    }

    @Test
    public void specializedTargetsRetainInspectorRestrictions() {
        int group = item("parent", EntityKind.GAME_OBJECT, 0);
        int light = item("light", EntityKind.SPRITE, 0);
        context.world().getMapper(GameObjectComponent.class).create(group);
        context.world().getMapper(games.pixscape.runtime.component.light.PointLightComponent.class).create(light);
        String ref = reference("parent");
        assertEquals("POSITIVE_UNIFORM", descriptor(ref, "transform.scale").get("constraint"));
        assertThrows(Failure.class, () -> write(ref, Map.of("transform.scale", 0)));
        assertThrows(Failure.class, () -> write(ref, Map.of("transform.scaleX", 2)));
        write(ref, Map.of("transform.scale", 2));
        assertEquals(2f, context.world().getMapper(TransformComponent.class).get(group).scaleY, 0);
        String lightRef = reference("light");
        assertEquals(true, descriptor(lightRef, "visible").get("editable"));
        assertThrows(Failure.class, () -> write(lightRef, Map.of("light.softness", .5)));
        assertEquals(1, context.historyManager().getCursor());
    }

    @Test
    public void activeGestureAndOpenHistoryGroupProtectTheSelectionAndTarget() {
        int id = item("tree", EntityKind.SPRITE, 0);
        String ref = reference("tree");
        String scene = edit.sceneRef();
        studio.select(scene, 0, List.of(ref));
        var cells = context.spatialTileSelectionService();
        cells.beginDrag(id, 1, 2);
        assertEquals("BUSY", assertThrows(Failure.class, () -> studio.select(scene, 0, List.of())).getMessage());
        assertEquals("BUSY", assertThrows(Failure.class, () -> write(ref, Map.of("visible", false))).getMessage());
        cells.finishDrag();
        context.historyManager().beginGroup("manual");
        assertThrows(Failure.class, () -> studio.select(scene, 0, List.of()));
        assertThrows(Failure.class, () -> write(ref, Map.of("name", "lost")));
        context.historyManager().endGroup();
        assertTrue(context.selectionService().isOnlySelected(id));
        assertEquals(0, context.historyManager().getMutationRevision());
    }

    @Test
    public void remoteRotationAndTiledTranslationReuseTheService() {
        int id = item("tree", EntityKind.SPRITE, 0);
        int map = item("map", EntityKind.TILED_MAP, 0);
        var world = context.world();
        tiledMap(map);
        world.getMapper(RenderRepeatComponent.class).create(id).repeatX = true;
        String tree = reference("tree");
        String tiled = reference("map");
        var turn = write(tree, Map.of("transform.rotation", 90));
        assertEquals(Math.PI * 1.5, world.getMapper(TransformComponent.class).get(id).rotationRad, 0.0001);
        assertFalse(world.getMapper(RenderRepeatComponent.class).has(id));
        studio.undo(edit.sceneRef(), 1, (String) turn.get("undoToken"));
        assertTrue(world.getMapper(RenderRepeatComponent.class).get(id).repeatX);
        assertEquals("NOT_APPLICABLE", assertThrows(Failure.class, () ->
                write(tiled, Map.of("transform.rotation", 0))).getMessage());
        write(tiled, Map.of("transform.x", 32, "transform.y", 16));
        assertEquals(32, world.getMapper(TransformComponent.class).get(map).x, 0);
        assertEquals(16, world.getMapper(TransformComponent.class).get(map).y, 0);
    }

    @Test
    public void remoteKeysAreExplicitAndSeparateFromTheServiceCatalogue() {
        assertEquals(java.util.Set.of("name", "visible", "transform.x", "transform.y", "transform.rotation",
                        "transform.scale", "transform.scaleX", "transform.scaleY", "transform.originX",
                        "transform.originY", "dimensions.width", "dimensions.height", "light.color", "light.enabled",
                        "light.intensity", "light.radius", "light.falloff", "light.height", "light.shadowQuality",
                        "light.shadowResolution", "light.coneAngleDeg", "light.inclinationDeg", "light.softness"),
                SceneProperties.ALLOWED.stream().map(key -> key.id()).collect(java.util.stream.Collectors.toSet()));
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
