package games.pixscape.studio.automation;

import com.artemis.World;
import com.artemis.WorldConfigurationBuilder;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsDistanceJointComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.physics.PhysicsGeometryData;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.property.PropertySet;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.studio.automation.StudioAutomation.*;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.DeleteEntitiesCommandFactory;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.ops.EditorOps;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class SceneStructureTest {
    private final EditorDocumentManager documents = new EditorDocumentManager();
    private final SceneEditorContext context = new SceneEditorContext("scene", new StudioEditingModeService());
    private final Page page = new Page(0, 100);
    private final Position offset = new Position(224, 0);
    private StudioAutomation studio;
    private World world;
    private HistoryManager history;
    private PhysicsService physics;
    private String scene;
    private String source;
    private String decor;
    private int oak;
    private String ref;

    @Before
    public void open() {
        world = new World(new WorldConfigurationBuilder()
                .with(new DirtyTrackerSystem(32), new GameObjectHierarchySystem(32)).build());
        context.initializeWorld(world, new TiledAllocatorService(), new SceneMeta("Scene", "scene.json"));
        context.layerService().addLayerTop("Main");
        context.layerService().addLayerTop("Decor");
        world.process();
        context.selectionService().setActivelayerId(context.layerService().getLayerEntity(0));
        documents.openScene("scene", "Scene", context);
        context.attached();
        history = context.historyManager();
        physics = new PhysicsService(world, null, context.sceneMeta());
        var graph = new EntityGraphInstantiationService(world, history, context.identityRegistry(), physics,
                () -> context.sceneMeta().physicsEnabled);
        // Keep real graph preparation, deletion, history and undo, without a canvas or asset files.
        var ops = (EditorOps) Proxy.newProxyInstance(EditorOps.class.getClassLoader(), new Class<?>[]{EditorOps.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "prepareDuplicate" -> graph.prepareDuplicate((EntityGraph) args[0], (int) args[1],
                            (float) args[2], (float) args[3]);
                    case "deleteEntities" -> {
                        history.execute(DeleteEntitiesCommandFactory.create(world, history.historyIds(), (IntArray) args[0], null));
                        yield null;
                    }
                    default -> throw new AssertionError(method);
                });
        studio = new StudioAutomation(documents, ctx -> true, () -> ops, () -> {
            history.undo();
            return true;
        }, null);
        oak = create("Oak", 0, 30);
        world.getMapper(TransformComponent.class).get(oak).x = 352;
        world.process();
        var snapshot = studio.scene(page);
        scene = snapshot.sceneRef();
        source = snapshot.activeLayer().layerRef();
        decor = (String) rows(studio.layers(read(), page), "layers").stream()
                .filter(row -> row.get("name").equals("Decor")).findFirst().orElseThrow().get("layerRef");
        ref = lookup("Oak");
    }

    @After
    public void close() {
        context.dispose();
    }

    private Read read() {
        return new Read(scene, history.getMutationRevision());
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> rows(Map<String, Object> output, String name) {
        return (List<Map<String, Object>>) output.get(name);
    }

    private String lookup(String name) {
        world.process();
        var objects = studio.entities(read(), new Filter(null, null, name), page);
        return (String) rows(objects, "entities").getFirst().get("entityRef");
    }

    private int create(String name, int layer, int z) {
        int id = world.create();
        var index = world.getMapper(EntityIndexComponent.class).create(id);
        index.layerIndex = layer;
        index.zIndex = z;
        world.getMapper(EntityMetaComponent.class).create(id).kind = EntityKind.SPRITE;
        world.getMapper(VisibilityComponent.class).create(id).visible = true;
        var pose = world.getMapper(TransformComponent.class).create(id);
        pose.scaleX = pose.scaleY = 1;
        context.identityRegistry().ensureStableId(id);
        context.identityRegistry().setName(id, name);
        return id;
    }

    private void refused(String reason, Runnable action) {
        long revision = history.getMutationRevision();
        int cursor = history.getCursor();
        var selection = studio.selection(read(), page);
        assertEquals(reason, assertThrows(Failure.class, action::run).getMessage());
        assertEquals(revision, history.getMutationRevision());
        assertEquals(cursor, history.getCursor());
        assertEquals(selection, studio.selection(read(), page));
    }

    private Map<?, ?> entity(String key) {
        return (Map<?, ?>) studio.entity(read(), key).get("entity");
    }

    @Test
    public void copyHasIndependentIdentityAndPropertyRightsOnly() {
        var other = lookupAfterCreate("Rock");
        studio.select(scene, 0, List.of(other, ref));
        var selection = studio.selection(read(), page);
        var duplicate = studio.duplicate(scene, ref, 0, offset);
        world.process();
        String copy = (String) duplicate.get("entityRef");
        assertNotEquals(ref, copy);
        assertEquals(source, entity(copy).get("layerRef"));
        assertEquals(new Position(576, 0), entity(copy).get("worldPosition"));
        var after = studio.selection(read(), page);
        assertEquals(selection.get("primaryRef"), after.get("primaryRef"));
        assertEquals(selection.get("entities"), after.get("entities"));
        refused("INVALID_REFERENCE", () -> studio.move(new Edit(scene, source, 1, offset), copy));
        studio.setProperties(scene, copy, 1, Map.of("name", "Only copy"));
        assertEquals("Oak", entity(ref).get("name"));
        refused("UNDO_CONFLICT", () -> studio.undo(scene, 2, (String) duplicate.get("undoToken")));
        history.undo();
        history.undo();
        world.process();
        assertThrows(Failure.class, () -> entity(copy));
        history.redo();
        world.process();
        assertEquals(new Position(576, 0), entity(copy).get("worldPosition"));
    }

    private String lookupAfterCreate(String name) {
        create(name, 0, 80);
        return lookup(name);
    }

    @Test
    public void sameLayerPreservesTokenAndUndoRecoversSparseOrders() {
        int low = create("low", 1, 8);
        int high = create("high", 1, 63);
        int neighbor = create("neighbor", 0, 90);
        world.process();
        var moved = studio.moveToLayer(scene, ref, 0, decor);
        assertEquals(0, moved.get("order"));
        assertEquals(90, world.getMapper(EntityIndexComponent.class).get(neighbor).zIndex);
        assertEquals(63, world.getMapper(EntityIndexComponent.class).get(high).zIndex);
        assertEquals(1, moved.get("previousOrder"));
        assertEquals(moved.get("previousPosition"), moved.get("position"));
        assertEquals(false, studio.moveToLayer(scene, ref, 1, decor).get("changed"));
        refused("STALE_REVISION", () -> studio.moveToLayer(scene, ref, 0, source));
        refused("INVALID_REFERENCE", () -> studio.moveToLayer(scene, ref, 1, ref));
        studio.undo(scene, 1, (String) moved.get("undoToken"));
        var indexes = world.getMapper(EntityIndexComponent.class);
        assertEquals(30, indexes.get(oak).zIndex);
        assertEquals(90, indexes.get(neighbor).zIndex);
        assertEquals(63, indexes.get(high).zIndex);
        assertEquals(8, indexes.get(low).zIndex);
        assertEquals(0, indexes.get(oak).layerIndex);
        context.layerService().setLayerLocked(context.layerService().getLayerEntity(1), true);
        refused("LAYER_LOCKED", () -> studio.moveToLayer(scene, ref, 2, decor));
        context.layerService().setLayerLocked(context.layerService().getLayerEntity(1), false);
        history.redo();
        assertEquals(1, indexes.get(oak).layerIndex);
    }

    @Test
    public void previewIsPureAndOnlyExactConfirmationCanRemoveHierarchy() {
        int child = create("Child", 0, 71);
        world.getMapper(GameObjectComponent.class).create(oak);
        world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId = context.identityRegistry().getStableId(oak);
        var member = lookup("Child");
        var survivor = lookupAfterCreate("survivor");
        studio.select(scene, 0, List.of(ref, survivor));
        long before = history.historyIds().historyIdOfEntity(child);
        refused("MEMBER_REQUIRES_ROOT", () -> studio.duplicate(scene, member, 0, offset));
        refused("PREVIEW_REQUIRED", () -> studio.delete(scene, ref, 0, false, List.of(ref, member)));
        var preview = studio.delete(scene, ref, 0, true, null);
        assertEquals(2, preview.get("affectedCount"));
        assertFalse(preview.containsKey("undoToken"));
        assertEquals(before, history.historyIds().historyIdOfEntity(child));
        refused("PREVIEW_REQUIRED", () -> studio.delete(scene, ref, 0, false, null));
        refused("IMPACT_MISMATCH", () -> studio.delete(scene, ref, 0, false, List.of(ref)));
        var deleted = studio.delete(scene, ref, 0, false, List.of(member, ref));
        assertEquals(survivor, studio.selection(read(), page).get("primaryRef"));
        world.process();
        assertThrows(Failure.class, () -> entity(member));
        studio.undo(scene, 1, (String) deleted.get("undoToken"));
        world.process();
        assertEquals(ref, entity(member).get("parentRef"));
        assertEquals(71, entity(member).get("zIndex"));
    }

    @Test
    public void externalObjectReferencesBlockEitherUnsafeDirection() {
        int user = create("user", 0, 1);
        var custom = world.getMapper(CustomPropertiesComponent.class).create(user);
        custom.properties = new PropertySet().putClass("inner", "Box",
                new PropertySet().putObjectStableId("link", context.identityRegistry().getStableId(oak)));
        String owner = lookup("user");
        refused("OBJECT_REFERENCE_IN_USE", () -> studio.delete(scene, ref, 0, true, null));
        refused("OBJECT_REFERENCE_IN_USE", () -> studio.delete(scene, ref, 0, false, null));
        refused("STRUCTURE_REJECTED", () -> studio.duplicate(scene, owner, 0, offset));
        assertEquals(2, studio.scene(page).entityTotal());
    }

    @Test
    public void recycledSlotDoesNotResurrectDeletedReference() {
        var deleted = studio.delete(scene, ref, 0, false, null);
        world.process();
        int recycled = create("replacement", 0, 4);
        world.process();
        assertEquals(oak, recycled);
        refused("INVALID_REFERENCE", () -> studio.delete(scene, ref, 1, false, null));
        studio.undo(scene, 1, (String) deleted.get("undoToken"));
        world.process();
        assertEquals("Oak", entity(ref).get("name"));
        assertEquals("replacement", entity(lookup("replacement")).get("name"));
    }

    @Test
    public void internalJointAndObjectLinksFollowCopiedBodiesAcrossDeletion() {
        world.getMapper(GameObjectComponent.class).create(oak);
        var ids = context.identityRegistry();
        int a = create("A", 0, 7);
        int b = create("B", 0, 9);
        context.sceneMeta().physicsEnabled = true;
        for (int child : List.of(a, b)) {
            world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId = ids.getStableId(oak);
            world.getMapper(PhysicsBodyComponent.class).create(child).type = PhysicsBodyComponent.DYNAMIC;
            var shape = new PhysicsShapeData();
            shape.physicsShapeId = physics.allocateNewPhysicsShapeId();
            shape.geometry = new PhysicsGeometryData();
            shape.geometry.halfWidth = shape.geometry.halfHeight = 3;
            world.getMapper(PhysicsShapesComponent.class).create(child).shapes.add(shape);
        }
        int joint = world.create();
        var joints = world.getMapper(PhysicsJointComponent.class);
        var link = joints.create(joint);
        link.aEid = a;
        link.bEid = b;
        link.type = PhysicsJointComponent.TYPE_DISTANCE;
        world.getMapper(PhysicsDistanceJointComponent.class).create(joint).lengthM = 2;
        ids.ensureStableId(joint);
        var custom = world.getMapper(CustomPropertiesComponent.class);
        custom.create(oak).properties = new PropertySet().putObjectStableId("joint", ids.getStableId(joint));
        custom.create(joint).properties = new PropertySet().putObjectStableId("root", ids.getStableId(oak));
        world.process();
        var copy = studio.duplicate(scene, ref, 0, offset);
        String copyRef = (String) copy.get("entityRef");
        assertEquals(4, copy.get("createdCount"));
        world.process();
        var preview = studio.delete(scene, copyRef, 1, true, null);
        var affected = rows(preview, "affected");
        assertEquals(4, affected.size());
        assertEquals(1, affected.stream().filter(row -> row.get("role").equals("dependency")).count());
        var deleted = studio.delete(scene, copyRef, 1, false, affected.stream().map(row -> row.get("entityRef")).toList());
        world.process();
        studio.undo(scene, 2, (String) deleted.get("undoToken"));
        world.process();
        var all = new IntArray();
        ids.collectIndexedEntityIds(all);
        int count = 0;
        for (int id : all.toArray()) {
            if (id == joint || !joints.has(id)) {
                continue;
            }
            count++;
            int root = custom.get(id).properties.getObjectStableId("root", -1);
            assertNotEquals(ids.getStableId(oak), root);
            assertEquals(ids.getStableId(id), custom.get(ids.findByStableId(root)).properties.getObjectStableId("joint", -1));
            for (int endpoint : List.of(joints.get(id).aEid, joints.get(id).bEid)) {
                assertEquals(root, world.getMapper(GameObjectMemberComponent.class).get(endpoint).parentStableId);
            }
        }
        assertEquals(1, count);
        assertEquals(a, link.aEid);
        assertEquals(b, link.bEid);
    }

    @Test
    public void oversizedCascadeAndTiledStructureAreRejectedWithoutHistory() {
        world.getMapper(GameObjectComponent.class).create(oak);
        for (int i = 0; i < 100; i++) {
            int id = create("leaf", 0, i);
            world.getMapper(GameObjectMemberComponent.class).create(id).parentStableId = context.identityRegistry().getStableId(oak);
        }
        world.process();
        refused("IMPACT_LIMIT", () -> studio.delete(scene, ref, 0, true, null));
        refused("IMPACT_LIMIT", () -> studio.delete(scene, ref, 0, false, null));
        world.getMapper(TiledMapComponent.class).create(oak);
        refused("TILED_UNSUPPORTED", () -> studio.duplicate(scene, ref, 0, offset));
        refused("TILED_UNSUPPORTED", () -> studio.moveToLayer(scene, ref, 0, decor));
    }

    @Test
    public void forwardRejectionDoesNotOpenAnyConfirmation() {
        context.sceneMeta().lightingEnabled = context.sceneMeta().forwardLighting = true;
        world.getMapper(PointLightComponent.class).create(oak).enabled = true;
        world.getMapper(EntityMetaComponent.class).get(oak).kind = EntityKind.POINT_LIGHT;
        world.process();
        history.configureSceneLighting(world, context.sceneMeta(), retry -> fail("Unexpected renderer dialog"));
        refused("FORWARD_LIGHT_LIMIT", () -> studio.duplicate(scene, ref, 0, offset));
        assertTrue(context.sceneMeta().forwardLighting);
        assertEquals(1, studio.scene(page).entityTotal());
    }

    @Test
    public void lockDocumentAndOverflowRejectBeforeDuplication() {
        context.layerService().setLayerLocked(context.layerService().getLayerEntity(0), true);
        refused("LAYER_LOCKED", () -> studio.duplicate(scene, ref, 0, offset));
        refused("LAYER_LOCKED", () -> studio.delete(scene, ref, 0, false, null));
        context.layerService().setLayerLocked(context.layerService().getLayerEntity(0), false);
        world.getMapper(TransformComponent.class).get(oak).x = Float.MAX_VALUE;
        refused("INVALID_COORDINATES", () -> studio.duplicate(scene, ref, 0, new Position(Float.MAX_VALUE, 0)));
        refused("INVALID_REFERENCE", () -> studio.delete("foreign", ref, 0, false, null));
        documents.openHudScreen("hud", "HUD");
        assertEquals("NO_ACTIVE_SCENE", assertThrows(Failure.class, () -> studio.duplicate(scene, ref, 0, offset)).getMessage());
    }
}
