package games.pixscape.studio.automation;

import games.pixscape.studio.service.physics.ScenePhysicsFixture;
import games.pixscape.studio.service.property.SpatialActorProperties;
import games.pixscape.runtime.spatial.ActorSpatialRectangleData;
import games.pixscape.runtime.spatial.ActorSpatialRectangles;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import com.artemis.World;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsDistanceJointComponent;
import games.pixscape.runtime.component.physics.PhysicsFrictionJointComponent;
import games.pixscape.runtime.component.physics.PhysicsGearJointComponent;
import games.pixscape.runtime.component.physics.PhysicsMotorJointComponent;
import games.pixscape.runtime.component.physics.PhysicsPrismaticJointComponent;
import games.pixscape.runtime.component.physics.PhysicsPulleyJointComponent;
import games.pixscape.runtime.component.physics.PhysicsRevoluteJointComponent;
import games.pixscape.runtime.component.physics.PhysicsWeldJointComponent;
import games.pixscape.runtime.component.physics.PhysicsWheelJointComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.physics.PhysicsGeometryData;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.runtime.physics.PhysicsShapeIdAllocator;
import games.pixscape.runtime.spatial.SpatialBlockData;
import games.pixscape.runtime.tiled.TiledMapHierarchy;
import games.pixscape.runtime.tiled.TiledProjection;
import com.artemis.WorldConfigurationBuilder;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.animation.AnimationGeometry;
import games.pixscape.runtime.animation.AnimationReference;
import games.pixscape.runtime.render.BlendMode;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AnimationClipMeta;
import games.pixscape.studio.asset.AssetMeta;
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
import games.pixscape.studio.service.CanvasView;
import org.junit.Test;

import static org.junit.Assert.*;

public class StudioAutomationTest {
    @Test
    public void instanceDestinationIsExplicitAndExclusive() {
        assertThrows(StudioAutomation.Failure.class, () -> new StudioAutomation.Destination(null, null, 1, 2));
        assertThrows(StudioAutomation.Failure.class, () -> new StudioAutomation.Destination("L", "P", 1, 2));
        assertNull(new StudioAutomation.Destination("L", null, 1, 2).parent());
        assertNull(new StudioAutomation.Destination(null, "P", 1, 2).layer());
    }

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
                        .with(new DirtyTrackerSystem(32), new GameObjectHierarchySystem(32),
                                new games.pixscape.runtime.system.GameObjectCompositionSystem(
                                        new games.pixscape.runtime.render.DynamicEntityRenderState(32))).build()),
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

    private final com.badlogic.gdx.math.Rectangle center = new com.badlogic.gdx.math.Rectangle(20, 10, 620, 480);
    private final com.badlogic.gdx.graphics.OrthographicCamera camera = new com.badlogic.gdx.graphics.OrthographicCamera();
    private boolean ready = true;
    private boolean idle = true;
    private boolean normal = true;
    private boolean panning;
    private int moves;

    private CanvasView canvas(RuntimeException... failures) {
        com.badlogic.gdx.utils.GdxNativesLoader.load();
        camera.viewportWidth = 800;
        camera.viewportHeight = 600;
        camera.update();
        var viewport = new com.badlogic.gdx.utils.viewport.ScreenViewport(camera);
        viewport.setScreenBounds(20, 10, 800, 600);
        return new CanvasView(viewport, () -> center, pose -> {
            moves++;
            camera.position.set(pose.x(), pose.y(), 0);
            camera.zoom = pose.zoom();
            camera.update();
            if (moves <= failures.length) {
                throw failures[moves - 1];
            }
        });
    }

    private StudioAutomation client(CanvasView view) {
        return new StudioAutomation(documents, ctx -> ready, () -> null, () -> false, null,
                () -> normal, () -> true, () -> idle, view, () -> panning);
    }

    @Test
    public void viewIdentityIsSharedAcrossSessionsAndIndependentOfSceneUndo() {
        var view = canvas();
        var first = client(view);
        var second = client(view);
        var original = first.scene(page);
        var scene = original.sceneRef();
        var other = second.scene(page).sceneRef();
        var initial = first.viewport(scene);
        assertEquals(initial.viewId(), second.viewport(other).viewId());
        var noop = first.setViewport(scene, initial.viewId(), 0, 0, null);
        assertFalse(noop.changed());
        assertEquals(initial, noop.after());
        assertEquals(0, moves);
        var current = initial;
        for (int i = 0; i < 100; i++) {
            var change = first.setViewport(scene, current.viewId(), -128, -1.5, .5);
            assertTrue(change.changed());
            assertEquals(current, change.before());
            assertEquals(change.after().viewId(), second.viewport(other).viewId());
            current = first.setViewport(scene, change.after().viewId(), 0, 0, 1d).after();
            assertEquals(initial.canvas(), current.canvas());
        }
        assertEquals("STALE_VIEW", assertThrows(Failure.class,
                () -> second.setViewport(other, initial.viewId(), 1, 1, null)).getMessage());
        assertEquals(200, moves);
        assertEquals(original, first.scene(page));
        assertEquals(0, context.historyManager().getCursor());
    }

    @Test
    public void invalidTargetsAndLateGestureOrLayoutChangesCannotReachCamera() {
        var view = canvas();
        var client = client(view);
        var scene = client.scene(page).sceneRef();
        String id = client.viewport(scene).viewId();
        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.MAX_VALUE,
                Double.MIN_VALUE, -Float.MAX_VALUE, 1e15}) {
            assertEquals("INVALID_COORDINATES", assertThrows(Failure.class,
                    () -> client.setViewport(scene, id, 23, invalid, .5)).getMessage());
        }
        for (double invalid : new double[]{.09999999999, 20.00000001, 0, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertEquals("INVALID_ZOOM", assertThrows(Failure.class,
                    () -> client.setViewport(scene, id, 0, 0, invalid)).getMessage());
        }
        for (int i = 0; i < 4; i++) {
            ready = i != 0;
            normal = i != 1;
            idle = i != 2;
            panning = i == 3;
            assertEquals("BUSY", assertThrows(Failure.class,
                    () -> client.setViewport(scene, id, 1, 2, null)).getMessage());
        }
        panning = false;
        assertEquals(id, client.viewport(scene).viewId());
        center.width--;
        assertEquals("STALE_VIEW", assertThrows(Failure.class,
                () -> client.setViewport(scene, id, 1, 2, null)).getMessage());
        assertEquals(0, moves);
        var next = client.setViewport(scene, client.viewport(scene).viewId(), -128, -1, .1);
        assertEquals(.1f, next.after().zoom(), 0);
        assertEquals(20, client.setViewport(scene, next.after().viewId(), 1, 2, 20d).after().zoom(), 0);
    }

    @Test
    public void failedCameraRefreshRestoresThePoseAndRequiresReinspection() {
        var refresh = new IllegalStateException("Refresh failed");
        var client = client(canvas(refresh));
        var scene = client.scene(page).sceneRef();
        var original = client.viewport(scene);
        var failure = assertThrows(Failure.class,
                () -> client.setViewport(scene, original.viewId(), 17, -19, 2d));
        assertEquals("OUTCOME_UNKNOWN", failure.getMessage());
        assertSame(refresh, failure.getCause());
        assertEquals(original.x(), camera.position.x, 0);
        assertEquals(original.y(), camera.position.y, 0);
        assertEquals(original.zoom(), camera.zoom, 0);
        assertEquals(2, moves);
        assertEquals(original.canvas(), client.viewport(scene).canvas());
        assertNotEquals(original.viewId(), client.viewport(scene).viewId());
    }

    @Test
    public void failedCameraRestorationRetainsBothCausesAndInvalidatesTheView() {
        var refresh = new IllegalStateException("Refresh failed");
        var restore = new IllegalStateException("Restore failed");
        var client = client(canvas(refresh, restore));
        var scene = client.scene(page).sceneRef();
        var original = client.viewport(scene);
        var failure = assertThrows(Failure.class,
                () -> client.setViewport(scene, original.viewId(), 17, -19, 2d));
        assertEquals("OUTCOME_UNKNOWN", failure.getMessage());
        assertSame(restore, failure.getCause());
        assertArrayEquals(new Throwable[]{refresh}, restore.getSuppressed());
        assertEquals(2, moves);
        assertNotEquals(original.viewId(), client.viewport(scene).viewId());
    }

    @Test
    public void gameObjectReadsKeepOpaqueReferencesAcrossPagesAndRejectRecycledTargets() throws Exception {
        var config = games.pixscape.studio.configuration.ProjectConfig.getInstance();
        String previous = config.projectDirectoryPath;
        try {
            config.projectDirectoryPath = java.nio.file.Path.of(".").toAbsolutePath().normalize().toString();
            int root = item("Mage", EntityKind.ANIMATION, 0);
            var world = context.world();
            world.getMapper(GameObjectComponent.class).create(root);
            world.getMapper(AnimationComponent.class).create(root);
            var ids = context.identityRegistry();
            int leaf = -1;
            for (int i = 0; i < 101; i++) {
                leaf = item("Twin", EntityKind.SPRITE, 0);
                world.getMapper(GameObjectMemberComponent.class).create(leaf).parentStableId = ids.getStableId(root);
                world.getMapper(EntityIndexComponent.class).get(leaf).zIndex = 27;
            }
            world.process();
            context.recordProcessedFrame();
            var scene = studio.scene(page);
            var read = new Read(scene.sceneRef(), scene.revision());
            int next = context.sceneMeta().nextEntityStableId;
            var roots = gameObjects(read, null, page);
            assertEquals(1, roots.get("total"));
            var mage = first(roots, "rows");
            assertEquals("ANIMATION", mage.get("visual"));
            String ref = (String) mage.get("entityRef");
            var first = gameObjects(read, ref, new Page(0, 100));
            assertEquals(102, first.get("total"));
            assertEquals(100, first.get("nextOffset"));
            var second = gameObjects(read, ref, new Page(100, 100));
            assertEquals(2, ((List<?>) second.get("rows")).size());
            assertThrows(Failure.class, () -> gameObjects(read, ref, new Page(100, 100)));
            assertThrows(Failure.class, () -> new Page(0, 101));
            assertEquals(next, context.sceneMeta().nextEntityStableId);
            assertEquals(scene, studio.scene(page));
            var top = (Map<?, ?>) ((List<?>) first.get("rows")).get(1);
            String leafRef = (String) top.get("entityRef");
            assertEquals(ref, first(gameObjects(read, leafRef, page), "rows").get("rootRef"));
            world.delete(leaf);
            world.process();
            assertEquals(leaf, item("Twin", EntityKind.SPRITE, 0));
            world.process();
            context.recordProcessedFrame();
            assertThrows(Failure.class, () -> gameObjects(read, leafRef, page));
        } finally {
            config.projectDirectoryPath = previous;
        }
    }

    private Map<String, Object> gameObjects(Read read, String ref, Page requested) throws Exception {
        var request = studio.beginGameObjectRead(read, "hierarchy", ref, null, requested);
        return studio.finishGameObjectRead(request, request.load(), Map.of(), Map.of());
    }

    @Test
    public void gameObjectInspectionChecksDeepAncestryAndRejectsChangedRelations() throws Exception {
        var config = games.pixscape.studio.configuration.ProjectConfig.getInstance();
        String previous = config.projectDirectoryPath;
        try {
            config.projectDirectoryPath = java.nio.file.Path.of(".").toAbsolutePath().normalize().toString();
            var world = context.world();
            int parent = -1;
            for (int i = 0; i < 100; i++) {
                int id = item("Group", EntityKind.GAME_OBJECT, 0);
                world.getMapper(GameObjectComponent.class).create(id);
                if (parent >= 0) {
                    world.getMapper(GameObjectMemberComponent.class).create(id).parentStableId =
                            context.identityRegistry().getStableId(parent);
                }
                parent = id;
            }
            world.process();
            context.recordProcessedFrame();
            var read = new Read(edit.sceneRef(), null);
            String ref = (String) first(gameObjects(read, null, page), "rows").get("entityRef");
            var nodes = (List<?>) gameObjects(read, ref, new Page(0, 100)).get("rows");
            assertEquals(99, ((Map<?, ?>) nodes.getLast()).get("depth"));
            var pending = studio.beginGameObjectRead(read, "hierarchy", ref, null, page);
            world.getMapper(GameObjectMemberComponent.class).get(parent).parentStableId = Integer.MAX_VALUE;
            assertEquals("BUSY", assertThrows(Failure.class, () ->
                    studio.finishGameObjectRead(pending, pending.load(), Map.of(), Map.of())).getMessage());
        } finally {
            config.projectDirectoryPath = previous;
        }
    }

    @Test
    public void pendingCatalogCannotCrossProjectSessionOrScene() {
        var config = games.pixscape.studio.configuration.ProjectConfig.getInstance();
        String previous = config.projectDirectoryPath;
        try {
            config.projectDirectoryPath = "first";
            var read = new Read(edit.sceneRef(), null);
            var request = studio.beginGameObjectRead(read, "catalog", null, null, page);
            var empty = new GameObjectReads.FilesRead(List.of(), null, Map.of());
            assertThrows(Failure.class, () -> studio.beginGameObjectRead(read, "asset", null, null, page));
            assertThrows(Failure.class, () -> studio.beginGameObjectRead(read, "catalog", "foreign", null, page));
            assertThrows(Failure.class, () -> studio.beginGameObjectRead(read, "hierarchy", null, "foreign", page));
            config.projectDirectoryPath = "second";
            assertThrows(Failure.class, () -> studio.finishGameObjectRead(request, empty, Map.of(), Map.of()));
            config.projectDirectoryPath = "first";
            var other = new StudioAutomation(documents, ctx -> true, () -> null, () -> false, null);
            assertThrows(Failure.class, () -> other.finishGameObjectRead(request, empty, Map.of(), Map.of()));
            context.detached();
            context.attached();
            assertThrows(Failure.class, () -> studio.finishGameObjectRead(request, empty, Map.of(), Map.of()));
            documents.closeNow(documents.activeKey());
            assertEquals("NO_ACTIVE_SCENE", assertThrows(Failure.class, () ->
                    studio.finishGameObjectRead(request, empty, Map.of(), Map.of())).getMessage());
        } finally {
            config.projectDirectoryPath = previous;
        }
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
        var childRow = first(children, "entities");
        var detail = (Map<?, ?>) studio.entity(read, (String) childRow.get("entityRef")).get("entity");
        assertThrows(UnsupportedOperationException.class, childRow::clear);
        assertThrows(UnsupportedOperationException.class, detail::clear);
        assertFalse(childRow.containsKey("clip"));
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

    private Map<?, ?> spatial(String ref) {
        return (Map<?, ?>) studio.editableProperties(new Read(edit.sceneRef(), null), ref).get("spatial");
    }

    private Map<String, Object> spatialEdit(String ref, Map<?, ?> source, Map<?, ?> values) {
        return studio.setProperties(edit.sceneRef(), ref, context.historyManager().getMutationRevision(),
                values, (String) source.get("binding"));
    }

    private Map<String, Object> previewActor(String ref, String action) {
        return studio.configureSpatialActor(edit.sceneRef(), ref, context.historyManager().getMutationRevision(),
                action, true, null, null);
    }

    private Map<String, Object> confirmActor(Map<String, Object> preview) {
        return studio.configureSpatialActor(edit.sceneRef(), (String) preview.get("entityRef"),
                (long) preview.get("revision"), (String) preview.get("action"), false,
                (String) preview.get("previewRef"), (List<?>) preview.get("affectedRefs"));
    }

    private void attachActor(int parent, int child) {
        var world = context.world();
        world.getMapper(GameObjectComponent.class).create(parent);
        world.getMapper(SpatialFootprintComponent.class).remove(child);
        world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId =
                context.identityRegistry().getStableId(parent);
    }

    @Test
    public void inheritedCircleAndPivotUseDifferentOriginsAndRestoreEditedOverride() {
        var world = context.world();
        int mage = spatialActor("Mage");
        int staff = spatialActor("Staff");
        attachActor(mage, staff);
        var poses = world.getMapper(TransformComponent.class);
        poses.get(mage).x = poses.get(mage).y = 100;
        poses.get(staff).x = 30;
        poses.get(staff).y = 10;
        var shapes = world.getMapper(SpatialFootprintComponent.class);
        var source = shapes.get(mage);
        source.localOffsetXPx = 10;
        source.localOffsetYPx = -5;
        source.altitude = 7;
        var rect = world.getMapper(SpatialRepresentationComponent.class).get(staff).rectangles.staticRectangle;
        rect.pivotX = 8;
        rect.pivotY = -6;
        var child = reference("Staff");
        var owner = reference("Mage");
        var history = context.historyManager();
        var binding = history.historyIds().historyIdOfEntity(staff);
        assertEquals("USE_MAKE_OWN", assertThrows(Failure.class, () -> previewActor(child, "enable")).getMessage());
        assertThrows(Failure.class, () -> previewActor(owner, "inherit"));
        assertThrows(Failure.class, () -> previewActor(owner, "make_own"));
        for (int i = 0; i < 100; i++) {
            previewActor(child, "make_own");
        }
        var preview = previewActor(child, "make_own");
        assertEquals(binding, history.historyIds().historyIdOfEntity(staff));
        assertEquals(0, history.getMutationRevision());
        assertFalse(shapes.has(staff));
        assertEquals(List.of(child), preview.get("affectedRefs"));
        assertEquals(List.of(owner), preview.get("dependencyRefs"));
        var effect = first(preview, "effects");
        assertEquals(Map.of("x", 8f, "y", -6f, "projectedX", 108f, "projectedY", 94f), effect.get("pivotBefore"));
        assertEquals(Map.of("x", 8f, "y", -6f, "projectedX", 138f, "projectedY", 104f), effect.get("pivotAfter"));
        var after = (Map<?, ?>) preview.get("after");
        assertEquals(110f, after.get("worldX"));
        assertEquals(95f, after.get("worldY"));
        assertEquals(-20f, after.get("offsetX"));
        assertEquals(-15f, after.get("offsetY"));
        confirmActor(preview);
        world.process();
        assertEquals(7, shapes.get(staff).altitude, 0);
        assertEquals(40, shapes.get(staff).radiusPx, 0);
        assertEquals(false, previewActor(child, "make_own").get("wouldChange"));
        spatialEdit(child, spatial(child), Map.of(SpatialActorProperties.RADIUS, 32));
        world.process();
        var inherit = previewActor(child, "inherit");
        assertEquals(true, first(inherit, "effects").get("discardOverride"));
        assertEquals(32f, ((Map<?, ?>) inherit.get("before")).get("radius"));
        var applied = confirmActor(inherit);
        world.process();
        assertFalse(shapes.has(staff));
        assertEquals(40, source.radiusPx, 0);
        studio.undo(edit.sceneRef(), 3, (String) applied.get("undoToken"));
        world.process();
        assertEquals(32, shapes.get(staff).radiusPx, 0);
        history.undo();
        world.process();
        history.undo();
        world.process();
        assertFalse(shapes.has(staff));
        assertFalse(previewActor(child, "inherit").containsKey("previewRef"));
        for (int i = 0; i < 100; i++) {
            history.redo();
            world.process();
            assertEquals(-20, shapes.get(staff).localOffsetXPx, 0);
            history.undo();
            world.process();
            assertFalse(shapes.has(staff));
            assertEquals(8, rect.pivotX, 0);
        }
    }

    @Test
    public void activationDefaultsAreNativeAndConfirmationIsBoundToTheWholeImpact() {
        var world = context.world();
        int id = spatialActor("Tree");
        var shapes = world.getMapper(SpatialFootprintComponent.class);
        shapes.remove(id);
        var transform = world.getMapper(TransformComponent.class).get(id);
        transform.originX = 80;
        transform.originY = 48;
        var ref = reference("Tree");
        var plan = previewActor(ref, "enable");
        var after = (Map<?, ?>) plan.get("after");
        assertEquals(40f, after.get("radius"));
        assertEquals(-8f, after.get("offsetY"));
        assertEquals(0f, after.get("offsetX"));
        var size = world.getMapper(DimensionsComponent.class).get(id);
        size.width = 164;
        assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class, () -> confirmActor(plan)).getMessage());
        size.width = 160;
        assertEquals("PREVIEW_REQUIRED", assertThrows(Failure.class, () -> confirmActor(plan)).getMessage());
        for (var refs : List.of(List.of(), List.of(ref, ref), List.of(ref, "another"))) {
            var next = previewActor(ref, "enable");
            assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class, () -> studio.configureSpatialActor(
                    edit.sceneRef(), ref, 0, "enable", false, (String) next.get("previewRef"), refs)).getMessage());
        }
        var latest = previewActor(ref, "enable");
        var result = confirmActor(latest);
        assertEquals(40, shapes.get(id).radiusPx, 0);
        world.process();
        assertFalse(previewActor(ref, "enable").containsKey("undoToken"));
        assertEquals("STALE_REVISION", assertThrows(Failure.class, () -> confirmActor(latest)).getMessage());
        var token = (String) result.get("undoToken");
        shapes.get(id).radiusPx = 42;
        assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () -> studio.undo(edit.sceneRef(), 1, token)).getMessage());
        assertEquals(42, shapes.get(id).radiusPx, 0);
        shapes.get(id).radiusPx = 40;
        studio.undo(edit.sceneRef(), 1, token);
        world.process();
        assertFalse(shapes.has(id));
        world.getMapper(TextureRegionComponent.class).remove(id);
        world.getMapper(DimensionsComponent.class).remove(id);
        world.process();
        var fallback = previewActor(ref, "enable");
        assertEquals("component_default", fallback.get("source"));
        assertEquals(new SpatialFootprintComponent().radiusPx, ((Map<?, ?>) fallback.get("after")).get("radius"));
    }

    @Test
    public void transformedBranchKeepsWorldCircleAndRejectsAnUnpublishedReparent() {
        var world = context.world();
        int mage = spatialActor("Mage");
        int staff = spatialActor("Staff");
        int orb = spatialActor("Orb");
        int separate = spatialActor("Independent");
        attachActor(mage, staff);
        attachActor(staff, orb);
        world.getMapper(GameObjectMemberComponent.class).create(separate).parentStableId =
                context.identityRegistry().getStableId(staff);
        var poses = world.getMapper(TransformComponent.class);
        poses.get(mage).x = 100;
        poses.get(mage).y = 100;
        poses.get(mage).scaleX = 2;
        poses.get(orb).scaleX = -1;
        poses.get(mage).scaleY = 2;
        poses.get(staff).x = 30;
        poses.get(staff).y = 10;
        poses.get(staff).rotationRad = .73f;
        var shapes = world.getMapper(SpatialFootprintComponent.class);
        shapes.get(mage).altitude = 2;
        shapes.get(mage).localOffsetXPx = 10;
        var ref = reference("Staff");
        var plan = previewActor(ref, "make_own");
        assertEquals(2, ((List<?>) plan.get("affectedRefs")).size());
        var after = (Map<?, ?>) plan.get("after");
        assertEquals(110, (float) after.get("worldX"), .0001f);
        assertEquals(100, (float) after.get("worldY"), .0001f);
        shapes.get(mage).radiusPx++;
        assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class, () -> confirmActor(plan)).getMessage());
        var latest = previewActor(ref, "make_own");
        confirmActor(latest);
        world.process();
        assertEquals(41, shapes.get(staff).radiusPx, 0);
        assertEquals(2, shapes.get(staff).altitude, 0);
        assertEquals(40, shapes.get(separate).radiusPx, 0);
        assertEquals(staff, SpatialActorProperties.owner(world, orb));
        assertEquals(separate, SpatialActorProperties.owner(world, separate));
        var pending = previewActor(ref, "inherit");
        world.getMapper(GameObjectMemberComponent.class).get(orb).parentStableId = context.identityRegistry().getStableId(mage);
        assertEquals("BUSY", assertThrows(Failure.class, () -> confirmActor(pending)).getMessage());
        assertTrue(shapes.has(staff));
    }

    @Test
    public void hiddenGroundHomonymsAreSeparateAndIndependentVisualsRemainUntouched() {
        var world = context.world();
        int root = spatialActor("Root");
        var shapes = world.getMapper(SpatialFootprintComponent.class);
        shapes.remove(root);
        int hidden = spatialActor("Leaf");
        int other = spatialActor("Leaf");
        attachActor(root, hidden);
        attachActor(root, other);
        world.getMapper(VisibilityComponent.class).get(hidden).visible = false;
        int independent = spatialActor("Other");
        world.getMapper(GameObjectMemberComponent.class).create(independent).parentStableId =
                context.identityRegistry().getStableId(root);
        var visuals = world.getMapper(SpatialRepresentationComponent.class);
        visuals.remove(hidden);
        var untouched = visuals.get(independent).rectangles;
        var surfaces = world.getMapper(SurfaceLightingComponent.class);
        for (int id : new int[]{hidden, other}) {
            world.getMapper(RenderMaterialComponent.class).create(id);
            surfaces.create(id).surface = SurfaceLightingComponent.Surface.GROUND;
        }
        var ref = reference("Root");
        var first = previewActor(ref, "enable");
        assertEquals(3, ((List<?>) first.get("affectedRefs")).size());
        assertEquals(2, ((List<?>) first.get("effects")).stream()
                .filter(row -> Boolean.TRUE.equals(((Map<?, ?>) row).get("groundToSprite"))).count());
        surfaces.get(other).surface = SurfaceLightingComponent.Surface.SPRITE;
        assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class, () -> confirmActor(first)).getMessage());
        surfaces.get(other).surface = SurfaceLightingComponent.Surface.GROUND;
        var result = confirmActor(previewActor(ref, "enable"));
        world.process();
        assertTrue(visuals.has(hidden));
        assertSame(untouched, visuals.get(independent).rectangles);
        assertEquals(SurfaceLightingComponent.Surface.SPRITE, surfaces.get(other).surface);
        assertFalse(world.getMapper(games.pixscape.runtime.component.physics.PhysicsBodyComponent.class).has(root));
        studio.undo(edit.sceneRef(), 1, (String) result.get("undoToken"));
        world.process();
        assertFalse(visuals.has(hidden));
        assertSame(untouched, visuals.get(independent).rectangles);
        assertEquals(SurfaceLightingComponent.Surface.GROUND, surfaces.get(other).surface);
        assertEquals(SurfaceLightingComponent.Surface.GROUND, surfaces.get(hidden).surface);
    }

    @Test
    public void spatialApprovalsCannotCrossSessionAttachmentOrInteractionBoundaries() {
        var world = context.world();
        int id = spatialActor("Tree");
        world.getMapper(SpatialFootprintComponent.class).remove(id);
        var ref = reference("Tree");
        var first = previewActor(ref, "enable");
        var next = previewActor(ref, "enable");
        assertEquals("PREVIEW_REQUIRED", assertThrows(Failure.class, () -> confirmActor(first)).getMessage());
        assertEquals("PREVIEW_REQUIRED", assertThrows(Failure.class, () -> confirmActor(next)).getMessage());
        assertEquals("INVALID_CONFIRMATION", assertThrows(Failure.class, () -> studio.configureSpatialActor(
                edit.sceneRef(), ref, 0, "enable", true, "not-consent", List.of(ref))).getMessage());
        var other = client(canvas());
        var scene = other.scene(page).sceneRef();
        var key = (String) first(other.entities(new Read(scene, null), new Filter(null, null, "Tree"), page),
                "entities").get("entityRef");
        var preview = previewActor(ref, "enable");
        assertEquals("PREVIEW_REQUIRED", assertThrows(Failure.class, () -> other.configureSpatialActor(
                scene, key, 0, "enable", false, (String) preview.get("previewRef"), List.of(key))).getMessage());
        for (int i = 0; i < 3; i++) {
            var pending = other.configureSpatialActor(scene, key, 0, "enable", true, null, null);
            panning = i == 0;
            normal = i != 1;
            idle = i != 2;
            assertEquals("BUSY", assertThrows(Failure.class, () -> other.configureSpatialActor(
                    scene, key, 0, "enable", false, (String) pending.get("previewRef"), List.of(key))).getMessage());
            panning = false;
            normal = idle = true;
        }
        int layer = context.layerService().getFirstLayerEntity();
        context.layerService().setLayerLocked(layer, true);
        assertEquals("LAYER_LOCKED", assertThrows(Failure.class, () -> confirmActor(preview)).getMessage());
        context.layerService().setLayerLocked(layer, false);
        var stale = previewActor(ref, "enable");
        context.detached();
        context.attached();
        assertEquals("INVALID_REFERENCE", assertThrows(Failure.class, () -> confirmActor(stale)).getMessage());
        assertFalse(world.getMapper(SpatialFootprintComponent.class).has(id));
        assertEquals(0, context.historyManager().getMutationRevision());
    }

    @Test
    public void excessiveSpatialImpactNeverIssuesAPartialApproval() {
        int root = spatialActor("Root");
        context.world().getMapper(SpatialFootprintComponent.class).remove(root);
        for (int i = 0; i < 100; i++) {
            attachActor(root, spatialActor("Child " + i));
        }
        var ref = reference("Root");
        assertEquals("IMPACT_LIMIT", assertThrows(Failure.class, () -> previewActor(ref, "enable")).getMessage());
        assertFalse(context.historyManager().canUndo());
    }

    @Test
    public void disableRemovesOnlyTheApprovedSpatialRootAndRestoresNestedOwners() {
        var world = context.world();
        int neutral = spatialActor("Neutral");
        int mage = spatialActor("Mage");
        int staff = spatialActor("Staff");
        int ornament = spatialActor("Ornament");
        int oak = spatialActor("Oak");
        var shapes = world.getMapper(SpatialFootprintComponent.class);
        shapes.remove(neutral);
        attachActor(neutral, mage);
        attachActor(mage, staff);
        attachActor(staff, ornament);
        shapes.create(mage).radiusPx = 40;
        shapes.create(staff).radiusPx = 32;
        world.getMapper(VisibilityComponent.class).get(oak).visible = false;
        var mageRef = reference("Mage");
        var staffRef = reference("Staff");
        var tip = reference("Ornament");
        var top = reference("Neutral");
        var history = context.historyManager();
        var binding = history.historyIds().historyIdOfEntity(staff);
        var rejected = assertThrows(Failure.class, () -> previewActor(staffRef, "disable"));
        assertEquals(mageRef, rejected.key);
        assertEquals("inherit", rejected.domain);
        assertNull(assertThrows(Failure.class, () -> previewActor(tip, "disable")).domain);
        assertThrows(Failure.class, () -> previewActor(top, "disable"));
        var inherit = previewActor(staffRef, "inherit");
        assertEquals(1, inherit.get("removedFootprintCount"));
        assertEquals(2, inherit.get("affectedCount"));
        var proposal = previewActor(mageRef, "disable");
        assertEquals(List.of(mageRef, staffRef, tip), proposal.get("affectedRefs"));
        assertEquals(List.of(top), proposal.get("dependencyRefs"));
        assertEquals(2, proposal.get("removedFootprintCount"));
        var row = (Map<?, ?>) ((List<?>) proposal.get("effects")).getLast();
        assertFalse(row.containsKey("ownerAfter"));
        assertFalse(row.containsKey("removedFootprint"));
        assertEquals(staffRef, row.get("ownerBefore"));
        assertEquals(binding, history.historyIds().historyIdOfEntity(staff));
        shapes.get(staff).radiusPx = 33;
        assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class, () -> confirmActor(proposal)).getMessage());
        shapes.get(staff).radiusPx = 32;
        var ok = confirmActor(previewActor(mageRef, "disable"));
        world.process();
        assertEquals(Map.of("mode", "none"), ok.get("after"));
        assertFalse(shapes.has(mage));
        assertFalse(shapes.has(staff));
        assertTrue(shapes.has(oak));
        assertFalse(previewActor(mageRef, "disable").containsKey("previewRef"));
        assertTrue(context.layerService().admitsSpatialActor(mage));
        var dim = world.getMapper(DimensionsComponent.class).get(ornament);
        dim.width++;
        var token = (String) ok.get("undoToken");
        assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () -> studio.undo(edit.sceneRef(), 1, token)).getMessage());
        dim.width--;
        studio.undo(edit.sceneRef(), 1, token);
        world.process();
        for (int i = 0; i < 100; i++) {
            history.redo();
            world.process();
            assertEquals(-1, SpatialActorProperties.owner(world, ornament));
            history.undo();
            world.process();
            assertEquals(staff, SpatialActorProperties.owner(world, ornament));
            assertEquals(32, shapes.get(staff).radiusPx, 0);
            assertEquals(40, shapes.get(mage).radiusPx, 0);
        }
    }

    @Test
    public void unpublishedDescendantsBlockRemovalAndRetainedFootprintsStayInspectorOnly() {
        var world = context.world();
        int root = spatialActor("Root");
        var ref = reference("Root");
        var plan = previewActor(ref, "disable");
        int child = spatialActor("Pending");
        attachActor(root, child);
        assertEquals("BUSY", assertThrows(Failure.class, () -> confirmActor(plan)).getMessage());
        world.process();
        var next = previewActor(ref, "disable");
        games.pixscape.runtime.service.IdentityRegistry.unindexEntityImmediately(world, child);
        world.delete(child);
        assertEquals("BUSY", assertThrows(Failure.class, () -> confirmActor(next)).getMessage());
        world.process();
        world.getMapper(LayerComponent.class).get(context.layerService().getFirstLayerEntity()).spatialEnabled = false;
        assertEquals("RETAINED_FOOTPRINT_OUTSIDE_SPATIAL_LAYER",
                assertThrows(Failure.class, () -> previewActor(ref, "disable")).getMessage());
        assertTrue(games.pixscape.studio.history.commands.SpatialActorTransition
                .inspectorRemoval(world, context.layerService(), root).changed());
        assertEquals(0, context.historyManager().getMutationRevision());
    }

    private String bottomLayerRef() {
        var rows = (List<?>) studio.layers(new Read(edit.sceneRef(), null), page).get("layers");
        return (String) ((Map<?, ?>) rows.getLast()).get("layerRef");
    }

    private Map<String, Object> role(String layer, String action) {
        return studio.configureSpatialLayer(edit.sceneRef(), layer, context.historyManager().getMutationRevision(),
                action, true, null, null);
    }

    private Map<String, Object> applyRole(Map<String, Object> plan) {
        return studio.configureSpatialLayer(edit.sceneRef(), (String) plan.get("layerRef"), (long) plan.get("revision"),
                (String) plan.get("action"), false, (String) plan.get("previewRef"), (List<?>) plan.get("affectedRefs"));
    }

    @Test
    public void layerApprovalIncludesHiddenAndNestedOwnersButReactivationOnlySetsTheRole() {
        var world = context.world();
        int mage = spatialActor("Mage");
        int staff = spatialActor("Staff");
        int tip = spatialActor("Ornament");
        int oak = spatialActor("Oak");
        attachActor(mage, staff);
        attachActor(staff, tip);
        var feet = world.getMapper(SpatialFootprintComponent.class);
        feet.create(staff).radiusPx = 32;
        feet.get(oak).radiusPx = 24;
        world.getMapper(EntityIndexComponent.class).get(staff).layerIndex = 1;
        world.getMapper(VisibilityComponent.class).get(oak).visible = false;
        int other = context.layerService().getLayerEntity(context.layerService().addLayerTop("Notes"));
        context.selectionService().setActivelayerId(other);
        var ref = reference("Mage");
        var staffRef = reference("Staff");
        var layer = bottomLayerRef();
        var proposal = role(layer, "disable");
        assertEquals(3, proposal.get("removedFootprintCount"));
        assertEquals(4, proposal.get("affectedCount"));
        assertEquals(1, proposal.get("hiddenAffectedCount"));
        assertEquals(false, proposal.get("reactivationRestoresFootprints"));
        assertEquals(staffRef, ((Map<?, ?>) ((List<?>) proposal.get("effects")).get(2)).get("ownerBefore"));
        var actor = previewActor(ref, "disable");
        assertEquals("PREVIEW_REQUIRED", assertThrows(Failure.class, () -> applyRole(proposal)).getMessage());
        role(layer, "disable");
        assertEquals("PREVIEW_REQUIRED", assertThrows(Failure.class, () -> confirmActor(actor)).getMessage());
        var stale = role(layer, "disable");
        feet.get(staff).radiusPx = 31;
        assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class, () -> applyRole(stale)).getMessage());
        feet.get(staff).radiusPx = 32;
        var ok = applyRole(role(layer, "disable"));
        world.process();
        assertFalse(feet.has(staff));
        assertFalse(feet.has(oak));
        assertFalse(feet.has(mage));
        assertEquals(1L, ok.get("revision"));
        assertFalse(role(layer, "disable").containsKey("previewRef"));
        var empty = role(layer, "enable");
        assertEquals(List.of(), empty.get("affectedRefs"));
        assertNotNull(empty.get("previewRef"));
        assertEquals("PREVIEW_REQUIRED", assertThrows(Failure.class, () -> studio.configureSpatialLayer(
                edit.sceneRef(), layer, 1, "enable", false, (String) empty.get("previewRef"), null)).getMessage());
        var enabled = applyRole(role(layer, "enable"));
        world.process();
        assertFalse(feet.has(mage));
        assertTrue(context.layerService().admitsSpatialActor(mage));
        assertEquals(other, context.selectionService().getActivelayerId());
        studio.undo(edit.sceneRef(), 2, (String) enabled.get("undoToken"));
        world.process();
        assertFalse(feet.has(mage));
        var history = context.historyManager();
        history.undo();
        world.process();
        for (int i = 0; i < 100; i++) {
            assertEquals(staff, SpatialActorProperties.owner(world, tip));
            assertEquals(32, feet.get(staff).radiusPx, 0);
            assertEquals(24, feet.get(oak).radiusPx, 0);
            history.redo();
            world.process();
            assertFalse(feet.has(oak));
            history.undo();
            world.process();
        }
        assertEquals(staffRef, reference("Staff"));
    }

    @Test
    public void emptyLayerProofAndRetainedOwnersAreReversibleAndCannotTransferTheRole() {
        var world = context.world();
        int other = context.layerService().getLayerEntity(context.layerService().addLayerTop("Other"));
        context.selectionService().setActivelayerId(other);
        world.process();
        var layer = bottomLayerRef();
        var history = context.historyManager();
        var plan = role(layer, "enable");
        assertEquals(List.of(), plan.get("affectedRefs"));
        var ok = applyRole(plan);
        world.process();
        var second = studio.scene(page).activeLayer().layerRef();
        assertEquals(layer, assertThrows(Failure.class, () -> role(second, "enable")).key);
        assertFalse(role(layer, "enable").containsKey("previewRef"));
        studio.undo(edit.sceneRef(), 1, (String) ok.get("undoToken"));
        world.process();
        assertTrue(history.canRedo());
        int id = spatialActor("Retained");
        world.getMapper(LayerComponent.class).get(context.layerService().getFirstLayerEntity()).spatialEnabled = false;
        world.process();
        var retained = world.getMapper(SpatialFootprintComponent.class).get(id);
        assertEquals(false, role(layer, "disable").get("wouldChange"));
        var enable = role(layer, "enable");
        assertEquals(1, enable.get("affectedCount"));
        assertEquals(0, enable.get("removedFootprintCount"));
        var result = applyRole(enable);
        world.process();
        studio.undo(edit.sceneRef(), 3, (String) result.get("undoToken"));
        world.process();
        assertSame(retained, world.getMapper(SpatialFootprintComponent.class).get(id));
        var surface = world.getMapper(SurfaceLightingComponent.class).create(id);
        surface.surface = SurfaceLightingComponent.Surface.GROUND;
        history.redo();
        assertTrue(history.canRedo());
        assertFalse(context.layerService().admitsSpatialActor(id));
    }

    @Test
    public void layerUndoChecksRestoredComponentsBeforeTheNextPublication() {
        int mage = spatialActor("Mage");
        var world = context.world();
        world.process();
        var layer = bottomLayerRef();
        var result = applyRole(role(layer, "disable"));
        world.process();
        studio.undo(edit.sceneRef(), 1, (String) result.get("undoToken"));
        assertEquals(40, world.getMapper(SpatialFootprintComponent.class).get(mage).radiusPx, 0);
        world.process();
        assertEquals(1, role(layer, "disable").get("affectedCount"));
    }

    @Test
    public void layerProposalLimitsIncludeNeutralMembersAndInactiveClipData() {
        var world = context.world();
        int id = spatialActor("Actor");
        var rectangles = world.getMapper(SpatialRepresentationComponent.class).get(id).rectangles;
        rectangles.put(7, "x".repeat(65537), new ActorSpatialRectangleData());
        world.process();
        String layer = bottomLayerRef();
        assertEquals("IMPACT_LIMIT", assertThrows(Failure.class, () -> role(layer, "disable")).getMessage());
        var small = new ActorSpatialRectangles();
        small.staticRectangle = new ActorSpatialRectangleData();
        world.getMapper(SpatialRepresentationComponent.class).get(id).rectangles = small;
        for (int i = 1; i < 100; i++) {
            item("Neutral", EntityKind.SPRITE, 0);
        }
        world.process();
        assertEquals(99, ((List<?>) role(layer, "disable").get("dependencyRefs")).size());
        item("Neutral", EntityKind.SPRITE, 0);
        world.process();
        assertEquals("IMPACT_LIMIT", assertThrows(Failure.class, () -> role(layer, "disable")).getMessage());
        assertEquals(0, context.historyManager().getCursor());
    }

    @Test
    public void layerProofRejectsOwnerSwapLockAndManualChangeAfterRemoval() {
        int first = spatialActor("Twin");
        int second = spatialActor("Twin");
        var world = context.world();
        var feet = world.getMapper(SpatialFootprintComponent.class);
        feet.remove(second);
        world.process();
        var layer = bottomLayerRef();
        var proposal = role(layer, "disable");
        feet.remove(first);
        feet.create(second).radiusPx = 40;
        world.process();
        assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class, () -> applyRole(proposal)).getMessage());
        var approval = role(layer, "disable");
        var meta = world.getMapper(games.pixscape.studio.component.LayerMetaComponent.class)
                .get(context.layerService().getFirstLayerEntity());
        meta.locked = true;
        assertEquals("LAYER_LOCKED", assertThrows(Failure.class, () -> applyRole(approval)).getMessage());
        meta.locked = false;
        var done = applyRole(role(layer, "disable"));
        world.process();
        world.getMapper(DimensionsComponent.class).get(first).width++;
        assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () -> studio.undo(edit.sceneRef(), 1,
                (String) done.get("undoToken"))).getMessage());
        assertFalse(feet.has(second));
        assertEquals(1, context.historyManager().getMutationRevision());
    }

    private Map<String, Object> depth(String ref, String action, Float altitude, Float height, Map<String, Object> preview) {
        return studio.configureTiledDepth(edit.sceneRef(), ref, context.historyManager().getMutationRevision(),
                action, altitude, height, preview == null, preview == null ? null : (String) preview.get("previewRef"),
                preview == null ? null : List.of(ref));
    }

    private Map<String, Object> transition(String ref, String action, Float altitude, Float height) {
        var history = context.historyManager();
        var cursor = history.getCursor();
        long revision = history.getMutationRevision();
        var proposal = depth(ref, action, altitude, height, null);
        assertEquals(false, proposal.get("changed"));
        assertEquals(List.of(ref), proposal.get("affectedRefs"));
        assertFalse(((List<?>) proposal.get("dependencyRefs")).contains(ref));
        assertEquals(revision, history.getMutationRevision());
        context.world().process();
        var result = depth(ref, action, altitude, height, proposal);
        assertEquals(true, result.get("changed"));
        assertEquals(cursor + 1, history.getCursor());
        assertEquals(revision + 1, history.getMutationRevision());
        assertNotNull(result.get("undoToken"));
        context.world().process();
        var summary = tiled(ref, "summary", null, null, 0, 1);
        ((Map<?, ?>) result.get("after")).forEach((key, value) -> assertEquals(value, summary.get(key)));
        return result;
    }

    @Test
    public void tiledDepthTransitionsKeepOverridesAndUndoAcrossEcsTurns() {
        var world = context.world();
        int id = tileLayer("Floor", tiledMap("Map", TiledProjection.ISO));
        var ref = reference("Floor");
        var tile = world.getMapper(TiledLayerComponent.class).get(id);
        tile.data.setTileSpatialOverride(2, 1, 0, 0, 0);
        var history = context.historyManager();
        long initial = history.historyIds().historyIdOfEntity(id);
        var pending = depth(ref, "enable", null, null, null);
        assertEquals("tile_height", pending.get("heightFallback"));
        assertEquals(initial, history.historyIds().historyIdOfEntity(id));
        assertEquals(false, depth(ref, "disable", null, null, null).get("wouldChange"));
        assertEquals(0f, tile.defaultTileHeight, 0);
        assertThrows(Failure.class, () -> depth(ref, "set_defaults", 1f, null, null));
        transition(ref, "enable", null, null);
        for (int i = 0; i < 100; i++) {
            var change = transition(ref, "set_defaults", 16f, 0f);
            assertEquals(16f, tile.data.getTileAltitude(1, 1), 0);
            assertEquals(0f, tile.data.getTileAltitude(2, 1), 0);
            var disabled = transition(ref, "disable", null, null);
            assertEquals("tile_height", disabled.get("heightFallback"));
            assertEquals(16f, tile.defaultTileHeight, 0);
            assertThrows(Failure.class, () -> studio.undo(edit.sceneRef(), history.getMutationRevision(),
                    (String) change.get("undoToken")));
            studio.undo(edit.sceneRef(), history.getMutationRevision(), (String) disabled.get("undoToken"));
            world.process();
            assertTrue(tile.spatialEnabled);
            assertEquals(0f, tile.defaultTileHeight, 0);
            history.redo();
            world.process();
            assertFalse(tile.spatialEnabled);
            transition(ref, "enable", null, null);
            transition(ref, "set_defaults", 0f, null);
            assertTrue(tile.data.hasTileSpatialOverride(2, 1));
            assertEquals(16f, tile.data.defaultTileHeight, 0);
        }
        history.undo();
        world.process();
        var noop = depth(ref, "set_defaults", 16f, 16f, null);
        assertEquals(false, noop.get("wouldChange"));
        assertFalse(noop.containsKey("previewRef"));
        assertFalse(noop.containsKey("undoToken"));
        assertTrue(history.canRedo());
    }

    @Test
    public void tiledDepthSharesOneSpatialProposalAndChecksLiveDependenciesAndUndo() {
        var world = context.world();
        int root = tiledMap("Map", TiledProjection.ORTHO);
        int id = tileLayer("F", root);
        tileLayer("G", root);
        tileLayer("B", tiledMap("Other", TiledProjection.ORTHO));
        int actor = spatialActor("Tree");
        world.getMapper(SpatialFootprintComponent.class).remove(actor);
        String ref = reference("F");
        String tree = reference("Tree");
        var first = previewActor(tree, "enable");
        depth(ref, "enable", null, null, null);
        assertEquals("PREVIEW_REQUIRED", assertThrows(Failure.class, () -> confirmActor(first)).getMessage());
        var next = depth(ref, "enable", null, null, null);
        previewActor(tree, "enable");
        assertThrows(Failure.class, () -> depth(ref, "enable", null, null, next));
        var proposal = depth(ref, "enable", null, null, null);
        var t = world.getMapper(TiledLayerComponent.class).get(id);
        t.data.setTileSpatialOverride(0, 0, 0, 0, 0);
        assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class,
                () -> depth(ref, "enable", null, null, proposal)).getMessage());
        t.data.clearTileSpatialOverride(0, 0);
        assertEquals("PREVIEW_REQUIRED", assertThrows(Failure.class,
                () -> depth(ref, "enable", null, null, proposal)).getMessage());
        transition(ref, "enable", null, null);
        transition(reference("G"), "enable", null, null);
        assertEquals("SPATIAL_DEPTH_IN_USE", assertThrows(Failure.class,
                () -> depth(reference("B"), "enable", null, null, null)).getMessage());
        var changed = transition(ref, "set_defaults", 12f, null);
        t.data.defaultTileAltitude = t.defaultTileAltitude = 21f;
        assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () -> studio.undo(edit.sceneRef(),
                context.historyManager().getMutationRevision(), (String) changed.get("undoToken"))).getMessage());
        assertEquals(21f, t.defaultTileAltitude, 0);
    }

    @Test
    public void tiledDepthRequiresExactConsentAndAnIdleUnlockedDocument() {
        int id = tileLayer("Floor", tiledMap("Map", TiledProjection.ORTHO));
        var ref = reference("Floor");
        assertThrows(Failure.class, () -> depth(ref, "disable", 0f, null, null));
        assertThrows(Failure.class, () -> depth(ref, "set_defaults", null, null, null));
        var proposal = depth(ref, "enable", null, null, null);
        var other = client(canvas());
        String scene = other.scene(page).sceneRef();
        assertEquals("PREVIEW_REQUIRED", assertThrows(Failure.class, () -> other.configureTiledDepth(
                scene, ref, 0, "enable", null, null, false, (String) proposal.get("previewRef"), List.of(ref))).getMessage());
        assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class, () -> studio.configureTiledDepth(
                edit.sceneRef(), ref, 0, "enable", null, null, false, (String) proposal.get("previewRef"),
                List.of(ref, ref))).getMessage());
        var key = (String) first(other.entities(new Read(scene, null), new Filter(null, null, "Floor"), page),
                "entities").get("entityRef");
        for (int i = 0; i < 3; i++) {
            var pending = other.configureTiledDepth(scene, key, 0, "enable", null, null, true, null, null);
            panning = i == 0;
            normal = i != 1;
            idle = i != 2;
            assertEquals("BUSY", assertThrows(Failure.class, () -> other.configureTiledDepth(scene, key, 0,
                    "enable", null, null, false, (String) pending.get("previewRef"), List.of(key))).getMessage());
            panning = false;
            normal = idle = true;
        }
        int layer = context.layerService().getFirstLayerEntity();
        context.layerService().setLayerLocked(layer, true);
        assertEquals("LAYER_LOCKED", assertThrows(Failure.class, () -> depth(ref, "enable", null, null, null)).getMessage());
        context.layerService().setLayerLocked(layer, false);
        transition(ref, "enable", null, null);
        assertThrows(Failure.class, () -> depth(ref, "set_defaults", Float.NaN, null, null));
        assertThrows(Failure.class, () -> depth(ref, "set_defaults", null, -1f, null));
        var pending = depth(ref, "set_defaults", 16f, 8f, null);
        assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class,
                () -> depth(ref, "set_defaults", 16f, null, pending)).getMessage());
        var t = context.world().getMapper(TiledLayerComponent.class).get(id);
        var prior = depth(ref, "disable", null, null, null);
        t.data = t.createLayerData();
        assertThrows(Failure.class, () -> depth(ref, "disable", null, null, prior));
        assertTrue(t.spatialEnabled);
    }

    private record Walls(int layer, String ref, SpatialBlocksComponent blocks, TiledLayerComponent tiles) {}

    private Walls walls() {
        int layer = tileLayer("Floor", tiledMap("A", TiledProjection.ISO));
        var world = context.world();
        var tiles = world.getMapper(TiledLayerComponent.class).get(layer);
        tiles.spatialEnabled = tiles.data.spatialEnabled = true;
        tiles.defaultTileHeight = tiles.data.defaultTileHeight = 12f;
        var blocks = world.getMapper(SpatialBlocksComponent.class).create(layer);
        for (int x = 1; x <= 2; x++) {
            tiles.data.setTile(x, 3, 5);
            var wall = new SpatialBlockData();
            wall.id = blocks.allocateNextSpatialBlockId();
            wall.structureId = 1;
            wall.x = x;
            wall.y = 3.4f;
            wall.width = 1f;
            wall.depth = .2f;
            wall.height = 8f;
            wall.addLinkedTileRef(x, 3, 5);
            blocks.blocks.add(wall);
        }
        blocks.links.add(new games.pixscape.runtime.spatial.SpatialBlockLink(1, 2, 2, 1));
        world.process();
        return new Walls(layer, reference("Floor"), blocks, tiles);
    }

    private String wallRef(Walls walls) {
        return (String) first(tiled(walls.ref, "volumes", null, null, 0, 100), "volumes").get("volumeRef");
    }

    private Map<String, Object> update(Walls walls, String volume, Map<String, ?> patch, Map<String, Object> approval) {
        return studio.editSpatialVolume(edit.sceneRef(), walls.ref, context.historyManager().getMutationRevision(),
                "update", volume, patch, approval == null, approval == null ? null : (String) approval.get("previewRef"),
                approval == null ? null : List.of(walls.ref),
                approval == null ? null : (List<?>) approval.get("affectedVolumeRefs"));
    }

    @Test
    public void oneVolumeApprovalPropagatesHeightAndKeepsRenderFlagsLocal() {
        var w = walls();
        var h = context.historyManager();
        var patch = Map.of("height", 18, "actorOccluder", false);
        var ref = wallRef(w);
        long binding = h.historyIds().historyIdOfEntity(w.layer);
        for (int i = 0; i < 100; i++) {
            var pre = update(w, ref, patch, null);
            assertEquals(2, ((List<?>) pre.get("affectedVolumeRefs")).size());
            assertEquals(List.of(w.ref), pre.get("affectedRefs"));
            assertEquals(18f, pre.get("defaultHeightAfter"));
            assertEquals(12f, pre.get("defaultHeightBefore"));
            assertEquals(0, h.getCursor());
            assertEquals(binding, h.historyIds().historyIdOfEntity(w.layer));
            assertEquals(3, w.blocks.peekNextSpatialBlockId());
        }
        var pending = update(w, ref, patch, null);
        assertEquals(ref, wallRef(w));
        var result = update(w, ref, patch, pending);
        assertEquals(1, h.getCursor());
        assertEquals(1, h.getMutationRevision());
        assertEquals(18, w.tiles.data.defaultTileHeight, 0);
        assertFalse(w.blocks.blocks.first().actorOccluder);
        assertTrue(w.blocks.blocks.peek().actorOccluder);
        assertEquals(18f, w.blocks.blocks.first().height, 0);
        assertEquals(18f, w.blocks.blocks.peek().height, 0);
        context.world().process();
        studio.undo(edit.sceneRef(), 1, (String) result.get("undoToken"));
        context.world().process();
        assertEquals(8f, w.blocks.blocks.first().height, 0);
        assertEquals(8f, w.blocks.blocks.peek().height, 0);
        assertEquals(12f, w.tiles.defaultTileHeight, 0);
        assertEquals(12f, w.tiles.data.defaultTileHeight, 0);
        assertEquals(false, update(w, wallRef(w), Map.of("name", "  "), null).get("wouldChange"));
        assertTrue(h.canRedo());
        h.redo();
        assertEquals(18f, w.blocks.blocks.peek().height, 0);
    }

    @Test
    public void volumeGeometryAndRenderChangesSurviveNativeHistoryCycles() {
        var w = walls();
        var h = context.historyManager();
        var patch = Map.of("depth", .3f, "height", 18, "actorOccluder", false);
        var ref = wallRef(w);
        update(w, ref, patch, update(w, ref, patch, null));
        for (int i = 0; i < 100; i++) {
            context.world().process();
            assertEquals(.3f, w.blocks.blocks.first().depth, .00001f);
            assertEquals(18f, w.blocks.blocks.peek().height, 0);
            assertFalse(w.blocks.blocks.first().actorOccluder);
            h.undo();
            context.world().process();
            assertEquals(.2f, w.blocks.blocks.first().depth, .00001f);
            assertEquals(8f, w.blocks.blocks.peek().height, 0);
            assertTrue(w.blocks.blocks.first().actorOccluder);
            h.redo();
        }
        assertEquals(201, h.getMutationRevision());
    }

    @Test
    public void volumeConsentCoversBothListsTheCompleteSnapshotAndManualUndo() {
        var w = walls();
        var ref = wallRef(w);
        var patch = Map.of("name", "Gate");
        var pre = update(w, ref, patch, null);
        assertEquals(List.of(ref), pre.get("affectedVolumeRefs"));
        for (var invalid : List.of(List.of(), List.of(ref, ref), List.of("other"))) {
            var approval = new LinkedHashMap<>(update(w, ref, patch, null));
            approval.put("affectedVolumeRefs", invalid);
            assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class,
                    () -> update(w, ref, patch, approval)).getMessage());
        }
        var pending = update(w, ref, patch, null);
        w.blocks.blocks.peek().name = "Manual";
        assertThrows(Failure.class, () -> update(w, ref, patch, pending));
        assertNull(w.blocks.blocks.first().name);
        assertEquals("Manual", w.blocks.blocks.peek().name);
        var newPreview = update(w, ref, patch, null);
        var result = update(w, ref, patch, newPreview);
        assertEquals("Gate", w.blocks.blocks.first().name);
        assertEquals(12, w.tiles.defaultTileHeight, 0);
        w.blocks.blocks.peek().name = "Manual 2";
        assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () -> studio.undo(edit.sceneRef(), 1,
                (String) result.get("undoToken"))).getMessage());
        context.historyManager().undo();
        assertEquals("Manual 2", w.blocks.blocks.peek().name);
        assertEquals(1, context.historyManager().getCursor());
    }

    @Test
    public void volumeEditsRequireFreshSpatialConsentAndValidValues() {
        var w = walls();
        var ref = wallRef(w);
        var patch = Map.of("height", 18);
        for (var invalid : List.<Map<String, ?>>of(Map.of(), Map.of("height", -1), Map.of("depth", 0),
                Map.of("x", Float.NaN), Map.of("collision", true), Map.of("height", "3"))) {
            assertThrows(Failure.class, () -> update(w, ref, invalid, null));
        }
        var first = update(w, ref, patch, null);
        depth(w.ref, "disable", null, null, null);
        assertThrows(Failure.class, () -> update(w, ref, patch, first));
        var pending = depth(w.ref, "disable", null, null, null);
        update(w, ref, patch, null);
        assertThrows(Failure.class, () -> depth(w.ref, "disable", null, null, pending));
        var next = update(w, ref, patch, null);
        assertThrows(Failure.class, () -> update(w, ref, Map.of("height", 19), next));
        assertThrows(Failure.class, () -> update(w, ref, patch, next));
        w.tiles.data.spatialEnabled = w.tiles.spatialEnabled = false;
        assertEquals("DEPTH_DISABLED", assertThrows(Failure.class,
                () -> update(w, ref, patch, null)).getMessage());
        assertEquals(0, context.historyManager().getMutationRevision());
    }

    private Map<String, Object> createWall(String layer, Map<String, Integer> rect, String axis,
                                            Map<String, Object> preview) {
        return studio.editSpatialVolume(edit.sceneRef(), layer, context.historyManager().getMutationRevision(),
                "create", null, null, rect, axis, preview == null,
                preview == null ? null : (String) preview.get("previewRef"),
                preview == null ? null : List.of(layer),
                preview == null ? null : (List<?>) preview.get("affectedVolumeRefs"));
    }

    private static Map<String, Integer> window(int x, int y, int width, int height) {
        return Map.of("x", x, "y", y, "width", width, "height", height);
    }

    @Test
    public void extensionUsesOccupiedCellsAndAllocatesOnlyOnFirstPublication() {
        var w = walls();
        w.blocks.blocks.pop();
        w.blocks.links.clear();
        var neighbor = w.blocks.blocks.first();
        neighbor.width = 3;
        for (int x = 2; x <= 5; x++) {
            w.tiles.data.setTile(x, 3, 5);
            if (x <= 3) {
                neighbor.addLinkedTileRef(x, 3, 5);
            }
        }
        var rect = window(3, 3, 3, 1);
        var ref = wallRef(w);
        var h = context.historyManager();
        for (int i = 0; i < 100; i++) {
            var pre = createWall(w.ref, rect, "horizontal", null);
            assertEquals(3.4f, pre.get("alignment"));
            assertEquals(.2f, pre.get("thickness"));
            assertEquals(List.of(ref), pre.get("joinsVolumeRefs"));
            assertFalse(pre.containsKey("createdVolumeRef"));
            assertEquals(3, w.blocks.peekNextSpatialBlockId());
            assertEquals(0, h.getCursor());
        }
        var pending = createWall(w.ref, rect, null, null);
        w.tiles.data.setTile(5, 3, 6);
        assertThrows(Failure.class, () -> createWall(w.ref, rect, null, pending));
        w.tiles.data.setTile(5, 3, 5);
        var result = createWall(w.ref, rect, null, createWall(w.ref, rect, null, null));
        var fresh = (String) result.get("createdVolumeRef");
        assertNotNull(fresh);
        var row = first(tiled(w.ref, "volumes", null, fresh, 0, 100), "volumes");
        assertEquals(3, row.get("anchorCount"));
        assertEquals(8f, row.get("height"));
        assertEquals(3.4f, row.get("y"));
        assertEquals(.2f, row.get("depth"));
        for (int i = 0; i < 100; i++) {
            context.world().process();
            assertEquals(3, w.blocks.blocks.peek().id);
            for (int j = 0; j < 3; j++) {
                var cell = w.blocks.blocks.peek().linkedTileRefs.get(j);
                assertEquals(3 + j, cell.gx);
                assertEquals(3, cell.gy);
                assertEquals(5, cell.tileAssetId);
            }
            h.undo();
            context.world().process();
            assertEquals(1, w.blocks.blocks.size);
            assertEquals(4, w.blocks.peekNextSpatialBlockId());
            h.redo();
        }
        assertEquals(201, h.getMutationRevision());
        assertEquals(4, w.blocks.peekNextSpatialBlockId());
        assertThrows(Failure.class, () -> tiled(w.ref, "volumes", null, fresh, 0, 100));
        assertEquals(2, tiled(w.ref, "volumes", null, null, 0, 100).get("total"));
    }

    @Test
    public void creationOnAnEmptyLayerTrimsMarginsAndRejectsAmbiguousOrExcessiveWindows() {
        int layer = tileLayer("Floor", tiledMap("A", TiledProjection.ORTHO));
        var world = context.world();
        var t = world.getMapper(TiledLayerComponent.class).get(layer);
        t.spatialEnabled = t.data.spatialEnabled = true;
        var ref = reference("Floor");
        var rect = window(14, 14, 5, 5);
        for (var bad : List.of(rect, window(1, 1, 0, 1), window(1, 1, Integer.MAX_VALUE, 2),
                window(-1, 0, 2, 1), window(0, 0, 512, 256))) {
            assertThrows(Failure.class, () -> createWall(ref, bad, null, null));
        }
        t.data.setTile(15, 15, 1);
        t.data.setTile(17, 15, 1);
        assertThrows(Failure.class, () -> createWall(ref, rect, null, null));
        t.data.setTile(16, 15, 1);
        t.data.setTile(15, 16, 1);
        assertThrows(Failure.class, () -> createWall(ref, rect, null, null));
        for (int x = 15; x <= 17; x++) {
            for (int y = 15; y <= 17; y++) {
                if (x != 16 || y != 16) {
                    t.data.setTile(x, y, 1);
                }
            }
        }
        assertThrows(Failure.class, () -> createWall(ref, rect, null, null));
        t.data.setTile(16, 16, 1);
        var pre = createWall(ref, rect, "vertical", null);
        assertEquals(window(15, 15, 3, 3), pre.get("occupiedRect"));
        assertEquals(List.of(), pre.get("affectedVolumeRefs"));
        assertThrows(Failure.class, () -> createWall(ref, rect, "horizontal", pre));
        var mapper = world.getMapper(SpatialBlocksComponent.class);
        assertFalse(mapper.has(layer));
        var p = createWall(ref, rect, null, null);
        assertFalse(mapper.has(layer));
        var change = createWall(ref, rect, null, p);
        world.process();
        assertEquals(9, mapper.get(layer).blocks.first().linkedTileRefs.size);
        studio.undo(edit.sceneRef(), 1, (String) change.get("undoToken"));
        world.process();
        assertEquals(0, mapper.get(layer).blocks.size);
        assertEquals(2, mapper.get(layer).peekNextSpatialBlockId());
    }

    private Map<String, Object> deleteWall(Walls w, String target, Map<String, Object> preview) {
        return studio.editSpatialVolume(edit.sceneRef(), w.ref, context.historyManager().getMutationRevision(),
                "delete", target, null, preview == null, preview == null ? null : (String) preview.get("previewRef"),
                preview == null ? null : List.of(w.ref),
                preview == null ? null : (List<?>) preview.get("affectedVolumeRefs"));
    }

    @Test
    public void middleRemovalSplitsBothLinksAndRestoresEveryAnchorAndFace() {
        var w = walls();
        var world = context.world();
        var owner = w.blocks;
        var last = owner.blocks.peek().copy();
        last.id = owner.allocateNextSpatialBlockId();
        last.x = 3;
        last.linkedTileRefs.first().gx = 3;
        w.tiles.data.setTile(3, 3, 5);
        owner.blocks.add(last);
        owner.links.add(new games.pixscape.runtime.spatial.SpatialBlockLink(2, 3, 2, 1));
        var rows = (List<?>) tiled(w.ref, "volumes", null, null, 0, 100).get("volumes");
        var middle = (String) ((Map<?, ?>) rows.get(1)).get("volumeRef");
        var h = context.historyManager();
        var pre = deleteWall(w, middle, null);
        assertEquals(2, ((List<?>) pre.get("removedLinks")).size());
        assertEquals(2, ((List<?>) pre.get("components")).size());
        assertEquals(3, ((List<?>) pre.get("affectedVolumeRefs")).size());
        assertEquals(2, owner.links.size);
        var result = deleteWall(w, middle, pre);
        assertEquals(pre.get("effects"), result.get("effects"));
        for (int i = 0; i < 100; i++) {
            world.process();
            assertEquals(2, owner.blocks.size);
            assertNotEquals(owner.blocks.first().structureId, owner.blocks.peek().structureId);
            assertEquals(0, owner.links.size);
            if (i == 0) {
                studio.undo(edit.sceneRef(), 1, (String) result.get("undoToken"));
            } else {
                h.undo();
            }
            world.process();
            assertEquals(3, owner.blocks.size);
            assertEquals(2, owner.links.size);
            for (int j = 0; j < 3; j++) {
                var wall = owner.blocks.get(j);
                assertEquals(1, wall.structureId);
                assertEquals(j + 1, wall.linkedTileRefs.first().gx);
                assertEquals(5, w.tiles.data.getTile(j + 1, 3));
                if (j < 2) {
                    var edge = owner.links.get(j);
                    assertEquals(j + 1, edge.firstBlockId);
                    assertEquals(j + 2, edge.secondBlockId);
                    assertEquals(2, edge.firstFace);
                    assertEquals(1, edge.secondFace);
                }
            }
            h.redo();
        }
        assertEquals(201, h.getMutationRevision());
    }

    @Test
    public void linkedCollisionOrSelectedTargetBlocksDeletionWithoutTouchingHistory() {
        var w = walls();
        var ref = wallRef(w);
        var selection = context.spatialBlockSelectionService();
        selection.selectBlock(w.layer, 1);
        assertThrows(Failure.class, () -> deleteWall(w, ref, null));
        assertEquals(1, selection.getSelectedBlockId());
        selection.clear();
        var pending = deleteWall(w, ref, null);
        var shapes = context.world().getMapper(games.pixscape.runtime.component.physics.PhysicsShapesComponent.class)
                .create(w.layer);
        var shape = new games.pixscape.runtime.physics.PhysicsShapeData();
        shape.physicsShapeId = 1;
        shape.spatialBlockId = 1;
        shapes.shapes.add(shape);
        assertEquals("LINKED_COLLISION", assertThrows(Failure.class, () -> deleteWall(w, ref, pending)).getMessage());
        assertEquals("LINKED_COLLISION", assertThrows(Failure.class, () -> deleteWall(w, ref, null)).getMessage());
        assertEquals(2, w.blocks.blocks.size);
        assertEquals(1, w.blocks.links.size);
        assertSame(shape, shapes.shapes.first());
        assertEquals(0, context.historyManager().getMutationRevision());
    }

    @Test
    public void deleteLastUnlinkedVolumeLeavesTilesIntact() {
        var w = walls();
        w.blocks.links.clear();
        w.blocks.blocks.pop();
        var ref = wallRef(w);
        var pre = deleteWall(w, ref, null);
        assertEquals(List.of(), pre.get("components"));
        assertEquals(List.of(), pre.get("removedLinks"));
        var result = deleteWall(w, ref, pre);
        context.world().process();
        assertEquals(0, tiled(w.ref, "volumes", null, null, 0, 100).get("total"));
        assertEquals(5, w.tiles.data.getTile(1, 3));
        studio.undo(edit.sceneRef(), 1, (String) result.get("undoToken"));
        assertEquals(1, w.blocks.blocks.first().id);
    }

    @Test
    public void volumePreviewMustLeaveRoomForThePublishedNameAndUndoProof() {
        var w = walls();
        var ref = wallRef(w);
        var h = context.historyManager();
        var patch = Map.of("name", "Gate");
        // Two single-cell walls, one link and the 2 x 2 topology matrix.
        int fixed = 2 * (18 + 5) + 4 + 4;
        w.blocks.blocks.peek().name = "x".repeat(65536 - fixed - 3);
        var failure = assertThrows(Failure.class, () -> update(w, ref, patch, null));
        assertEquals("IMPACT_LIMIT", failure.getMessage());
        assertEquals(0, h.getMutationRevision());
        assertNull(w.blocks.blocks.first().name);
        w.blocks.blocks.peek().name = "x".repeat(65536 - fixed - 4);
        var result = update(w, ref, patch, update(w, ref, patch, null));
        assertEquals("Gate", w.blocks.blocks.first().name);
        context.world().process();
        studio.undo(edit.sceneRef(), 1, (String) result.get("undoToken"));
        assertNull(w.blocks.blocks.first().name);
    }

    private Map<String, Object> physics(String view, String owner, String shape, String joint, int offset) {
        return studio.inspectPhysics(new Read(edit.sceneRef(), null), view, owner, shape, joint, new Page(offset, 1));
    }

    private PhysicsShapeData addShape(int id) {
        var shape = new PhysicsShapeData();
        shape.physicsShapeId = new PhysicsShapeIdAllocator(context.sceneMeta()).allocateNewPhysicsShapeId();
        shape.geometry = new PhysicsGeometryData();
        context.world().getMapper(PhysicsShapesComponent.class).create(id).shapes.add(shape);
        return shape;
    }

    @Test
    public void physicsDiscoveryPreservesSelectionHistoryAndSpatialReferences() {
        var walls = walls();
        var world = context.world();
        context.sceneMeta().physicsEnabled = true;
        context.sceneMeta().pixelsPerMeter = 50;
        int mage = item("Mage", EntityKind.ANIMATION, 0);
        world.getMapper(PhysicsBodyComponent.class).create(mage).type = PhysicsBodyComponent.DYNAMIC;
        world.getMapper(PhysicsBodyComponent.class).create(walls.layer).type = PhysicsBodyComponent.STATIC;
        var box = addShape(mage);
        box.geometry.halfWidth = 0.25f;
        box.geometry.offsetX = -2;
        box.categoryBits = (short) 0x8000;
        box.groupIndex = -4;
        var circle = addShape(mage);
        circle.geometry.shapeType = PhysicsGeometryData.SHAPE_CIRCLE;
        circle.geometry.radius = 1.5f;
        var linked = addShape(walls.layer);
        linked.spatialBlockId = 1;
        linked.geometry = null;
        int joint = item("Rope", EntityKind.SPRITE, 0);
        var base = world.getMapper(PhysicsJointComponent.class).create(joint);
        base.type = PhysicsJointComponent.TYPE_DISTANCE;
        base.aEid = mage;
        base.bEid = walls.layer;
        base.anchorAx = 0.5f;
        world.getMapper(PhysicsDistanceJointComponent.class).create(joint).lengthM = 2;
        world.process();
        var history = context.historyManager();
        var selection = context.physicsSelectionService();
        long binding = history.historyIds().historyIdOfEntity(mage);
        int next = context.sceneMeta().nextPhysicsShapeId;
        boolean dirty = context.isDirty();
        assertTrue(context.selectionService().getSelectionSnapshot().isEmpty());
        var scene = physics("scene", null, null, null, 0);
        assertEquals(2, scene.get("bodyCount"));
        assertEquals(1, scene.get("jointCount"));
        var firstPage = physics("bodies", null, null, null, 0);
        assertEquals(1, firstPage.get("nextOffset"));
        var a = first(firstPage, "bodies");
        var b = first(physics("bodies", null, null, null, 1), "bodies");
        var actor = "Mage".equals(a.get("name")) ? a : b;
        var layer = actor == a ? b : a;
        var actorRef = (String) actor.get("entityRef");
        assertEquals("DYNAMIC", actor.get("type"));
        assertEquals(2, actor.get("shapeCount"));
        assertEquals(true, layer.get("staticOnly"));
        assertEquals(walls.ref, layer.get("entityRef"));
        var fixture = first(physics("shapes", actorRef, null, null, 0), "shapes");
        assertEquals(25f, fixture.get("width"));
        assertEquals(-100f, fixture.get("offsetX"));
        assertEquals(32768, fixture.get("categoryBits"));
        assertEquals(65535, fixture.get("maskBits"));
        assertEquals(-4, fixture.get("groupIndex"));
        var shapeRef = (String) fixture.get("shapeRef");
        assertEquals(150f, first(physics("shapes", actorRef, null, null, 1), "shapes").get("diameter"));
        var attached = first(physics("shapes", walls.ref, null, null, 0), "shapes");
        assertEquals(wallRef(walls), attached.get("volumeRef"));
        assertFalse(attached.containsKey("width"));
        var rope = first(physics("joints", actorRef, null, null, 0), "joints");
        assertEquals(actorRef, rope.get("bodyARef"));
        assertEquals(walls.ref, rope.get("bodyBRef"));
        assertEquals(Map.of("x", 25f, "y", 0f), rope.get("anchorA"));
        assertEquals(2f, rope.get("lengthM"));
        assertEquals(reference("Rope"), rope.get("jointRef"));
        assertEquals(-1, selection.getFocusedBodyEid());
        selection.setSelectedJoint(mage, joint);
        assertEquals(rope, first(physics("joints", null, null, (String) rope.get("jointRef"), 0), "joints"));
        assertEquals(joint, selection.getSelectedJointEid());
        selection.setSelectedShape(mage, box.physicsShapeId);
        assertEquals(fixture, first(physics("shapes", actorRef, shapeRef, null, 0), "shapes"));
        assertEquals(box.physicsShapeId, selection.getSelectedPhysicsShapeId());
        assertEquals(mage, selection.getFocusedBodyEid());
        assertEquals(next, context.sceneMeta().nextPhysicsShapeId);
        assertEquals(binding, history.historyIds().historyIdOfEntity(mage));
        assertEquals(0, history.getCursor());
        assertEquals(0, history.getMutationRevision());
        assertEquals(dirty, context.isDirty());
        assertTrue(context.selectionService().getSelectionSnapshot().isEmpty());
    }

    @Test
    public void shapeReferencesAreScopedToOnePublishedSourceAndOwner() {
        int id = item("Owner", EntityKind.SPRITE, 0);
        int second = item("Other", EntityKind.SPRITE, 0);
        var world = context.world();
        var bodies = world.getMapper(PhysicsBodyComponent.class);
        bodies.create(id);
        bodies.create(second);
        var original = addShape(id);
        addShape(id);
        addShape(second);
        var collection = world.getMapper(PhysicsShapesComponent.class).get(id);
        String owner = reference("Owner");
        String other = reference("Other");
        assertEquals("RESTART_PAGINATION", assertThrows(Failure.class,
                () -> physics("shapes", owner, null, null, 1)).getMessage());
        String ref = (String) first(physics("shapes", owner, null, null, 0), "shapes").get("shapeRef");
        physics("shapes", other, null, null, 0);
        assertThrows(Failure.class, () -> physics("shapes", other, ref, null, 0));
        assertThrows(Failure.class, () -> physics("shapes", owner, "missing", null, 0));
        assertThrows(Failure.class, () -> physics("bodies", owner, ref, null, 0));
        assertThrows(Failure.class, () -> physics("joints", null, null, owner, 0));
        var replacement = original.copy();
        collection.shapes.set(0, replacement);
        assertThrows(Failure.class, () -> physics("shapes", owner, ref, null, 0));
        assertThrows(Failure.class, () -> physics("shapes", owner, null, null, 1));
        var fresh = first(physics("shapes", owner, null, null, 0), "shapes");
        assertNotEquals(ref, fresh.get("shapeRef"));
        collection.shapes.removeIndex(0);
        physics("shapes", owner, null, null, 0);
        collection.shapes.insert(0, replacement);
        assertThrows(Failure.class, () -> physics("shapes", owner, (String) fresh.get("shapeRef"), null, 0));
        collection.shapes.peek().physicsShapeId = original.physicsShapeId;
        assertEquals("INVALID_PHYSICS", assertThrows(Failure.class,
                () -> physics("shapes", owner, null, null, 0)).getMessage());
        assertEquals("STALE_REVISION", assertThrows(Failure.class, () ->
                studio.inspectPhysics(new Read(edit.sceneRef(), 99L), "scene", null, null, null, page)).getMessage());
        assertEquals(0, context.historyManager().getMutationRevision());
    }

    @Test
    public void authoredPolygonStaysOneSourceAndRequiresTheCurrentDocumentScale() {
        int id = item("Contour", EntityKind.SPRITE, 0);
        context.world().getMapper(PhysicsBodyComponent.class).create(id);
        var shape = addShape(id);
        shape.geometry.shapeType = PhysicsGeometryData.SHAPE_POLYGON;
        shape.geometry.polygonVertexCount = 5;
        shape.geometry.polygonVertices = new float[]{0, 0, 2, 0, 2, 2, 1, 1, 0, 2};
        var owner = reference("Contour");
        for (float scale : new float[]{50, 100}) {
            context.sceneMeta().pixelsPerMeter = scale;
            var result = physics("shapes", owner, null, null, 0);
            assertEquals(1, result.get("total"));
            var vertices = (List<?>) first(result, "shapes").get("vertices");
            assertEquals(5, vertices.size());
            assertEquals(Map.of("x", 2 * scale, "y", 0f), vertices.get(1));
        }
        for (float scale : new float[]{0, Float.NaN, -1, Float.POSITIVE_INFINITY}) {
            context.sceneMeta().pixelsPerMeter = scale;
            assertEquals("INVALID_PPM", assertThrows(Failure.class,
                    () -> physics("shapes", owner, null, null, 0)).getMessage());
        }
    }

    private int joint(int type, int a, int b) {
        var world = context.world();
        int id = world.create();
        var joint = world.getMapper(PhysicsJointComponent.class).create(id);
        joint.type = type;
        joint.aEid = a;
        joint.bEid = b;
        return id;
    }

    @Test
    public void nativeJointsWithoutStableIdsAreReadableWithoutAssigningIdentities() {
        var world = context.world();
        int a = item("Engine", EntityKind.SPRITE, 0);
        int b = item("Wheel", EntityKind.SPRITE, 0);
        world.getMapper(PhysicsBodyComponent.class).create(a);
        world.getMapper(PhysicsBodyComponent.class).create(b);
        int revolute = joint(PhysicsJointComponent.TYPE_REVOLUTE, a, b);
        world.getMapper(PhysicsRevoluteJointComponent.class).create(revolute).maxMotorTorque = 1;
        int prismatic = joint(PhysicsJointComponent.TYPE_PRISMATIC, a, b);
        world.getMapper(PhysicsPrismaticJointComponent.class).create(prismatic).motorSpeedMps = 2;
        int distance = joint(PhysicsJointComponent.TYPE_DISTANCE, a, b);
        world.getMapper(PhysicsDistanceJointComponent.class).create(distance).lengthM = 3;
        int wheel = joint(PhysicsJointComponent.TYPE_WHEEL, a, b);
        world.getMapper(PhysicsWheelJointComponent.class).create(wheel).frequencyHz = 4;
        int friction = joint(PhysicsJointComponent.TYPE_FRICTION, a, b);
        world.getMapper(PhysicsFrictionJointComponent.class).create(friction).maxForce = 5;
        int weld = joint(PhysicsJointComponent.TYPE_WELD, a, b);
        world.getMapper(PhysicsWeldJointComponent.class).create(weld).referenceAngleRad = 6;
        int motor = joint(PhysicsJointComponent.TYPE_MOTOR, a, b);
        world.getMapper(PhysicsMotorJointComponent.class).create(motor).angularOffsetRad = 7;
        int pulley = joint(PhysicsJointComponent.TYPE_PULLEY, a, b);
        world.getMapper(PhysicsPulleyJointComponent.class).create(pulley).lengthAM = 8;
        int gear = joint(PhysicsJointComponent.TYPE_GEAR, a, b);
        var link = world.getMapper(PhysicsGearJointComponent.class).create(gear);
        link.joint1Eid = revolute;
        link.joint2Eid = prismatic;
        link.ratio = 9;
        var history = context.historyManager();
        long binding = history.historyIds().ensureForEntity(revolute);
        world.process();
        int next = context.sceneMeta().nextEntityStableId;
        var byType = new LinkedHashMap<String, Map<?, ?>>();
        for (int i = 0; i < 9; i++) {
            var row = first(physics("joints", null, null, null, i), "joints");
            byType.put((String) row.get("type"), row);
            assertEquals(row, first(physics("joints", null, null, (String) row.get("jointRef"), 0), "joints"));
        }
        assertEquals(1f, byType.get("REVOLUTE").get("maxMotorTorque"));
        assertEquals(2f, byType.get("PRISMATIC").get("motorSpeedMps"));
        assertEquals(3f, byType.get("DISTANCE").get("lengthM"));
        assertEquals(4f, byType.get("WHEEL").get("frequencyHz"));
        assertEquals(5f, byType.get("FRICTION").get("maxForce"));
        assertEquals(6f, byType.get("WELD").get("referenceAngleRad"));
        assertEquals(7f, byType.get("MOTOR").get("angularOffsetRad"));
        assertEquals(8f, byType.get("PULLEY").get("lengthAM"));
        assertEquals(9f, byType.get("GEAR").get("ratio"));
        String source = (String) byType.get("REVOLUTE").get("jointRef");
        assertEquals(source, byType.get("GEAR").get("joint1Ref"));
        assertEquals(byType.get("PRISMATIC").get("jointRef"), byType.get("GEAR").get("joint2Ref"));
        assertEquals(next, context.sceneMeta().nextEntityStableId);
        assertEquals(-1L, history.historyIds().historyIdOfEntity(gear));
        assertEquals(binding, history.historyIds().historyIdOfEntity(revolute));
        assertEquals(0, history.getMutationRevision());
        assertFalse(world.getMapper(PixscapeIdentityComponent.class).has(revolute));
        history.historyIds().unbindEntity(revolute);
        assertThrows(Failure.class, () -> physics("joints", null, null, source, 0));
        history.resetAfterIrreversibleChange();
        String other = (String) byType.get("PRISMATIC").get("jointRef");
        assertThrows(Failure.class, () -> physics("joints", null, null, other, 0));
        assertThrows(Failure.class, () -> physics("joints", null, null, null, 1));
    }

    private Map<String, Object> configure(long revision, Float ppm, String ref) {
        return studio.configureScenePhysics(edit.sceneRef(), revision, "enable", 2f, -3f, ppm, ref == null, ref);
    }

    private String propose() {
        return (String) configure(0, 64f, null).get("previewRef");
    }

    @Test
    public void scenePhysicsProposalIsUniqueSessionBoundAndRevalidatedBeforeMutation() {
        try (var nativeScene = new ScenePhysicsFixture(context.world(), context.sceneMeta(), context.historyManager())) {
            context.bindScenePhysics(nativeScene);
            var other = new StudioAutomation(documents, ctx -> true, () -> null, () -> false, null);
            var otherRef = other.scene(page).sceneRef();
            String old = propose();
            assertEquals("PREVIEW_REQUIRED", assertThrows(Failure.class, () -> other.configureScenePhysics(
                    otherRef, 0, "enable", 2f, -3f, 64f, false, old)).getMessage());
            assertNotEquals(old, propose());
            assertEquals("PREVIEW_REQUIRED", assertThrows(Failure.class, () -> configure(0, 64f, old)).getMessage());
            String changed = propose();
            assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class, () -> configure(0, 50f, changed)).getMessage());
            assertThrows(Failure.class, () -> configure(0, 64f, changed));
            String drift = propose();
            context.sceneMeta().gravityX = 1;
            assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class, () -> configure(0, 64f, drift)).getMessage());
            String untracked = propose();
            int id = context.world().create();
            var mapper = context.world().getMapper(PhysicsShapesComponent.class);
            mapper.create(id);
            assertEquals("PHYSICS_DATA_PRESENT", assertThrows(Failure.class, () -> configure(0, 64f, untracked)).getMessage());
            mapper.remove(id);
            assertThrows(Failure.class, () -> configure(0, 64f, untracked));
            assertNull(nativeScene.nativeWorld());
            assertEquals(0, context.historyManager().getMutationRevision());
            String latest = propose();
            assertEquals(false, physics("scene", null, null, null, 0).get("physicsEnabled"));
            var applied = configure(0, 64f, latest);
            assertEquals(true, applied.get("changed"));
            assertThrows(Failure.class, () -> configure(1, 64f, latest));
            String token = (String) applied.get("undoToken");
            var noChange = studio.configureScenePhysics(edit.sceneRef(), 1, "update", 2f, -3f, 64f, true, null);
            assertFalse(noChange.containsKey("undoToken"));
            assertFalse(noChange.containsKey("previewRef"));
            assertEquals(false, noChange.get("wouldChange"));
            mapper.create(id);
            assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () -> studio.undo(edit.sceneRef(), 1, token)).getMessage());
            assertTrue(context.sceneMeta().physicsEnabled);
            assertEquals(1, context.historyManager().getCursor());
            mapper.remove(id);
            assertEquals(new StudioAutomation.SceneUndone(edit.sceneRef(), true, 2), studio.undo(edit.sceneRef(), 1, token));
            assertEquals(1f, context.sceneMeta().gravityX, 0);
            assertNull(nativeScene.nativeWorld());
            assertTrue(context.historyManager().canRedo());
        }
    }

    @Test
    public void scenePhysicsConfirmationCannotCrossTwoSameNamedDocumentsOrAnAssetTab() {
        var other = new SceneEditorContext("other", new StudioEditingModeService());
        var asset = new SceneEditorContext(null, new StudioEditingModeService(),
                games.pixscape.studio.document.EditorDocumentType.GAME_OBJECT);
        var second = new SceneMeta("Scene", "other.json");
        second.pixelsPerMeter = 50;
        other.initializeWorld(new World(), new TiledAllocatorService(), second);
        var original = documents.activeDocument();
        try (var a = new ScenePhysicsFixture(context.world(), context.sceneMeta(), context.historyManager());
             var b = new ScenePhysicsFixture(other.world(), second, other.historyManager())) {
            context.bindScenePhysics(a);
            other.bindScenePhysics(b);
            String preview = propose();
            context.detached();
            documents.openScene("other", "Scene", other);
            other.attached();
            assertThrows(Failure.class, () -> configure(0, 64f, preview));
            var next = studio.scene(page).sceneRef();
            assertEquals(50f, studio.inspectPhysics(new Read(next, null), "scene", null, null, null, page)
                    .get("pixelsPerMeter"));
            other.detached();
            documents.openGameObject(new games.pixscape.studio.document.GameObjectEditorDocument(
                    "enemy", "Scene", new com.badlogic.gdx.files.FileHandle("enemy.json"), asset, 1));
            assertEquals("NO_ACTIVE_SCENE", assertThrows(Failure.class, () -> configure(0, 64f, preview)).getMessage());
            assertEquals("NO_ACTIVE_SCENE", assertThrows(Failure.class, () -> studio.beginGameObjectRead(
                    new Read(edit.sceneRef(), null), "hierarchy", null, null, page)).getMessage());
            documents.activate(original.key());
            context.attached();
            assertThrows(Failure.class, () -> configure(0, 64f, preview));
            assertEquals(100f, context.sceneMeta().pixelsPerMeter, 0);
            assertEquals(50f, second.pixelsPerMeter, 0);
            assertNull(a.nativeWorld());
            assertNull(b.nativeWorld());
        } finally {
            other.dispose();
            asset.dispose();
        }
    }

    private ScenePhysicsFixture bodyScene() {
        var meta = context.sceneMeta();
        meta.physicsEnabled = true;
        var binding = new ScenePhysicsFixture(context.world(), meta, context.historyManager());
        var physics = new games.pixscape.runtime.service.PhysicsService(context.world(),
                (games.pixscape.runtime.service.Box2dWorldService) binding.nativeWorld(), meta);
        context.bindScenePhysics(binding, physics);
        return binding;
    }

    private Map<String, Object> bodyRequest(String ref, String action) {
        var request = new LinkedHashMap<String, Object>();
        request.put("sceneRef", edit.sceneRef());
        request.put("entityRef", ref);
        request.put("expectedRevision", context.historyManager().getMutationRevision());
        request.put("action", action);
        return request;
    }

    private Map<String, Object> confirmBody(Map<String, Object> request) {
        var preview = studio.editPhysicsBody(request);
        var apply = new LinkedHashMap<>(request);
        apply.put("previewOnly", false);
        apply.put("previewRef", preview.get("previewRef"));
        return studio.editPhysicsBody(apply);
    }

    @Test
    public void bodyEditsAreStrictAndBoundedBeforeHistoryOrConfirmation() {
        try (var ignored = bodyScene()) {
            int id = item("Mage", EntityKind.ANIMATION, 0);
            String ref = reference("Mage");
            var add = bodyRequest(ref, "add");
            add.put("patch", Map.of("bullet", true));
            assertThrows(Failure.class, () -> studio.editPhysicsBody(add));
            add.remove("patch");
            var done = confirmBody(add);
            var update = bodyRequest(ref, "update");
            for (Map<?, ?> patch : List.of(Map.of(), Map.of("awake", false), Map.of("type", 2),
                    Map.of("bullet", 1), Map.of("angularDamping", -1), Map.of("linearDamping", Double.NaN),
                    Map.of("gravityScale", Double.POSITIVE_INFINITY), Map.of("gravityScale", 1e-60),
                    Map.of("gravityScale", new java.math.BigDecimal("1e-400")))) {
                update.put("patch", patch);
                assertThrows(Failure.class, () -> studio.editPhysicsBody(update));
            }
            update.put("patch", Map.of("gravityScale", 1));
            assertEquals(false, studio.editPhysicsBody(update).get("wouldChange"));
            var shapes = context.world().getMapper(PhysicsShapesComponent.class).get(id).shapes;
            var allocator = new PhysicsShapeIdAllocator(context.sceneMeta());
            for (int i = 1; i < 100; i++) {
                shapes.add(games.pixscape.runtime.service.PhysicsService.createDefaultShape(allocator.allocateNewPhysicsShapeId()));
            }
            update.put("patch", Map.of("bullet", true));
            var preview = studio.editPhysicsBody(update);
            var impact = (Map<?, ?>) preview.get("impact");
            assertEquals(100, ((List<?>) impact.get("shapeRefs")).size());
            shapes.add(games.pixscape.runtime.service.PhysicsService.createDefaultShape(allocator.allocateNewPhysicsShapeId()));
            assertEquals("DATA_LIMIT", assertThrows(Failure.class, () -> studio.editPhysicsBody(update)).getMessage());
            assertEquals(1, context.historyManager().getMutationRevision());
            assertEquals("UNDO_CONFLICT", assertThrows(Failure.class,
                    () -> studio.undo(edit.sceneRef(), 1, (String) done.get("undoToken"))).getMessage());
        }
    }

    @Test
    public void bodyConfirmationCannotSurviveSameNamedDocumentsOrAnAssetTab() {
        var original = documents.activeDocument();
        var other = new SceneEditorContext("other", new StudioEditingModeService());
        var asset = new SceneEditorContext(null, new StudioEditingModeService(),
                games.pixscape.studio.document.EditorDocumentType.GAME_OBJECT);
        other.initializeWorld(new World(), new TiledAllocatorService(), new SceneMeta("Scene", "other.json"));
        try (var ignored = bodyScene()) {
            int id = item("Mage", EntityKind.ANIMATION, 0);
            var request = bodyRequest(reference("Mage"), "add");
            var preview = studio.editPhysicsBody(request);
            request.put("previewOnly", false);
            request.put("previewRef", preview.get("previewRef"));
            context.detached();
            documents.openScene("other", "Scene", other);
            other.attached();
            assertThrows(Failure.class, () -> studio.editPhysicsBody(request));
            other.detached();
            documents.openGameObject(new games.pixscape.studio.document.GameObjectEditorDocument(
                    "enemy", "Scene", new com.badlogic.gdx.files.FileHandle("enemy.json"), asset, 1));
            assertEquals("NO_ACTIVE_SCENE", assertThrows(Failure.class, () -> studio.editPhysicsBody(request)).getMessage());
            documents.activate(original.key());
            context.attached();
            assertThrows(Failure.class, () -> studio.editPhysicsBody(request));
            assertFalse(context.world().getMapper(PhysicsBodyComponent.class).has(id));
            assertEquals(0, context.historyManager().getMutationRevision());
        } finally {
            other.dispose();
            asset.dispose();
        }
    }

    @Test
    public void removalBindsTheExactA2ShapeEvenWhenCountAndRevisionAreUnchanged() {
        try (var ignored = bodyScene()) {
            int id = item("Mage", EntityKind.ANIMATION, 0);
            String ref = reference("Mage");
            confirmBody(bodyRequest(ref, "add"));
            var request = bodyRequest(ref, "remove");
            request.put("type", "STATIC");
            assertThrows(Failure.class, () -> studio.editPhysicsBody(request));
            request.remove("type");
            var read = new Read(edit.sceneRef(), null);
            var shape = first(studio.inspectPhysics(read, "shapes", ref, null, null, page), "shapes");
            var preview = studio.editPhysicsBody(request);
            var impact = (Map<?, ?>) preview.get("impact");
            assertEquals(List.of(shape.get("shapeRef")), impact.get("removedShapeRefs"));
            assertEquals(List.of(), impact.get("removedJointRefs"));
            var shapes = context.world().getMapper(PhysicsShapesComponent.class).get(id).shapes;
            shapes.set(0, shapes.first().copy());
            var stale = new LinkedHashMap<>(request);
            stale.put("previewOnly", false);
            stale.put("previewRef", preview.get("previewRef"));
            assertEquals("IMPACT_MISMATCH", assertThrows(Failure.class, () -> studio.editPhysicsBody(stale)).getMessage());
            var removed = confirmBody(request);
            assertEquals("BODY_REQUIRED", assertThrows(Failure.class,
                    () -> studio.inspectPhysics(read, "bodies", ref, null, null, page)).getMessage());
            var result = studio.undo(edit.sceneRef(), 2, (String) removed.get("undoToken"));
            assertEquals(new StudioAutomation.Undone(ref, true, null, 3), result);
            var restored = first(studio.inspectPhysics(read, "shapes", ref, null, null, page), "shapes");
            assertNotEquals(shape.get("shapeRef"), restored.get("shapeRef"));
            assertEquals("INVALID_REFERENCE", assertThrows(Failure.class, () -> studio.inspectPhysics(
                    read, "shapes", ref, (String) shape.get("shapeRef"), null, page)).getMessage());
        }
    }

    private int tileLayer(String name, int map) {
        var world = context.world();
        var ids = context.identityRegistry();
        int id = world.create();
        world.getMapper(EntityIndexComponent.class).create(id);
        var pose = world.getMapper(TransformComponent.class).create(id);
        pose.x = 13;
        pose.y = -7;
        pose.refreshCaches();
        var t = world.getMapper(TiledLayerComponent.class).create(id);
        t.originX = pose.x;
        t.originY = pose.y;
        t.projection = world.getMapper(TiledMapComponent.class).get(map).projection;
        t.tileWidth = 32;
        t.tileHeight = 16;
        t.mapWidthCells = 512;
        t.mapHeightCells = 256;
        t.chunkSize = 16;
        t.data = t.createLayerData();
        TiledMapHierarchy.attachLayer(world, ids, map, id, TiledMapLayerComponent.Kind.TILE, 0);
        ids.setName(id, name);
        world.process();
        return id;
    }

    private int tiledMap(String name, TiledProjection projection) {
        return TiledMapHierarchy.createMap(context.world(), context.identityRegistry(), name,
                0, 0, projection, 32, 16, 512, 256);
    }

    private Map<String, Object> tiled(String ref, String view, Map<?, ?> rect, String volume, int offset, int limit) {
        return studio.inspectTiledSpatial(new Read(edit.sceneRef(), null), ref, view, rect, volume, new Page(offset, limit));
    }

    @Test
    public void tiledCellsReadNativeValuesAcrossChunksWithoutPublishingOrSelecting() {
        for (var projection : TiledProjection.values()) {
            int root = tiledMap("Map", projection);
            int id = tileLayer(projection.name(), root);
            var component = context.world().getMapper(TiledLayerComponent.class).get(id);
            var data = component.data;
            component.defaultTileAltitude = data.defaultTileAltitude = 12;
            component.defaultTileHeight = data.defaultTileHeight = 16;
            data.setTile(15, 2, 1, (byte) 1);
            data.setTileSpatialOverride(15, 2, 0, 0, 0);
            data.setTile(16, 2, 2);
            String ref = reference(projection.name());
            var history = context.historyManager();
            var binding = history.historyIds().historyIdOfEntity(id);
            var window = Map.of("x", 15, "y", 2, "width", 101, "height", 1);
            var result = tiled(ref, "cells", window, null, 0, 100);
            assertEquals(100, result.get("nextOffset"));
            var cells = (List<?>) result.get("cells");
            assertEquals(100, cells.size());
            var left = (Map<?, ?>) cells.getFirst();
            assertEquals(true, left.get("occupied"));
            assertEquals(true, left.get("override"));
            assertEquals(0f, left.get("altitude"));
            assertEquals(0f, left.get("height"));
            assertEquals(1, left.get("transformFlags"));
            assertEquals(0, left.get("spatialFlags"));
            var right = (Map<?, ?>) cells.get(1);
            assertEquals(12f, right.get("altitude"));
            assertEquals(16f, right.get("height"));
            assertEquals(false, right.get("override"));
            float[] corners = new float[8];
            data.tileToCellVertices(16, 2, corners);
            assertEquals(new Position(corners[0], corners[1]), ((List<?>) right.get("vertices")).getFirst());
            var last = tiled(ref, "cells", window, null, 100, 1);
            assertEquals(false, first(last, "cells").get("occupied"));
            assertFalse(last.containsKey("nextOffset"));
            data.setTile(17, 2, 1);
            assertEquals("RESTART_PAGINATION", assertThrows(Failure.class,
                    () -> tiled(ref, "cells", window, null, 100, 1)).getMessage());
            assertEquals(binding, history.historyIds().historyIdOfEntity(id));
            assertEquals(0, history.getMutationRevision());
            assertTrue(context.selectionService().getSelectionSnapshot().isEmpty());
            assertFalse(context.world().getMapper(SpatialBlocksComponent.class).has(id));
        }
    }

    @Test
    public void tiledInspectionRejectsInvalidWindowsKindsAndPendingPublication() {
        int root = tiledMap("Atlas", TiledProjection.ORTHO);
        int id = tileLayer("Floor", root);
        String ref = reference("Floor");
        String parent = reference("Atlas");
        assertThrows(Failure.class, () -> tiled(parent, "summary", null, null, 0, 1));
        assertThrows(Failure.class, () -> tiled(edit.layerRef(), "summary", null, null, 0, 1));
        assertThrows(Failure.class, () -> tiled(ref, "cells", null, null, 0, 1));
        assertThrows(Failure.class, () -> tiled(ref, "summary", Map.of(), null, 0, 1));
        assertThrows(Failure.class, () -> tiled(ref, "volumes", null, "wrong", 0, 1));
        assertThrows(Failure.class, () -> tiled(ref, "volumes", null, null, 0, 101));
        for (int x : new int[]{-1, 511, Integer.MAX_VALUE}) {
            assertThrows(Failure.class, () -> tiled(ref, "cells", Map.of("x", x, "y", 0,
                    "width", 2, "height", 1), null, 0, 1));
        }
        assertEquals("DATA_LIMIT", assertThrows(Failure.class, () -> tiled(ref, "cells", Map.of("x", 0,
                "y", 0, "width", 512, "height", 256), null, 0, 1)).getMessage());
        context.layerService().setLayerLocked(context.layerService().getFirstLayerEntity(), true);
        assertEquals(true, tiled(ref, "summary", null, null, 0, 1).get("locked"));
        var data = context.world().getMapper(TiledLayerComponent.class).get(id).data;
        data.beginAtomicMutation();
        assertEquals("BUSY", assertThrows(Failure.class, () -> tiled(ref, "summary", null, null, 0, 1)).getMessage());
        data.rollbackAtomicMutation();
        context.world().getMapper(TransformComponent.class).get(root).x++;
        assertEquals("BUSY", assertThrows(Failure.class, () -> tiled(ref, "summary", null, null, 0, 1)).getMessage());
    }

    @Test
    public void tiledVolumesAreLocalStableAndExpireWithThePublishedCollection() {
        int map = tiledMap("Map", TiledProjection.ISO);
        int a = tileLayer("North", map);
        int b = tileLayer("South", map);
        var blocks = context.world().getMapper(SpatialBlocksComponent.class);
        for (int id : new int[]{a, b}) {
            var owner = blocks.create(id);
            var wall = new SpatialBlockData();
            wall.id = owner.allocateNextSpatialBlockId();
            wall.structureId = wall.id;
            wall.width = 3.25f;
            wall.depth = 1;
            for (int x = 0; x < 100; x++) {
                wall.addLinkedTileRef(x, 0, 1);
            }
            owner.blocks.add(wall);
        }
        String north = reference("North");
        String south = reference("South");
        var list = tiled(north, "volumes", null, null, 0, 1);
        String volume = (String) first(list, "volumes").get("volumeRef");
        assertEquals(list, tiled(north, "volumes", null, null, 0, 1));
        assertNotEquals(volume, first(tiled(south, "volumes", null, null, 0, 1), "volumes").get("volumeRef"));
        assertThrows(Failure.class, () -> tiled(south, "volumes", null, volume, 0, 1));
        var details = tiled(north, "volumes", null, volume, 0, 100);
        assertEquals(101, details.get("total"));
        assertEquals("member", first(tiled(north, "volumes", null, volume, 100, 1), "details").get("kind"));
        blocks.get(a).blocks.set(0, blocks.get(a).blocks.first().copy());
        blocks.get(a).revision++;
        assertThrows(Failure.class, () -> tiled(north, "volumes", null, volume, 0, 1));
        assertNotEquals(volume, first(tiled(north, "volumes", null, null, 0, 1), "volumes").get("volumeRef"));
        blocks.remove(a);
        context.world().process();
        assertEquals(0, tiled(north, "volumes", null, null, 0, 1).get("total"));
    }

    private int spatialActor(String name) {
        int id = item(name, EntityKind.SPRITE, 0);
        var world = context.world();
        world.getMapper(LayerComponent.class).get(context.layerService().getFirstLayerEntity()).spatialEnabled = true;
        world.getMapper(SpatialFootprintComponent.class).create(id).radiusPx = 40;
        world.getMapper(TextureRegionComponent.class).create(id);
        var size = world.getMapper(DimensionsComponent.class).create(id);
        size.width = 160;
        size.height = 96;
        var rectangles = new ActorSpatialRectangles();
        rectangles.staticRectangle = new ActorSpatialRectangleData();
        world.getMapper(SpatialRepresentationComponent.class).create(id).rectangles = rectangles;
        return id;
    }

    @Test
    public void spatialOwnerIsExplicitAndAGroupUsesOneRevisionAndOneUndo() {
        var world = context.world();
        int mage = spatialActor("Mage");
        int staff = spatialActor("Staff");
        world.getMapper(GameObjectComponent.class).create(mage);
        world.getMapper(SpatialFootprintComponent.class).remove(staff);
        world.getMapper(GameObjectMemberComponent.class).create(staff).parentStableId = context.identityRegistry().getStableId(mage);
        var circle = world.getMapper(SpatialFootprintComponent.class).get(mage);
        var owner = reference("Mage");
        var child = reference("Staff");
        var inherited = spatial(child);
        assertEquals(owner, inherited.get("ownerRef"));
        assertEquals(true, inherited.get("inherited"));
        assertEquals(false, spatial(owner).get("inherited"));
        assertEquals("READ_ONLY", descriptor(child, SpatialActorProperties.RADIUS).get("reason"));
        assertEquals("OWNER_PROJECTED_PIXELS", descriptor(child, SpatialActorProperties.PIVOT_X).get("unit"));
        var radius = Map.of(SpatialActorProperties.RADIUS, 32);
        var pivot = Map.of(SpatialActorProperties.PIVOT_X, 8);
        assertEquals("READ_ONLY", assertThrows(Failure.class, () -> spatialEdit(child, inherited, radius)).getMessage());
        assertEquals("STALE_SPATIAL", assertThrows(Failure.class, () -> spatialEdit(owner, inherited, radius)).getMessage());
        assertEquals("SPATIAL_BINDING_REQUIRED", assertThrows(Failure.class, () -> write(child, pivot)).getMessage());
        var first = spatialEdit(owner, spatial(owner), radius);
        assertEquals(1L, first.get("revision"));
        assertEquals(32, circle.radiusPx, 0);
        var change = spatialEdit(child, inherited, Map.of(SpatialActorProperties.WIDTH, 80, SpatialActorProperties.HEIGHT, 72,
                SpatialActorProperties.X, 16, SpatialActorProperties.Y, 12, SpatialActorProperties.PIVOT_X, 8,
                SpatialActorProperties.PIVOT_Y, -6));
        assertEquals(2L, change.get("revision"));
        var representation = world.getMapper(SpatialRepresentationComponent.class).get(staff);
        var visual = representation.rectangles.staticRectangle;
        assertArrayEquals(new float[]{.5f, .75f, .1f, .125f, 8, -6},
                new float[]{visual.width, visual.height, visual.x, visual.y, visual.pivotX, visual.pivotY}, 0);
        var noChange = spatialEdit(child, inherited, pivot);
        assertEquals(false, noChange.get("changed"));
        assertFalse(noChange.containsKey("undoToken"));
        String token = (String) change.get("undoToken");
        int layer = context.layerService().getFirstLayerEntity();
        context.layerService().setLayerLocked(layer, true);
        assertEquals("LAYER_LOCKED", descriptor(child, SpatialActorProperties.PIVOT_X).get("reason"));
        assertEquals("LAYER_LOCKED", assertThrows(Failure.class, () -> spatialEdit(child, inherited, pivot)).getMessage());
        context.layerService().setLayerLocked(layer, false);
        world.getMapper(SpatialFootprintComponent.class).create(staff).radiusPx = 32;
        world.process();
        assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () -> studio.undo(edit.sceneRef(), 2, token)).getMessage());
        world.getMapper(SpatialFootprintComponent.class).remove(staff);
        world.process();
        studio.undo(edit.sceneRef(), 2, token);
        assertEquals(0, representation.rectangles.staticRectangle.pivotX, 0);
        assertEquals(32, circle.radiusPx, 0);
        context.historyManager().undo();
        assertEquals(40, circle.radiusPx, 0);
        assertEquals(0, context.selectionService().getSelectionSnapshot().size);
    }

    @Test
    public void spatialClipFallbackAndUndoRequireTheSameSourceIncludingOtherClips() {
        int id = spatialActor("wizard");
        var world = context.world();
        var representation = world.getMapper(SpatialRepresentationComponent.class).get(id);
        var animation = world.getMapper(AnimationComponent.class).create(id);
        world.getMapper(AssetRefComponent.class).create(id).assetId = 7;
        animation.currentClip = "walk";
        representation.rectangles.put(7, "idle", new ActorSpatialRectangleData());
        representation.rectangles.bindInitial(7, "idle");
        var size = world.getMapper(DimensionsComponent.class).get(id);
        var ref = reference("wizard");
        var read = spatial(ref);
        assertEquals("reference", read.get("provenance"));
        assertEquals("walk", read.get("clip"));
        var pivot = Map.of(SpatialActorProperties.PIVOT_X, 8);
        animation.currentClip = "run";
        assertEquals("STALE_SPATIAL", assertThrows(Failure.class, () -> spatialEdit(ref, read, pivot)).getMessage());
        animation.currentClip = "walk";
        size.width = 240;
        assertEquals("STALE_SPATIAL", assertThrows(Failure.class, () -> spatialEdit(ref, read, pivot)).getMessage());
        var resized = spatial(ref);
        assertNotEquals(read.get("binding"), resized.get("binding"));
        assertEquals(false, spatialEdit(ref, resized, Map.of(SpatialActorProperties.WIDTH, 240)).get("changed"));
        assertNull(representation.rectangles.get(7, "walk"));
        String token = (String) spatialEdit(ref, resized, pivot).get("undoToken");
        assertEquals("exact", spatial(ref).get("provenance"));
        assertEquals("STALE_SPATIAL", assertThrows(Failure.class, () -> spatialEdit(ref, resized, pivot)).getMessage());
        var idle = representation.rectangles.get(7, "idle");
        idle.pivotY = 2;
        assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () -> studio.undo(edit.sceneRef(), 1, token)).getMessage());
        idle.pivotY = 0;
        animation.currentClip = "other";
        assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () -> studio.undo(edit.sceneRef(), 1, token)).getMessage());
        animation.currentClip = "walk";
        studio.undo(edit.sceneRef(), 1, token);
        assertNull(representation.rectangles.get(7, "walk"));
        assertEquals("reference", spatial(ref).get("provenance"));
        context.historyManager().redo();
        assertEquals(8, representation.rectangles.get(7, "walk").pivotX, 0);
    }

    @Test
    public void spatialRejectionsAreAtomicAndPostMutationFailureIsUncertain() {
        int id = spatialActor("source");
        var ref = reference("source");
        var read = spatial(ref);
        var visual = context.world().getMapper(SpatialRepresentationComponent.class).get(id).rectangles.staticRectangle;
        context.markSaved();
        for (double invalid : new double[]{0, -1, 1e-60, 1e80}) {
            var values = new LinkedHashMap<String, Number>();
            values.put(SpatialActorProperties.PIVOT_X, 8);
            values.put(SpatialActorProperties.HEIGHT, invalid);
            assertEquals("INVALID_VALUE", assertThrows(Failure.class, () -> spatialEdit(ref, read, values)).getMessage());
        }
        assertEquals("INCOMPATIBLE_GROUP", assertThrows(Failure.class, () -> spatialEdit(ref, read,
                Map.of(SpatialActorProperties.PIVOT_X, 8, SpatialActorProperties.RADIUS, 16))).getMessage());
        assertEquals("UNKNOWN_PROPERTY", assertThrows(Failure.class, () -> new SceneProperties().decode(
                Map.of(SpatialActorProperties.WIDTH, 80))).getMessage());
        assertEquals(read, spatial(ref));
        assertEquals(0, visual.pivotX, 0);
        assertEquals(0, context.historyManager().getMutationRevision());
        assertFalse(context.isDirty());
        context.setDirtyStateListener(() -> {
            throw new IllegalStateException("Observer failed");
        });
        try {
            assertEquals("OUTCOME_UNKNOWN", assertThrows(Failure.class, () -> spatialEdit(ref, read,
                    Map.of(SpatialActorProperties.PIVOT_X, 8))).getMessage());
            assertEquals(1, context.historyManager().getCursor());
        } finally {
            context.setDirtyStateListener(null);
        }
        context.historyManager().undo();
        assertFalse(context.isDirty());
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

    private AnimationComponent actor(String name, int asset) {
        int id = item(name, EntityKind.ANIMATION, 0);
        context.world().getMapper(AssetRefComponent.class).create(id).assetId = asset;
        var animation = context.world().getMapper(AnimationComponent.class).create(id);
        animation.reference = new AnimationReference(64, 80, 31, 57);
        animation.currentClip = "idle";
        animation.fps = 8;
        animation.frame = 1;
        animation.stateTime = .125;
        animation.animationAssetIds.add(asset);
        return animation;
    }

    private AnimationAssetMeta animation(int id, String path) {
        var meta = new AnimationAssetMeta(id, path, "orig/animations/" + path, AssetMeta.AssetScope.USER);
        meta.frameCount = 4;
        meta.fps = 12;
        meta.clips.put("wave", new AnimationClipMeta(2, 3));
        meta.clips.put("idle", new AnimationClipMeta(0, 1));
        meta.currentClip = "idle";
        return meta;
    }

    @Test
    public void animationDiscoveryAndClipEditsLeaveTheOtherActorAndAssetUntouched() {
        var shared = animation(17, "shared");
        var first = actor("first", 17);
        var second = actor("second", 17);
        var refresh = new java.util.ArrayList<Integer>();
        context.entityProperties().bindAnimationAssets(id -> shared, refresh::add);
        var ref = reference("first");
        var choices = (List<?>) descriptor(ref, "animation.clip").get("choices");
        assertEquals(List.of("idle", "wave"), choices.stream().map(c -> ((Map<?, ?>) c).get("value")).toList());
        assertEquals("READ_ONLY", descriptor(ref, "animation.nativeWidth").get("reason"));
        assertTrue(refresh.isEmpty());
        assertEquals(0, context.selectionService().getSelectionSnapshot().size);
        assertEquals(false, write(ref, Map.of("animation.clip", "idle")).get("changed"));
        assertEquals(.125, first.stateTime, 0);
        assertEquals(1, first.frame);
        var change = write(ref, Map.of("animation.clip", "wave"));
        assertEquals(0, first.stateTime, 0);
        assertEquals(-1, first.frame);
        assertEquals(1, refresh.size());
        assertEquals("idle", second.currentClip);
        assertEquals(.125, second.stateTime, 0);
        assertEquals("idle", shared.currentClip);
        assertEquals(12, shared.fps, 0);
        assertEquals(8, first.fps, 0);
        assertFalse(write(ref, Map.of("animation.clip", "wave")).containsKey("undoToken"));
        var removed = shared.clips.remove("wave");
        assertThrows(Failure.class, () -> write(ref, Map.of("animation.clip", "wave")));
        shared.clips.put("wave", removed);
        shared.clips.remove("idle");
        assertEquals("INVALID_CHOICE", assertThrows(Failure.class,
                () -> write(ref, Map.of("animation.clip", "idle"))).getMessage());
        shared.clips.put("idle", new AnimationClipMeta(0, 1));
        studio.undo(edit.sceneRef(), 1, (String) change.get("undoToken"));
        assertEquals(.125, first.stateTime, 0);
        assertEquals(1, first.frame);
        assertFalse(context.isDirty());
        context.historyManager().redo();
        assertEquals(3, refresh.size());
        assertEquals("wave", first.currentClip);
    }

    @Test
    public void animationHandlesDistinguishDuplicateLabelsAndRecheckMembershipAndPublication() {
        var assets = new java.util.HashMap<Integer, AnimationAssetMeta>();
        assets.put(17, animation(17, "a/scout"));
        var next = animation(31, "b/scout");
        next.currentClip = "wave";
        assets.put(31, next);
        var a = actor("one", 17);
        a.animationAssetIds.add(31);
        actor("two", 17);
        context.entityProperties().bindAnimationAssets(assets::get, ignored -> { });
        var ref = reference("one");
        String other = reference("two");
        String key = "animation.asset";
        var options = (List<?>) descriptor(ref, key).get("choices");
        var first = (Map<?, ?>) options.getFirst();
        var second = (Map<?, ?>) options.getLast();
        assertEquals("scout", first.get("label"));
        assertEquals(first.get("label"), second.get("label"));
        assertNotEquals(first.get("value"), second.get("value"));
        var token = (String) second.get("value");
        assertThrows(Failure.class, () -> write(other, Map.of(key, token)));
        assertThrows(Failure.class, () -> write(ref, Map.of(key, 31)));
        assertThrows(Failure.class, () -> write(ref, Map.of(key, "31")));
        assets.remove(31);
        assertThrows(Failure.class, () -> write(ref, Map.of(key, token)));
        assets.put(31, next);
        var mixed = new LinkedHashMap<String, Object>();
        mixed.put(key, token);
        mixed.put("animation.clip", "idle");
        assertThrows(Failure.class, () -> write(ref, mixed));
        assertThrows(Failure.class, () -> write(ref, mixed.reversed()));
        assertEquals(0, context.historyManager().getMutationRevision());
        var result = write(ref, Map.of(key, token));
        assertEquals(Map.of(key, token), result.get("after"));
        assertEquals("wave", a.currentClip);
        assertEquals(0, a.stateTime, 0);
        assertEquals(8, a.fps, 0);
        assertArrayEquals(new int[]{17, 31}, a.animationAssetIds.toArray());
        studio.undo(edit.sceneRef(), 1, (String) result.get("undoToken"));
        assertEquals("idle", a.currentClip);
        assertEquals(first.get("value"), descriptor(ref, key).get("value"));
    }

    @Test
    public void supportPairIsAtomicAndDoesNotAuthorClipAnchors() {
        var asset = animation(17, "scout");
        asset.clips.get("idle").anchorX = 12f;
        asset.clips.get("idle").anchorY = 19f;
        var a = actor("scout", 17);
        context.entityProperties().bindAnimationAssets(id -> asset, ignored -> { });
        var ref = reference("scout");
        String x = "animation.supportX", y = "animation.supportY";
        assertThrows(Failure.class, () -> write(ref, Map.of(x, -5, y, Double.NaN)));
        assertThrows(Failure.class, () -> write(ref, Map.of(x, 8, "transform.y", 4)));
        assertEquals(31, a.reference.x, 0);
        var editXY = write(ref, Map.of(y, 41, x, -3.25));
        assertEquals(1, context.historyManager().getCursor());
        assertEquals(41, a.reference.y, 0);
        assertEquals(-3.25, a.reference.x, 0);
        assertEquals(12, asset.clips.get("idle").anchorX, 0);
        assertEquals(19, asset.clips.get("idle").anchorY, 0);
        studio.undo(edit.sceneRef(), 1, (String) editXY.get("undoToken"));
        assertEquals(57, a.reference.y, 0);
        assertEquals(31, a.reference.x, 0);
        assertEquals(false, write(ref, Map.of(x, 31, y, 57)).get("changed"));
        assertTrue(context.historyManager().canRedo());
    }

    @Test
    public void instanceClockRespondsToCadencePauseAndLoopWithoutChangingSharedDefaults() {
        var asset = animation(17, "scout");
        var a = actor("scout", 17);
        context.entityProperties().bindAnimationAssets(id -> asset, ignored -> { });
        var ref = reference("scout");
        assertThrows(Failure.class, () -> write(ref, Map.of("animation.fps", .09)));
        assertThrows(Failure.class, () -> write(ref, Map.of("animation.fps", Double.POSITIVE_INFINITY)));
        assertEquals(1, AnimationGeometry.advance(a, 0, 1, 0));
        var change = write(ref, Map.of("animation.fps", 4));
        assertEquals(0, AnimationGeometry.advance(a, 0, 1, 0));
        assertEquals(1, AnimationGeometry.advance(a, 0, 1, .125f));
        assertEquals(0, AnimationGeometry.advance(a, 0, 1, .25f));
        studio.undo(edit.sceneRef(), 1, (String) change.get("undoToken"));
        assertEquals(8, a.fps, 0);
        assertEquals(12, asset.fps, 0);
        write(ref, Map.of("animation.playing", false));
        double paused = a.stateTime;
        AnimationGeometry.advance(a, 0, 1, 2f);
        assertEquals(paused, a.stateTime, 0);
        write(ref, Map.of("animation.playing", true));
        write(ref, Map.of("animation.loop", false));
        assertEquals(1, AnimationGeometry.advance(a, 0, 1, .125f));
        assertEquals(1, AnimationGeometry.advance(a, 0, 1, .25f));
        write(ref, Map.of("animation.fps", .1));
        assertEquals(.1f, a.fps, 0);
    }

    @Test
    public void tintIsACompleteRgbaValueAndInvalidOrIdenticalValuesPreserveUndo() {
        int id = item("badge", EntityKind.SPRITE, 0);
        context.world().getMapper(RenderMaterialComponent.class).create(id);
        var tint = context.world().getMapper(TintComponent.class).create(id);
        tint.rgba = 0xffffffff;
        String ref = reference("badge");
        String key = "material.tint";
        assertEquals("#FFFFFFFF", descriptor(ref, key).get("value"));
        assertEquals("#RRGGBBAA", descriptor(ref, key).get("domain"));
        var result = write(ref, Map.of(key, "#feab3680"));
        assertEquals(0xfeab3680, tint.rgba);
        assertEquals(Map.of(key, "#FEAB3680"), result.get("after"));
        assertThrows(Failure.class, () -> write(ref, Map.of(key, "#123456")));
        assertThrows(Failure.class, () -> write(ref, Map.of(key, "#FFFFFFFF", "visible", false)));
        assertFalse(write(ref, Map.of(key, "#feab3680")).containsKey("undoToken"));
        studio.undo(edit.sceneRef(), 1, (String) result.get("undoToken"));
        assertEquals(0xffffffff, tint.rgba);
        context.historyManager().redo();
        assertEquals(0xfeab3680, tint.rgba);
    }

    @Test
    public void effectiveRendererChangesBlendChoicesWithoutInvalidatingRedoOnRefusal() {
        int id = item("badge", EntityKind.SPRITE, 0);
        var world = context.world();
        var material = world.getMapper(RenderMaterialComponent.class).create(id);
        material.blendModeId = BlendMode.ALPHA.id;
        String ref = reference("badge");
        String key = "material.blendMode";
        var scene = context.sceneMeta();
        scene.forwardLighting = scene.lightingEnabled = true;
        var result = write(ref, Map.of(key, "ADDITIVE"));
        assertEquals(BlendMode.ADDITIVE.id, material.blendModeId);
        assertEquals(false, write(ref, Map.of(key, "ADDITIVE")).get("changed"));
        studio.undo(edit.sceneRef(), 1, (String) result.get("undoToken"));
        int light = item("source", EntityKind.POINT_LIGHT, 0);
        world.getMapper(games.pixscape.runtime.component.light.PointLightComponent.class).create(light).enabled = true;
        world.process();
        var modes = (List<?>) descriptor(ref, key).get("choices");
        assertFalse(modes.stream().anyMatch(row -> "ADDITIVE".equals(((Map<?, ?>) row).get("value"))));
        assertEquals("BLEND_NOT_ALLOWED", assertThrows(Failure.class,
                () -> write(ref, Map.of(key, "ADDITIVE"))).getMessage());
        assertTrue(scene.forwardLighting);
        assertEquals(BlendMode.ALPHA.id, material.blendModeId);
        assertTrue(context.historyManager().canRedo());
        assertEquals(2, context.historyManager().getMutationRevision());
        assertFalse(context.isDirty());
    }

    @Test
    public void particleEditNeverReissuesConsumedRequestsOrChangesVisibility() {
        int id = item("star", EntityKind.PARTICLE, 0);
        var world = context.world();
        var emitter = world.getMapper(ParticleEmitterComponent.class).create(id);
        world.getMapper(RenderMaterialComponent.class).create(id);
        world.getMapper(TintComponent.class).create(id);
        emitter.ignoreAmbientLighting = false;
        emitter.restartRequested = true;
        String ref = reference("star");
        String key = "particle.ignoreAmbientLighting";
        var result = write(ref, Map.of(key, true));
        assertTrue(emitter.ignoreAmbientLighting);
        emitter.restartRequested = false;
        emitter.paused = true;
        assertThrows(Failure.class, () -> write(ref, Map.of("particle.paused", false)));
        assertThrows(Failure.class, () -> write(ref, Map.of("material.tint", "#FFFFFFFF")));
        assertThrows(Failure.class, () -> write(ref, Map.of(key, "true")));
        studio.undo(edit.sceneRef(), 1, (String) result.get("undoToken"));
        assertFalse(emitter.ignoreAmbientLighting);
        assertTrue(emitter.paused);
        assertFalse(emitter.restartRequested);
        context.historyManager().redo();
        assertTrue(emitter.ignoreAmbientLighting);
        assertTrue(emitter.paused);
        assertFalse(emitter.restartRequested);
        assertTrue(world.getMapper(VisibilityComponent.class).get(id).visible);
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
                        "light.shadowResolution", "light.coneAngleDeg", "light.inclinationDeg", "light.softness",
                        "animation.asset", "animation.clip", "animation.playing", "animation.loop", "animation.fps",
                        "animation.supportX", "animation.supportY", "animation.nativeWidth", "animation.nativeHeight",
                        "material.tint", "material.blendMode", "material.shader", "particle.ignoreAmbientLighting",
                        "spatial.footprint.altitude", "spatial.footprint.radius", "spatial.footprint.offsetX",
                        "spatial.footprint.offsetY", "spatial.visual.width", "spatial.visual.height", "spatial.visual.x",
                        "spatial.visual.y", "spatial.visual.pivotX", "spatial.visual.pivotY"),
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
        assertEquals("NO_ACTIVE_SCENE", assertThrows(Failure.class, () -> studio.beginGameObjectRead(
                new Read(edit.sceneRef(), null), "catalog", null, null, page)).getMessage());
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
