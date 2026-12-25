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
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.CompositeCommand;
import games.pixscape.studio.history.commands.CreateEntityCommand;
import games.pixscape.studio.history.commands.DeleteEntitiesCommandFactory;
import games.pixscape.studio.history.commands.GraphCreation;
import games.pixscape.studio.history.initializer.Initializer;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.ops.EditorOps;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationResult;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService;
import games.pixscape.studio.service.property.EntityPropertyService;
import games.pixscape.studio.service.property.SceneBatch;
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
    private java.util.function.IntConsumer afterCommit;
    private Runnable beforeUndo = () -> { };
    private String ref;

    @Before
    @SuppressWarnings("unchecked")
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
                    case "placement" -> new games.pixscape.studio.service.EntityPlacementService(
                            world, context.selectionService(), () -> null);
                    case "validateDuplicateAssets", "rebindHistoryEntityRenderAssets" -> null;
                    case "prepareDuplicate" -> {
                        var prepared = graph.prepareDuplicate((EntityGraph) args[0],
                                (Map<Integer, EntityGraphInstantiationService.Destination>) args[1],
                                (float) args[2], (float) args[3]);
                        yield afterCommit == null ? prepared : new EntityGraphInstantiationService.PreparedCreation(
                                prepared.command(), prepared.children(), prepared.result(), afterCommit);
                    }
                    case "deleteEntities" -> {
                        history.execute(DeleteEntitiesCommandFactory.create(world, history.historyIds(), (IntArray) args[0], null));
                        yield null;
                    }
                    default -> throw new AssertionError(method);
                });
        studio = new StudioAutomation(documents, ctx -> true, () -> ops, () -> {
            beforeUndo.run();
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

    private Map<String, Object> copy(String target, String alias) {
        return Map.of("operation", "duplicate_entity", "entityRef", target,
                "resultRef", alias, "offsetX", 224, "offsetY", 0);
    }

    private Map<String, Object> edit(String target, Map<String, Object> properties) {
        return Map.of("operation", "set_properties", "entityRef", target, "properties", properties);
    }

    private Map<String, Object> batch(boolean dry, List<?> items) {
        return studio.batch(scene, history.getMutationRevision(), "Grove", dry, items);
    }

    private void geometry(int id, int width, int height) {
        var size = world.getMapper(DimensionsComponent.class).create(id);
        size.width = width;
        size.height = height;
        world.getMapper(TextureRegionComponent.class).create(id).valid = true;
    }

    private Map<String, Object> align(String mode, String... targets) {
        return Map.of("operation", "align_entities", "mode", mode, "entityRefs", List.of(targets));
    }

    private void link(int owner, int target) {
        world.getMapper(CustomPropertiesComponent.class).create(owner).properties =
                new PropertySet().putObjectStableId("link", context.identityRegistry().getStableId(target));
    }

    private int linked(int id) {
        var properties = world.getMapper(CustomPropertiesComponent.class).get(id).properties;
        return context.identityRegistry().findByStableId(properties.getObjectStableId("link", -1));
    }

    private int at(int layer, float x) {
        var ids = new IntArray();
        context.identityRegistry().collectIndexedEntityIds(ids);
        int result = -1;
        for (int id : ids.toArray()) {
            var index = world.getMapper(EntityIndexComponent.class).getSafe(id, null);
            var pose = world.getMapper(TransformComponent.class).getSafe(id, null);
            if (index != null && pose != null && index.layerIndex == layer && pose.x == x) {
                assertEquals(-1, result);
                result = id;
            }
        }
        assertTrue(result >= 0);
        return result;
    }

    @Test
    public void reversedEqualNamesKeepTheirLayersAndReciprocalObjectLinks() {
        int b = create("Other", 1, 30);
        String other = lookup("Other");
        var ids = context.identityRegistry();
        ids.setName(b, "Oak");
        link(oak, b);
        link(b, oak);
        studio.select(scene, 0, List.of(ref));
        var selection = studio.selection(read(), page);
        var result = studio.duplicateEntities(scene, List.of(other, ref), 0, offset);
        assertEquals(2, result.get("rootCount"));
        assertEquals(2, result.get("createdCount"));
        assertEquals(1, history.getCursor());
        var copies = rows(result, "copies");
        assertEquals(other, copies.getFirst().get("originalRef"));
        assertEquals(decor, copies.getFirst().get("layerRef"));
        assertEquals(source, copies.getLast().get("layerRef"));
        assertEquals(new Position(224, 0), copies.getFirst().get("position"));
        assertEquals(new Position(576, 0), copies.getLast().get("position"));
        int aKey = ids.getStableId(at(0, 576));
        int bKey = ids.getStableId(at(1, 224));
        var custom = world.getMapper(CustomPropertiesComponent.class);
        assertNotSame(custom.get(oak).properties, custom.get(at(0, 576)).properties);
        for (int n = 0; n < 3; n++) {
            world.process();
            int aCopy = ids.findByStableId(aKey);
            int bCopy = ids.findByStableId(bKey);
            assertEquals(bCopy, linked(aCopy));
            assertEquals(aCopy, linked(bCopy));
            assertEquals(b, linked(oak));
            assertEquals(oak, linked(b));
            assertEquals(selection.get("primaryRef"), studio.selection(read(), page).get("primaryRef"));
            assertEquals(decor, entity((String) copies.getFirst().get("entityRef")).get("layerRef"));
            if (n == 0) {
                studio.undo(scene, 1, (String) result.get("undoToken"));
            } else {
                history.undo();
            }
            world.process();
            assertEquals(-1, ids.findByStableId(aKey));
            assertEquals(-1, ids.findByStableId(bKey));
            if (n == 0) {
                create("Foreign A", 0, 10);
                create("Foreign B", 1, 11);
                world.process();
            }
            history.redo();
        }
    }

    @Test
    public void coveredChildIsCapturedOnceAndKeepsLocalPoseAndCrossRootLink() {
        var ids = context.identityRegistry();
        int child = create("Child", 0, 6);
        int neighbor = create("Neighbor", 1, 7);
        world.getMapper(GameObjectComponent.class).create(oak);
        world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId = ids.getStableId(oak);
        world.getMapper(TransformComponent.class).get(child).x = 13;
        link(neighbor, child);
        var leaf = lookup("Child");
        var other = lookup("Neighbor");
        refused("MEMBER_REQUIRES_ROOT", () -> studio.duplicateEntities(scene, List.of(other, leaf), 0, offset));
        var result = studio.duplicateEntities(scene, List.of(leaf, other, ref), 0, offset);
        world.process();
        assertEquals(2, result.get("rootCount"));
        assertEquals(3, result.get("createdCount"));
        assertEquals(other, rows(result, "copies").getFirst().get("originalRef"));
        int copiedChild = linked(at(1, 224));
        assertNotEquals(child, copiedChild);
        assertEquals(13, world.getMapper(TransformComponent.class).get(copiedChild).x, 0);
        assertEquals(ids.getStableId(at(0, 576)),
                world.getMapper(GameObjectMemberComponent.class).get(copiedChild).parentStableId);
        assertEquals(child, linked(neighbor));
        studio.undo(scene, 1, (String) result.get("undoToken"));
        world.process();
        assertEquals(3, studio.scene(page).entityTotal());
    }

    private Map<String, Object> pair(String a, String b, String... names) {
        return Map.of("operation", "duplicate_entities", "entityRefs", List.of(a, b),
                "offsetX", 100, "offsetY", 0, "resultRefs", List.of(names));
    }

    @Test
    public void aliasesTrackProjectedIncarnationsThroughCascadeAndHistory() {
        int b = create("Bush", 1, 30);
        geometry(oak, 20, 40);
        geometry(b, 20, 40);
        link(oak, b);
        link(b, oak);
        var other = lookup("Bush");
        var steps = List.of(edit(ref, Map.of("transform.x", 300)), pair(other, ref, "$b", "$a"),
                edit("$a", Map.of("name", "Only A")),
                Map.of("operation", "transform_entities", "mode", "TRANSLATE",
                        "entityRefs", List.of("$a", "$b"), "dx", 7, "dy", 8),
                pair("$a", "$b", "$aa", "$bb"), edit("$aa", Map.of("name", "Last")));
        int next = context.sceneMeta().nextEntityStableId;
        var dry = batch(true, steps);
        assertEquals(next, context.sceneMeta().nextEntityStableId);
        assertEquals(0, history.getCursor());
        assertFalse(dry.containsKey("aliases"));
        assertFalse(rows(dry, "operations").get(1).containsKey("entityRefs"));
        var result = batch(false, steps);
        assertEquals(dry.get("cost"), result.get("cost"));
        assertEquals(rows(dry, "operations").get(3), rows(result, "operations").get(3));
        var aliases = (Map<?, ?>) result.get("aliases");
        assertEquals(List.of(aliases.get("$b"), aliases.get("$a")), rows(result, "operations").get(1).get("entityRefs"));
        for (int i = 0; i < 3; i++) {
            world.process();
            assertEquals(1, history.getCursor());
            assertEquals("Only A", entity((String) aliases.get("$a")).get("name"));
            assertEquals("Bush", entity((String) aliases.get("$b")).get("name"));
            assertEquals("Last", entity((String) aliases.get("$aa")).get("name"));
            assertEquals(new Position(507, 8), entity((String) aliases.get("$aa")).get("worldPosition"));
            assertEquals(at(1, 107), linked(at(0, 407)));
            assertEquals(at(0, 407), linked(at(1, 107)));
            assertEquals(at(1, 207), linked(at(0, 507)));
            assertEquals(at(0, 507), linked(at(1, 207)));
            assertEquals(b, linked(oak));
            if (i == 0) {
                studio.undo(scene, 1, (String) result.get("undoToken"));
            } else {
                history.undo();
            }
            world.process();
            assertEquals(352, world.getMapper(TransformComponent.class).get(oak).x, 0);
            if (i == 0) {
                create("Recycled", 1, 3);
            }
            history.redo();
        }
    }

    @Test
    public void ambiguousAndUnboundedGroupsFailBeforeMutation() {
        int b = create("Bush", 1, 30);
        String other = lookup("Bush");
        int next = context.sceneMeta().nextEntityStableId;
        for (boolean dry : List.of(true, false)) {
            refused("INVALID_ALIAS_COUNT", () -> batch(dry, List.of(pair(ref, other, "$a"))));
            refused("DUPLICATE_ALIAS", () -> batch(dry, List.of(pair(ref, other, "$a", "$a"))));
            refused("INVALID_ALIAS", () -> batch(dry, List.of(pair(ref, other, "$a", "$1"))));
            refused("DUPLICATE_ALIAS", () -> batch(dry, List.of(copy(ref, "$x"), pair(ref, other, "$a", "$x"))));
            refused("DUPLICATE_ALIAS", () -> batch(dry, List.of(pair(ref, other, "$a", "$x"), copy(ref, "$a"))));
            refused("UNKNOWN_ALIAS", () -> batch(dry, List.of(pair(ref, "$a", "$a", "$b"))));
            refused("DUPLICATE_TARGET", () -> batch(dry, List.of(pair(ref, ref, "$a", "$b"))));
            var unnamed = Map.of("operation", "duplicate_entities", "entityRefs", List.of(other, ref));
            var error = assertThrows(StudioAutomation.BatchFailure.class,
                    () -> batch(dry, java.util.Collections.nCopies(17, unnamed)));
            assertEquals("COPY_LIMIT", error.getMessage());
            assertEquals(16, error.index);
        }
        refused("DUPLICATE_TARGET", () -> studio.duplicateEntities(scene, List.of(ref, ref), 0, offset));
        context.layerService().setLayerLocked(context.layerService().getLayerEntity(1), true);
        refused("LAYER_LOCKED", () -> studio.duplicateEntities(scene, List.of(ref, other), 0, offset));
        context.layerService().setLayerLocked(context.layerService().getLayerEntity(1), false);
        assertEquals(next, context.sceneMeta().nextEntityStableId);
        int foreign = create("Foreign", 0, 5);
        link(b, foreign);
        world.process();
        refused("STRUCTURE_REJECTED", () -> studio.duplicateEntities(scene, List.of(ref, other), 0, offset));
        refused("DUPLICATE_REJECTED", () -> batch(true, List.of(pair(ref, other, "$a", "$b"))));
        assertEquals(3, studio.scene(page).entityTotal());
    }

    @Test
    public void cascadeCannotSubstituteTheOriginalForAnEarlierCopy() {
        int b = create("Bush", 1, 21);
        link(oak, b);
        String other = lookup("Bush");
        var plan = List.of(pair(ref, other, "$a", "$b"), pair("$a", other, "$x", "$y"));
        int next = context.sceneMeta().nextEntityStableId;
        for (boolean dry : List.of(true, false)) {
            var failure = assertThrows(StudioAutomation.BatchFailure.class, () -> batch(dry, plan));
            assertEquals(1, failure.index);
            assertEquals("DUPLICATE_REJECTED", failure.getMessage());
            assertEquals(next, context.sceneMeta().nextEntityStableId);
            assertEquals(0, history.getCursor());
        }
    }

    @Test
    public void equalZUsesSourceDrawOrderEvenWithReversedInputsAndZeroOffset() {
        create("Other", 0, 30);
        String other = lookup("Other");
        var result = studio.duplicateEntities(scene, List.of(other, ref), 0, new Position(0, 0));
        world.process();
        for (int i = 0; i < 2; i++) {
            var copies = rows(result, "copies");
            assertEquals(31, entity((String) copies.getFirst().get("entityRef")).get("zIndex"));
            assertEquals(30, entity((String) copies.getLast().get("entityRef")).get("zIndex"));
            assertEquals(new Position(352, 0), copies.getLast().get("position"));
            history.undo();
            world.process();
            history.redo();
            world.process();
        }
    }

    @Test
    public void animationAndSpriteCopiesDoNotShareMutableData() {
        int b = create("Loop", 1, 12);
        world.getMapper(EntityMetaComponent.class).get(b).kind = EntityKind.ANIMATION;
        var animations = world.getMapper(AnimationComponent.class);
        var loop = animations.create(b);
        loop.animationAssetIds.add(42);
        loop.currentClip = "idle";
        var other = lookup("Loop");
        var plan = List.of(pair(ref, other, "$a", "$b"));
        assertEquals(true, batch(true, plan).get("changed"));
        batch(false, plan);
        world.process();
        var copy = animations.get(at(1, 100));
        assertNotSame(loop.animationAssetIds, copy.animationAssetIds);
        assertEquals(42, copy.animationAssetIds.first());
        assertEquals("idle", copy.currentClip);
        assertEquals(1, history.getCursor());
    }

    @Test
    public void relativeTransformRefusalsAndNeutralEditsPreserveUndoAndRedo() {
        geometry(oak, 20, 40);
        int b = create("Second", 0, 60);
        geometry(b, 20, 40);
        String other = lookup("Second");
        var refs = List.of(ref, other);
        var move = Map.<String, Object>of("mode", "TRANSLATE", "entityRefs", refs, "dx", 10, "dy", -2);
        var pivot = Map.of("kind", "INDIVIDUAL");
        studio.select(scene, 0, List.of(other));
        var done = studio.transform(scene, 0, move);
        assertEquals(2, done.get("changedCount"));
        assertEquals(other, studio.selection(read(), page).get("primaryRef"));
        refused("STALE_REVISION", () -> studio.transform(scene, 0, move));
        refused("INVALID_FACTOR", () -> studio.transform(scene, 1, Map.of(
                "entityRefs", refs, "mode", "SCALE", "factor", 0, "pivot", pivot)));
        refused("INVALID_FACTOR", () -> studio.transform(scene, 1, Map.of(
                "entityRefs", refs, "mode", "SCALE", "factor", -1, "pivot", pivot)));
        refused("INVALID_OPERATION", () -> studio.transform(scene, 1, Map.of(
                "entityRefs", refs, "mode", "TRANSLATE", "dx", 1, "dy", 2, "pivot", pivot)));
        refused("INVALID_PIVOT", () -> studio.transform(scene, 1, Map.of(
                "entityRefs", refs, "mode", "ROTATE", "angleDeg", 3, "pivot", Map.of("kind", "WORLD_POINT"))));
        refused("INVALID_NUMBER", () -> studio.transform(scene, 1, Map.of(
                "entityRefs", refs, "mode", "TRANSLATE", "dx", Double.NaN, "dy", 2)));
        refused("INVALID_COORDINATES", () -> studio.transform(scene, 1, Map.of(
                "entityRefs", refs, "mode", "TRANSLATE", "dx", Double.MAX_VALUE, "dy", 2)));
        refused("DUPLICATE_TARGET", () -> studio.transform(scene, 1, Map.of(
                "entityRefs", List.of(ref, ref), "mode", "TRANSLATE", "dx", 1, "dy", 2)));
        for (var noop : List.of(
                Map.<String, Object>of("entityRefs", refs, "mode", "ROTATE", "angleDeg", -720, "pivot", pivot),
                Map.<String, Object>of("entityRefs", refs, "mode", "SCALE", "factor", 1, "pivot", pivot),
                Map.<String, Object>of("entityRefs", refs, "mode", "TRANSLATE", "dx", 0, "dy", 0))) {
            var result = studio.transform(scene, 1, noop);
            assertEquals(false, result.get("changed"));
            assertFalse(result.containsKey("undoToken"));
        }
        studio.undo(scene, 1, (String) done.get("undoToken"));
        var neutral = Map.of("operation", "transform_entities", "entityRefs", refs,
                "mode", "ROTATE", "angleDeg", 360, "pivot", pivot);
        assertEquals(false, batch(false, List.of(neutral)).get("changed"));
        assertTrue(history.canRedo());
        String witness = lookupAfterCreate("Third");
        refused("PLACEMENT_LIMIT", () -> batch(true, java.util.Collections.nCopies(86,
                Map.of("operation", "transform_entities", "entityRefs", List.of(ref, other, witness),
                        "mode", "TRANSLATE", "dx", 0, "dy", 0))));
    }

    @Test
    public void projectedGroupTransformUsesCurrentAliasBoundsAndSurvivesRecycledSlots() {
        geometry(oak, 20, 40);
        var refs = List.of("$a", "$b");
        var ops = List.of(copy(ref, "$a"), copy("$a", "$b"),
                edit("$a", Map.of("transform.scaleX", 2, "transform.scaleY", 2)),
                Map.of("operation", "transform_entities", "entityRefs", refs,
                        "mode", "ROTATE", "angleDeg", 90, "pivot", Map.of("kind", "BOUNDS_CENTER")),
                Map.of("operation", "transform_entities", "entityRefs", refs,
                        "mode", "SCALE", "factor", 1.5, "pivot", Map.of("kind", "INDIVIDUAL")),
                Map.of("operation", "align_entities", "entityRefs", refs, "mode", "SPACE_HORIZONTAL", "gap", 24));
        int next = context.sceneMeta().nextEntityStableId;
        var dry = batch(true, ops);
        assertFalse(dry.containsKey("aliases"));
        assertEquals(next, context.sceneMeta().nextEntityStableId);
        var predicted = rows(dry, "operations").subList(3, 6);
        assertEquals(Map.of("x", 698d, "y", 40d), predicted.getFirst().get("worldPivot"));
        var result = batch(false, ops);
        assertEquals(predicted, rows(result, "operations").subList(3, 6));
        var aliases = (Map<?, ?>) result.get("aliases");
        String a = (String) aliases.get("$a"), b = (String) aliases.get("$b");
        for (int i = 0; i < 3; i++) {
            world.process();
            assertEquals(1, history.getCursor());
            assertEquals(new Position(658, 162), entity(a).get("worldPosition"));
            assertEquals(new Position(802, -62), entity(b).get("worldPosition"));
            history.undo();
            world.process();
            if (i == 0) {
                create("Foreign", 0, 10);
                create("Foreign", 0, 11);
                world.process();
            }
            assertThrows(Failure.class, () -> entity(a));
            assertThrows(Failure.class, () -> entity(b));
            history.redo();
        }
    }

    @Test
    public void spacingRejectsBadNumbersAndReportsMissingWorldUnitsWithoutSideEffects() {
        geometry(oak, 40, 20);
        int b = create("B", 0, 10);
        int c = create("C", 0, 11);
        geometry(b, 40, 20);
        geometry(c, 40, 20);
        world.getMapper(TransformComponent.class).get(b).x = 362;
        world.getMapper(TransformComponent.class).get(c).x = 382;
        var refs = List.of(lookup("C"), ref, lookup("B"));
        var error = assertThrows(Failure.class, () -> studio.align(scene, 0, refs, "SPACE_HORIZONTAL", null));
        assertEquals("INSUFFICIENT_SPACE", error.getMessage());
        assertEquals(50, error.missingSpace, 0);
        var step = new java.util.HashMap<>(align("SPACE_HORIZONTAL", ref, refs.get(0), refs.get(2)));
        var failed = assertThrows(StudioAutomation.BatchFailure.class, () -> batch(false, List.of(step)));
        assertEquals(50, failed.missingSpace, 0);
        assertEquals(0, failed.index);
        for (Object invalid : new Object[]{null, -1, "12", Double.NaN, Double.POSITIVE_INFINITY, Double.MAX_VALUE}) {
            step.put("gap", invalid);
            refused("INVALID_GAP", () -> batch(true, List.of(step)));
        }
        step.put("gap", 0);
        for (String mode : List.of("LEFT", "PACK_HORIZONTAL", "DISTRIBUTE_VERTICAL")) {
            step.put("mode", mode);
            refused("INVALID_GAP", () -> batch(false, List.of(step)));
        }
        for (String mode : List.of("SPACE_HORIZONTAL", "SPACE_VERTICAL", "DISTRIBUTE_HORIZONTAL", "DISTRIBUTE_VERTICAL")) {
            refused("INVALID_PLACEMENT_REFERENCE", () -> studio.align(scene, 0, refs, mode, ref));
        }
        var result = studio.align(scene, 0, refs, "SPACE_HORIZONTAL", null, 0d);
        assertEquals("explicit", result.get("spacingSource"));
        assertEquals(0d, result.get("gap"));
        assertEquals(false, studio.align(scene, 1, refs.reversed(), "PACK_HORIZONTAL", null).get("changed"));
        studio.undo(scene, 1, (String) result.get("undoToken"));
        assertEquals(362, world.getMapper(TransformComponent.class).get(b).x, 0);
        assertEquals(382, world.getMapper(TransformComponent.class).get(c).x, 0);
    }

    @Test
    public void projectedRotationDistributionAndSpacingFeedTheNextOperationBeforePublication() {
        geometry(oak, 20, 40);
        var space = Map.of("operation", "align_entities", "mode", "SPACE_HORIZONTAL",
                "entityRefs", List.of("$b", "$a", ref), "gap", 24);
        var steps = List.of(copy(ref, "$a"), copy("$a", "$b"),
                edit("$a", Map.of("transform.scaleX", 2, "transform.scaleY", 1.5)),
                edit("$a", Map.of("transform.rotation", 90)),
                align("DISTRIBUTE_HORIZONTAL", "$b", ref, "$a"), space,
                align("SPACE_HORIZONTAL", ref, "$b", "$a"));
        int next = context.sceneMeta().nextEntityStableId;
        var dry = batch(true, steps);
        assertEquals(next, context.sceneMeta().nextEntityStableId);
        assertFalse(dry.containsKey("aliases"));
        var predicted = rows(dry, "operations").subList(4, 7);
        assertEquals("calculated", predicted.getFirst().get("spacingSource"));
        assertEquals(224d, predicted.getFirst().get("centerStep"));
        assertEquals(1, predicted.getFirst().get("movedCount"));
        assertEquals("X", predicted.get(1).get("axis"));
        assertEquals("world", predicted.get(1).get("units"));
        assertEquals(24d, predicted.getLast().get("gap"));
        assertEquals(false, predicted.getLast().get("changed"));
        var applied = batch(false, steps);
        assertEquals(predicted, rows(applied, "operations").subList(4, 7));
        assertEquals(1, history.getCursor());
        var aliases = (Map<?, ?>) applied.get("aliases");
        // Editor +90 degrees turns clockwise, so the 60-unit extent starts at the pivot.
        assertEquals(new Position(396, 0), entity((String) aliases.get("$a")).get("worldPosition"));
        assertEquals(new Position(480, 0), entity((String) aliases.get("$b")).get("worldPosition"));
        studio.undo(scene, 1, (String) applied.get("undoToken"));
        assertEquals(0, history.getCursor());
    }

    @Test
    public void projectedBottomThenPackingUsesScaledGeometryAndRebindsCopies() {
        geometry(oak, 160, 208);
        var pose = world.getMapper(TransformComponent.class).get(oak);
        pose.originX = 74;
        pose.originY = 40;
        pose.y = 157;
        var ops = List.of(copy(ref, "$a"), edit("$a", Map.of("transform.scaleX", 1.25, "transform.scaleY", 1.25)),
                copy("$a", "$b"), edit("$b", Map.of("transform.scaleX", 0.8, "transform.scaleY", 0.8)),
                edit("$b", Map.of("transform.y", 90)),
                Map.of("operation", "align_entities", "mode", "BOTTOM", "entityRefs", List.of("$b", ref, "$a"),
                        "referenceRef", ref),
                align("PACK_HORIZONTAL", "$b", ref, "$a"));
        int next = context.sceneMeta().nextEntityStableId;
        var dry = batch(true, ops);
        assertEquals(next, context.sceneMeta().nextEntityStableId);
        assertEquals(0, history.getMutationRevision());
        var applied = batch(false, ops);
        var predicted = rows(dry, "operations").subList(5, 7);
        assertEquals(predicted, rows(applied, "operations").subList(5, 7));
        assertEquals(2, predicted.getFirst().get("movedCount"));
        assertEquals(ref, predicted.getFirst().get("referenceRef"));
        assertFalse(predicted.getLast().containsKey("referenceRef"));
        var aliases = (Map<?, ?>) applied.get("aliases");
        String a = (String) aliases.get("$a");
        String b = (String) aliases.get("$b");
        for (int n = 0; n < 3; n++) {
            world.process();
            assertEquals(1, history.getCursor());
            assertEquals(new Position(352, 157), entity(ref).get("worldPosition"));
            assertEquals(new Position(530.5f, 167), entity(a).get("worldPosition"));
            assertEquals(new Position(697.2f, 149), entity(b).get("worldPosition"));
            history.undo();
            world.process();
            if (n == 0) {
                create("Foreign", 0, 10);
                create("Foreign", 0, 11);
                world.process();
            }
            assertThrows(Failure.class, () -> entity(a));
            assertThrows(Failure.class, () -> entity(b));
            history.redo();
        }
    }

    @Test
    public void packingTiesUseProjectedLeftThenNativeIdentityAndCreationOrder() {
        geometry(oak, 30, 20);
        int other = create("Other", 0, 50);
        geometry(other, 50, 20);
        String second = lookup("Other");
        var ops = List.of(copy(ref, "$a"), copy("$a", "$b"),
                Map.of("operation", "align_entities", "mode", "LEFT", "entityRefs", List.of("$b", second, "$a", ref),
                        "referenceRef", "$a"),
                align("PACK_HORIZONTAL", "$b", second, "$a", ref));
        var result = batch(false, ops);
        var aliases = (Map<?, ?>) result.get("aliases");
        assertEquals("$a", rows(result, "operations").get(2).get("referenceRef"));
        assertEquals(new Position(576, 0), entity(ref).get("worldPosition"));
        assertEquals(new Position(606, 0), entity(second).get("worldPosition"));
        assertEquals(new Position(656, 0), entity((String) aliases.get("$a")).get("worldPosition"));
        assertEquals(new Position(686, 0), entity((String) aliases.get("$b")).get("worldPosition"));
        studio.undo(scene, 1, (String) result.get("undoToken"));
        assertEquals(new Position(352, 0), entity(ref).get("worldPosition"));
    }

    @Test
    public void explicitPlacementNoopsRefusalsAndSupersededTokensKeepTheirBoundaries() {
        geometry(oak, 40, 35);
        int second = create("Second", 0, 10);
        geometry(second, 30, 12);
        var target = lookup("Second");
        var witness = lookupAfterCreate("Witness");
        geometry(context.identityRegistry().firstByName("Witness"), 40, 40);
        studio.select(scene, 0, List.of(witness));
        var refs = List.of(target, ref);
        var result = studio.align(scene, 0, refs, "RIGHT", ref);
        assertEquals(ref, result.get("referenceRef"));
        assertEquals(1, result.get("movedCount"));
        assertEquals(witness, studio.selection(read(), page).get("primaryRef"));
        assertEquals(new Position(362, 0), entity(target).get("worldPosition"));
        assertEquals(false, studio.align(scene, 1, refs, "RIGHT", ref).get("changed"));
        refused("INVALID_PLACEMENT_REFERENCE", () -> studio.align(scene, 1, refs, "PACK_VERTICAL", ref));
        refused("INVALID_PLACEMENT_REFERENCE", () -> studio.align(scene, 1, refs, "TOP", witness));
        refused("INVALID_PLACEMENT_MODE", () -> studio.align(scene, 1, refs, "SPACE", null));
        refused("DUPLICATE_TARGET", () -> studio.align(scene, 1, List.of(ref, ref), "LEFT", null));
        refused("UNKNOWN_ALIAS", () -> batch(false, List.of(align("BOTTOM", ref, "$later"), copy(ref, "$later"))));
        refused("UNKNOWN_ALIAS", () -> batch(true, List.of(Map.of("operation", "align_entities", "mode", "TOP",
                "entityRefs", refs, "referenceRef", "$missing"))));
        refused("PLACEMENT_LIMIT", () -> batch(true, java.util.Collections.nCopies(86,
                align("LEFT", target, ref, witness))));
        studio.undo(scene, 1, (String) result.get("undoToken"));
        assertEquals(false, studio.align(scene, 2, refs, "BOTTOM", null).get("changed"));
        assertTrue(history.canRedo());
        var changed = studio.align(scene, 2, refs, "LEFT", null);
        assertEquals(target, changed.get("referenceRef"));
        studio.setProperties(scene, ref, 3, Map.of("name", "Human edit"));
        refused("UNDO_CONFLICT", () -> studio.undo(scene, 4, (String) changed.get("undoToken")));
    }

    @Test
    public void projectedDependenciesSelfLinksAndRecycledSlotsSurviveHistory() {
        var registry = context.identityRegistry();
        int original = registry.getStableId(oak);
        world.getMapper(CustomPropertiesComponent.class).create(oak).properties =
                new PropertySet().putObjectStableId("self", original);
        var plan = List.of(edit(ref, Map.of("name", "$literal")), edit(ref, Map.of("transform.x", 110)),
                copy(ref, "$a"), edit("$a", Map.of("transform.scaleX", 1.25, "transform.scaleY", 0.9)),
                edit("$a", Map.of("visible", false)), copy("$a", "$b"), edit("$a", Map.of("name", "First")),
                edit(ref, Map.of("transform.x", 600)), edit(ref, Map.of("name", "Source")));
        int nextId = context.sceneMeta().nextEntityStableId;
        long before = history.historyIds().allocateHistoryId();
        var dry = batch(true, plan);
        assertEquals(before + 1, history.historyIds().allocateHistoryId());
        assertEquals(nextId, context.sceneMeta().nextEntityStableId);
        assertFalse(dry.containsKey("undoToken"));
        assertFalse(dry.containsKey("aliases"));
        assertEquals("Oak", entity(ref).get("name"));
        assertFalse(history.canUndo());
        assertNull(context.takeGraphVisuals());
        var applied = batch(false, plan);
        assertEquals(dry.get("cost"), applied.get("cost"));
        assertEquals("Grove", history.peekUndoLabel());
        assertEquals(1, history.getMutationRevision());
        var aliases = (Map<?, ?>) applied.get("aliases");
        String a = (String) aliases.get("$a");
        String b = (String) aliases.get("$b");
        int first = registry.firstByName("First");
        int stable = registry.getStableId(first);
        long binding = history.historyIds().historyIdOfEntity(first);
        assertTrue(binding > 0);
        for (int cycle = 0; cycle < 3; cycle++) {
            world.process();
            int current = registry.findByStableId(stable);
            assertEquals(current, history.historyIds().entityOfHistoryId(binding));
            assertEquals(stable, world.getMapper(CustomPropertiesComponent.class).get(current)
                    .properties.getObjectStableId("self", -1));
            assertEquals("First", entity(a).get("name"));
            assertEquals("$literal", entity(b).get("name"));
            assertEquals(false, entity(b).get("visible"));
            assertEquals(new Position(334, 0), entity(a).get("worldPosition"));
            assertEquals(new Position(558, 0), entity(b).get("worldPosition"));
            assertEquals(1.25f, world.getMapper(TransformComponent.class).get(current).scaleX, 0);
            assertEquals(new Position(600, 0), entity(ref).get("worldPosition"));
            studio.select(scene, history.getMutationRevision(), List.of(a, ref));
            history.undo();
            assertEquals(0, history.getCursor());
            assertEquals(-1, registry.findByStableId(stable));
            assertEquals(-1, history.historyIds().entityOfHistoryId(binding));
            world.process();
            assertEquals(ref, studio.selection(read(), page).get("primaryRef"));
            assertEquals("Oak", entity(ref).get("name"));
            assertEquals(new Position(352, 0), entity(ref).get("worldPosition"));
            assertThrows(Failure.class, () -> entity(a));
            if (cycle == 0) {
                create("Foreign", 0, 5);
                create("Foreign", 0, 6);
                world.process();
                assertEquals("Foreign", registry.getName(first));
            }
            history.redo();
            assertEquals(1, history.getCursor());
            assertEquals("Foreign", registry.getName(first));
        }
    }

    @Test
    public void invalidPlansAndNoopsPreservePreviousTokenAndSavedRedo() {
        var applied = studio.setProperties(scene, ref, 0, Map.of("name", "Existing"));
        var plan = List.of(copy(ref, "$a"), edit("$a", Map.of("name", "A")));
        var unchanged = List.of(edit(ref, Map.of("name", "Existing")));
        assertFalse(batch(false, unchanged).containsKey("undoToken"));
        assertEquals(true, batch(true, plan).get("changed"));
        refused("UNKNOWN_ALIAS", () -> batch(false, List.of(edit("$a", Map.of("name", "B")))));
        studio.undo(scene, 1, (String) applied.get("undoToken"));
        history.redo();
        history.markSaved();
        history.undo();
        int next = context.sceneMeta().nextEntityStableId;
        for (boolean dry : List.of(true, false)) {
            refused("DUPLICATE_ALIAS", () -> batch(dry, List.of(copy(ref, "$a"), copy(ref, "$a"))));
            refused("UNKNOWN_ALIAS", () -> batch(dry, List.of(copy("$a", "$b"), copy(ref, "$a"))));
            refused("INVALID_ALIAS", () -> batch(dry, List.of(copy(ref, "$123"))));
            refused("INCOMPATIBLE_GROUP", () -> batch(dry, List.of(copy(ref, "$a"),
                    edit("$a", Map.of("transform.scaleX", 1, "transform.rotation", 30)))));
            refused("INVALID_VALUE", () -> batch(dry, List.of(copy(ref, "$a"),
                    edit("$a", Map.of("transform.y", Double.MAX_VALUE)))));
            refused("OPERATION_LIMIT", () -> batch(dry, java.util.Collections.nCopies(129, edit(ref, Map.of("name", "X")))));
            refused("COPY_LIMIT", () -> batch(dry, java.util.Collections.nCopies(33,
                    Map.of("operation", "duplicate_entity", "entityRef", ref))));
            refused("INVALID_OPERATION", () -> batch(dry, List.of(Map.of("operation", "delete_entity", "entityRef", ref))));
            assertEquals(false, batch(dry, List.of(edit(ref, Map.of("name", "Oak")))).get("changed"));
        }
        assertEquals(next, context.sceneMeta().nextEntityStableId);
        assertTrue(history.canRedo());
        history.redo();
        assertFalse(history.isDirty());
        assertEquals("Existing", entity(ref).get("name"));
    }

    @Test
    public void nativeProjectionUsesOriginUnitsAndValidatesAssetsOnceWithoutChangingIdentity() {
        var worldPose = world.getMapper(TransformComponent.class).get(oak);
        worldPose.originX = 74;
        world.getMapper(AssetRefComponent.class).create(oak).assetId = 42;
        var source = new SceneBatch.Existing(context.identityRegistry().getStableId(oak));
        var edits = List.<SceneBatch.Operation>of(
                new SceneBatch.Edit(source, Map.of(EntityPropertyService.Field.X, 40f)),
                new SceneBatch.Duplicate(source, 10, 0),
                new SceneBatch.Edit(new SceneBatch.Created(1, 0), Map.of(EntityPropertyService.Field.ORIGIN_X, 50f)),
                new SceneBatch.Duplicate(new SceneBatch.Created(1, 0), 5, 0));
        var batch = new SceneBatch(context);
        int next = context.sceneMeta().nextEntityStableId;
        var refused = assertThrows(SceneBatch.Invalid.class, () -> batch.apply(0, "test", edits, false,
                graph -> {
                    throw new IllegalArgumentException("private file");
                }));
        assertEquals(1, refused.index);
        assertEquals("DUPLICATE_REJECTED", refused.getMessage());
        assertEquals(next, context.sceneMeta().nextEntityStableId);
        assertEquals(352, worldPose.x, 0);
        int[] checks = {0};
        var result = batch.apply(0, "test", edits, false, graph -> checks[0]++);
        assertEquals(1, checks[0]);
        int id = context.identityRegistry().findByStableId(result.created().get(new SceneBatch.Created(3, 0)));
        var copyPose = world.getMapper(TransformComponent.class).get(id);
        assertEquals(129, copyPose.x, 0);
        assertEquals(50, copyPose.originX, 0);
        assertEquals(114, worldPose.x, 0);
        history.undo();
        assertEquals(352, worldPose.x, 0);
    }

    @Test
    public void plannedBatchDoesNotAdmitChangedRevisionLocksOrUnsafeTargets() {
        var plan = List.of(copy(ref, "$a"));
        batch(true, plan);
        studio.setProperties(scene, ref, 0, Map.of("visible", false));
        refused("STALE_REVISION", () -> studio.batch(scene, 0, "Test", false, plan));
        context.layerService().setLayerLocked(context.layerService().getLayerEntity(0), true);
        refused("LAYER_LOCKED", () -> batch(true, plan));
        context.layerService().setLayerLocked(context.layerService().getLayerEntity(0), false);
        var meta = world.getMapper(EntityMetaComponent.class).get(oak);
        meta.kind = EntityKind.ANIMATION;
        world.getMapper(AnimationComponent.class).create(oak);
        refused("UNSUPPORTED_TARGET", () -> batch(false, plan));
        batch(false, List.of(edit(ref, Map.of("transform.rotation", 45))));
        history.undo();
        assertEquals(0, world.getMapper(TransformComponent.class).get(oak).rotationRad, 0);
        world.getMapper(AnimationComponent.class).remove(oak);
        meta.kind = EntityKind.SPRITE;
        meta.note = "x".repeat(4096);
        refused("DATA_LIMIT", () -> batch(false, java.util.Collections.nCopies(20,
                Map.of("operation", "duplicate_entity", "entityRef", ref))));
        meta.note = "";
        world.getMapper(GameObjectComponent.class).create(oak);
        refused("UNSUPPORTED_TARGET", () -> batch(false, plan));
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

    private Map<String, Object> transfer(String entity, String layer) {
        return Map.of("operation", "move_to_layer", "entityRef", entity, "targetLayerRef", layer);
    }

    private Map<String, Object> lock(String layer, boolean value) {
        return Map.of("operation", "set_layer_properties", "layerRef", layer, "properties", Map.of("locked", value));
    }

    private Map<String, Object> vegetation() {
        return Map.of("operation", "create_layer", "name", "Vegetation", "below", source, "resultRef", "$veg");
    }

    private List<?> grove() {
        return List.of(vegetation(), Map.of("operation", "set_layer_properties", "layerRef", "$veg",
                        "properties", Map.of("parallax", Map.of("enabled", true, "factorX", .8, "factorY", .8))),
                copy(ref, "$oakA"), transfer("$oakA", "$veg"),
                Map.of("operation", "reorder_layer", "layerRef", "$veg", "above", source),
                copy("$oakA", "$oakB"), lock("$veg", true));
    }

    @Test
    public void publicLabelsExposeOnlyTheBoundedLastComponent() {
        assertEquals("Oak", DisplayLabel.label("C:\\Project\\Oak"));
        assertEquals("Oak", DisplayLabel.label("/images/Oak"));
        assertEquals("Oak", DisplayLabel.label("Oak"));
        assertEquals("", DisplayLabel.label(""));
        var full = "x".repeat(256);
        assertEquals(full, DisplayLabel.label("a/" + full));
        assertEquals(full, DisplayLabel.label("b\\" + full + "x"));
    }

    @Test
    public void onlyDiscardedRedoRetiresStandaloneCopyReferencesAcrossSessions() {
        var observer = new StudioAutomation(documents, ctx -> true, () -> null, () -> false, null);
        var other = observer.scene(page).sceneRef();
        var result = studio.duplicate(scene, ref, 0, offset);
        world.process();
        var copy = (String) result.get("entityRef");
        var read = new Read(other, null);
        var rows = rows(observer.entities(read, new Filter(null, null, null), page), "entities");
        var handles = new SceneReferences(context);
        int stable = context.identityRegistry().getStableId(at(0, 576));
        String secondary = handles.issue(stable);
        history.undo();
        world.process();
        assertEquals(stable, handles.resolveKey(secondary));
        history.redo();
        world.process();
        entity(copy);
        for (var row : rows) {
            observer.entity(read, (String) row.get("entityRef"));
        }
        history.undo();
        world.process();
        studio.createLayer(scene, 4, "Discard redo", null, null);
        assertFalse(history.canRedo());
        refused("INVALID_REFERENCE", () -> handles.resolveKey(secondary));
        refused("INVALID_REFERENCE", () -> entity(copy));
        assertEquals("Oak", entity(ref).get("name"));
    }

    @Test
    public void rejectedPlanPreservesUndoAndBothDeletionPreviews() {
        var result = studio.setProperties(scene, ref, 0, Map.of("name", "Tree"));
        studio.deleteLayer(scene, decor, 1, true, null);
        studio.delete(scene, ref, 1, true, null);
        var invalid = List.of(vegetation(), transfer("$veg", decor));
        refused("ALIAS_TYPE", () -> batch(false, invalid));
        assertEquals(1, history.getCursor());
        studio.undo(scene, 1, (String) result.get("undoToken"));
        assertEquals("Oak", entity(ref).get("name"));

        studio.deleteLayer(scene, decor, 2, true, null);
        refused("ALIAS_TYPE", () -> batch(false, invalid));
        studio.deleteLayer(scene, decor, 2, false, List.of());
        studio.delete(scene, ref, 3, true, null);
        refused("INVALID_REFERENCE", () -> studio.moveToLayer(scene, ref, 3, decor));
        studio.delete(scene, ref, 3, false, List.of(ref));
    }

    private void replaceDecorBinding() {
        int layer = context.layerService().getLayerEntity(1);
        assertNotEquals(layer, context.identityRegistry().getStableId(layer));
        var ids = history.historyIds();
        ids.bind(layer, ids.allocateHistoryId());
    }

    private String currentDecor() {
        return (String) rows(studio.layers(read(), page), "layers").stream()
                .filter(row -> row.get("name").equals("Decor")).findFirst().orElseThrow().get("layerRef");
    }

    @Test
    public void filteredReadChecksHistoryBeforeIssuingAnyRows() {
        replaceDecorBinding();
        refused("INVALID_REFERENCE", () -> studio.entities(read(), new Filter(decor, null, null), page));
        var fresh = currentDecor();
        assertNotEquals(decor, fresh);
        assertTrue(rows(studio.entities(read(), new Filter(fresh, null, null), page), "entities").isEmpty());
    }

    @Test
    public void transferChecksHistoryBeforeUsingTheStableDestination() {
        replaceDecorBinding();
        refused("INVALID_REFERENCE", () -> studio.moveToLayer(scene, ref, 0, decor));
        assertEquals(0, world.getMapper(EntityIndexComponent.class).get(oak).layerIndex);
        studio.moveToLayer(scene, ref, 0, currentDecor());
        assertEquals(1, world.getMapper(EntityIndexComponent.class).get(oak).layerIndex);
    }

    @Test
    public void projectedTransfersCheckDestinationHistoryInBothModes() {
        replaceDecorBinding();
        for (boolean dry : List.of(true, false)) {
            refused("INVALID_REFERENCE", () -> batch(dry, List.of(transfer(ref, decor))));
        }
        var plan = List.of(transfer(ref, currentDecor()));
        batch(true, plan);
        batch(false, plan);
        assertEquals(1, world.getMapper(EntityIndexComponent.class).get(oak).layerIndex);
    }

    @Test
    public void layerCommandsAndConfirmationRejectReplacedHistoryBinding() {
        studio.deleteLayer(scene, decor, 0, true, null);
        replaceDecorBinding();
        refused("INVALID_REFERENCE", () -> studio.deleteLayer(scene, decor, 0, false, List.of()));
        refused("INVALID_REFERENCE", () -> studio.deleteLayer(scene, decor, 0, true, null));
        refused("INVALID_REFERENCE", () -> studio.setActiveLayer(scene, 0, decor));
        refused("INVALID_REFERENCE", () -> studio.createLayer(scene, 0, "Test", decor, null));
        refused("INVALID_REFERENCE", () -> studio.reorderLayer(scene, 0, source, decor, null));
        refused("INVALID_REFERENCE", () -> studio.setLayerProperties(scene, 0, decor,
                StudioAutomation.layerPatch(Map.of("visible", false))));
        var fresh = currentDecor();
        refused("PREVIEW_REQUIRED", () -> studio.deleteLayer(scene, fresh, 0, false, List.of()));
        studio.deleteLayer(scene, fresh, 0, true, null);
        studio.deleteLayer(scene, fresh, 0, false, List.of());
    }

    @Test
    public void postExecutionMismatchIsNotAValidationFailure() {
        history.setListener((undo, redo, label, next, dirty) -> {
            int id = context.layerService().getLayerEntity(1);
            context.layerService().setLayerLocked(id, false);
        });
        var error = assertThrows(BatchFailure.class, () -> batch(false, grove()));
        assertEquals(1, history.getMutationRevision());
        assertEquals(1, history.getCursor());
        assertEquals("OUTCOME_UNKNOWN", error.getMessage());
        assertEquals(-1, error.index);
        assertEquals("batch", error.operation);
        assertEquals("unknown", error.phase);
    }

    @Test
    public void publicationFailureDirtiesTheDocumentAndInvalidatesEarlierProofsAcrossSessions() {
        var observer = new StudioAutomation(documents, ctx -> true, () -> null, () -> {
            history.undo();
            return true;
        }, null);
        var otherScene = observer.scene(page).sceneRef();
        var previous = observer.createLayer(otherScene, 0, "Previous", null, null);
        var head = history.undoHead();
        var layer = (String) previous.get("layerRef");
        observer.deleteLayer(otherScene, layer, 1, true, null);
        history.markSaved();
        var calls = new IntArray();
        afterCommit = id -> {
            calls.add(id);
            if (calls.size == 1) {
                throw new IllegalStateException("Private renderer diagnostic");
            }
        };
        var error = assertThrows(Failure.class, () -> studio.duplicate(scene, ref, 1, offset));
        world.process();
        assertEquals(2, rows(studio.entities(read(), new Filter(null, null, "Oak"), page), "entities").size());
        var duplicate = history.undoHead();
        assertNotSame(head, duplicate);
        assertEquals(2, history.getCursor());
        assertEquals(2, history.getMutationRevision());
        assertEquals(1, history.getRecoveryFailures());
        refused("PREVIEW_REQUIRED", () -> observer.deleteLayer(otherScene, layer, 2, false, List.of()));
        assertEquals("OUTCOME_UNKNOWN", error.getMessage());
        assertTrue(history.isDirty());
        refused("UNDO_CONFLICT", () -> observer.undo(otherScene, 2, (String) previous.get("undoToken")));
        int stable = context.identityRegistry().getStableId(calls.first());
        long identity = history.historyIds().historyIdOfEntity(calls.first());
        history.undo();
        assertSame(head, history.undoHead());
        assertEquals(-1, context.identityRegistry().findByStableId(stable));
        assertEquals(-1, history.historyIds().entityOfHistoryId(identity));
        world.process();
        assertFalse(history.isDirty());
        assertEquals(3, history.getMutationRevision());
        history.redo();
        world.process();
        assertSame(duplicate, history.undoHead());
        assertEquals(4, history.getMutationRevision());
        assertEquals(2, calls.size);
        assertEquals(calls.peek(), context.identityRegistry().findByStableId(stable));
        assertEquals(calls.peek(), history.historyIds().entityOfHistoryId(identity));
        assertTrue(history.isDirty());
    }

    @Test
    public void uncertainPublicationRefreshesTheActualLayerWithoutReplayingTheEdit() {
        var flow = EventFlow.i();
        flow.flush();
        var orders = new IntArray();
        var layers = new IntArray();
        EventFlow.Listener<EventFlow.LayerOrderChanged> order = event -> orders.add(event.sourceTag());
        EventFlow.Listener<EventFlow.CurrentLayerChanged> active = event -> layers.add(event.layerEntityId());
        flow.subscribe(EventFlow.LayerOrderChanged.class, order);
        flow.subscribe(EventFlow.CurrentLayerChanged.class, active);
        try {
            var calls = new IntArray();
            afterCommit = id -> {
                calls.add(id);
                context.queueGraphVisuals().add(id);
                context.activateLayer(context.layerService().getLayerEntity(1));
                throw new IllegalStateException("Publication interrupted");
            };
            assertThrows(Failure.class, () -> studio.duplicate(scene, ref, 0, offset));
            flow.flush();
            assertEquals(1, orders.size);
            assertEquals(1, layers.size);
            assertEquals(context.layerService().getLayerEntity(1), layers.first());
            assertEquals(1, history.getCursor());
            assertEquals(1, history.getMutationRevision());
            assertArrayEquals(calls.toArray(), context.takeGraphVisuals().toArray());
            var command = history.undoHead();
            history.markSaved();
            flow.flush();
            assertEquals(1, orders.size);
            assertEquals(1, layers.size);
            history.undo();
            world.process();
            assertTrue(history.canRedo());
            assertEquals(0, history.getCursor());
            assertTrue(history.isDirty());
            assertThrows(IllegalStateException.class, history::redo);
            world.process();
            assertEquals(2, calls.size);
            assertSame(command, history.undoHead());
            assertEquals(3, history.getMutationRevision());
            assertFalse(history.isDirty());
            history.undo();
            world.process();
            assertEquals(1, rows(studio.entities(read(), new Filter(null, null, "Oak"), page), "entities").size());
        } finally {
            flow.unsubscribe(EventFlow.LayerOrderChanged.class, order);
            flow.unsubscribe(EventFlow.CurrentLayerChanged.class, active);
        }
    }

    @Test
    public void failedInverseQueuesOnlyTheSurvivingBindingWithoutCallingAfterCommit() {
        var ids = context.identityRegistry();
        var creator = new CreateEntityCommand(world, history.historyIds(), new Initializer() {
            @Override
            public void syncFrom(int source) {
                fail();
            }

            @Override
            public void init(int id) {
                ids.ensureStableId(id);
            }
        }, null);
        var children = List.<Command>of(creator, new CompositeCommand("No joints", List.of()));
        var prepared = new EntityGraphInstantiationService.PreparedCreation(
                new CompositeCommand("Copy", children), children, EntityGraphInstantiationResult.empty(), id -> fail());
        var graph = new GraphCreation(context, 0, 1, () -> prepared, result -> {
            throw new IllegalStateException("Binding interrupted");
        });
        var node = graph.steps().getFirst();
        var interrupted = new AtomicCommand.Step() {
            @Override
            public int index() {
                return node.index();
            }

            @Override
            public boolean matches(boolean after) {
                return node.matches(after);
            }

            @Override
            public Command command() {
                if (node.matches(true)) {
                    throw new IllegalStateException("Inverse interrupted");
                }
                return node.command();
            }
        };
        var command = new AtomicCommand("Copy", List.of(interrupted), graph);
        var failure = assertThrows(AtomicCommand.Failure.class, () -> history.execute(command));
        assertEquals("Binding interrupted", failure.getCause().getMessage());
        assertEquals("Inverse interrupted", failure.getCause().getSuppressed()[0].getCause().getMessage());
        assertFalse(history.canUndo());
        assertEquals(0, history.getMutationRevision());
        int survivor = creator.getCreatedEntityId();
        assertArrayEquals(new int[]{survivor}, context.takeGraphVisuals().toArray());
        assertNull(context.takeGraphVisuals());
        world.process();
        assertEquals(survivor, ids.findByStableId(ids.getStableId(survivor)));
    }

    @Test
    public void firstFailedVisualDoesNotStrandOtherCopiesOrTheirReferences() {
        create("Bush", 0, 40);
        var other = lookup("Bush");
        var calls = new IntArray();
        afterCommit = id -> {
            calls.add(id);
            if (calls.size == 1) {
                throw new IllegalStateException("Before enqueue");
            }
            context.queueGraphVisuals().add(id);
        };
        var failure = assertThrows(Failure.class,
                () -> studio.duplicateEntities(scene, List.of(ref, other), 0, offset));
        assertEquals("OUTCOME_UNKNOWN", failure.getMessage());
        assertEquals(2, calls.size);
        assertNotEquals(calls.first(), calls.peek());
        assertEquals(1, history.getCursor());
        world.process();
        int stable = context.identityRegistry().getStableId(calls.first());
        String copy = rows(studio.entities(read(), new Filter(null, null, "Oak"), page), "entities").stream()
                .map(item -> (String) item.get("entityRef")).filter(key -> !ref.equals(key)).findFirst().orElseThrow();
        history.undo();
        world.process();
        assertEquals(-1, context.identityRegistry().findByStableId(stable));
        history.redo();
        world.process();
        assertEquals(4, calls.size);
        assertEquals(calls.get(2), context.identityRegistry().findByStableId(stable));
        history.undo();
        world.process();
        studio.createLayer(scene, 4, "Other", null, null);
        assertFalse(history.canRedo());
        refused("INVALID_REFERENCE", () -> entity(copy));
    }

    @Test
    public void singleDuplicationUndoRetainsTheInvokedOperation() {
        checkDuplicationUndo(false);
    }

    @Test
    public void collectiveDuplicationUndoRetainsTheInvokedOperationForOneRoot() {
        checkDuplicationUndo(true);
    }

    private void checkDuplicationUndo(boolean collective) {
        var result = collective ? studio.duplicateEntities(scene, List.of(ref), 0, offset)
                : studio.duplicate(scene, ref, 0, offset);
        world.process();
        int copy = at(0, 576);
        var ids = history.historyIds();
        long binding = ids.historyIdOfEntity(copy);
        beforeUndo = () -> ids.bind(copy, ids.allocateHistoryId());
        var error = assertThrows(BatchFailure.class, () -> studio.undo(scene, 1, (String) result.get("undoToken")));
        assertEquals(collective ? "duplicate_entities" : "duplicate_entity", error.operation);
        assertEquals(0, error.index);
        assertEquals("CHILD_REJECTED", error.getMessage());
        assertEquals(1, history.getCursor());
        assertEquals(1, history.getMutationRevision());
        ids.bind(copy, binding);
    }

    @Test
    public void expirationFailureStillRetiresBothGenerationsAndReturnsToTheWitness() {
        var result = batch(false, grove());
        world.process();
        var originalHead = history.undoHead();
        var aliases = (Map<?, ?>) result.get("aliases");
        int a = context.identityRegistry().getStableId(at(1, 576));
        int b = context.identityRegistry().getStableId(at(1, 800));
        var expired = new IntArray();
        java.util.function.IntConsumer listener = key -> {
            expired.add(key);
            if (expired.size == 1) {
                throw new IllegalStateException("First observer");
            }
        };
        context.observeReferenceExpiry(listener);
        var error = assertThrows(BatchFailure.class,
                () -> studio.undo(scene, 1, (String) result.get("undoToken")));
        assertEquals("RECOVERY_FAILED", error.getMessage());
        assertEquals("unknown", error.phase);
        assertEquals(0, error.index);
        assertEquals(0, history.getCursor());
        assertEquals(2, history.getMutationRevision());
        assertEquals(3, expired.size);
        assertTrue(expired.contains(a));
        assertTrue(expired.contains(b));
        assertEquals(-1, context.identityRegistry().findByStableId(a));
        assertEquals(-1, context.identityRegistry().findByStableId(b));
        assertEquals(context.layerService().getLayerEntity(0), context.selectionService().getActivelayerId());
        world.process();
        history.redo();
        world.process();
        assertSame(originalHead, history.undoHead());
        assertEquals(at(1, 576), context.identityRegistry().findByStableId(a));
        assertEquals(at(1, 800), context.identityRegistry().findByStableId(b));
        refused("INVALID_REFERENCE", () -> entity((String) aliases.get("$oakA")));
        refused("INVALID_REFERENCE", () -> entity((String) aliases.get("$oakB")));
        history.undo();
        assertEquals(6, expired.size);
        java.lang.ref.Reference.reachabilityFence(listener);
    }

    @Test
    public void failedDetachCompensationKeepsTheSelectedIncarnation() throws Exception {
        studio.duplicate(scene, ref, 0, offset);
        world.process();
        int copy = at(0, 576);
        context.selectionService().selectOnly(copy);
        var ids = history.historyIds();
        long binding = ids.historyIdOfEntity(copy);
        int stable = context.identityRegistry().getStableId(copy);
        interruptHead(0, true, false);
        assertEquals(copy, ids.entityOfHistoryId(binding));
        world.process();
        assertEquals(copy, context.identityRegistry().findByStableId(stable));
        assertEquals(copy, context.selectionService().getFirstSelectedEntityId());
        history.undo();
        world.process();
        assertEquals(-1, context.identityRegistry().findByStableId(stable));
        history.redo();
        world.process();
        assertEquals(at(0, 576), ids.entityOfHistoryId(binding));
    }

    @Test
    public void interruptedCollectiveRedoRetiresOnlyItsOwnCreation() throws Exception {
        studio.duplicateEntities(scene, List.of(ref), 0, offset);
        world.process();
        int stable = context.identityRegistry().getStableId(at(0, 576));
        interruptHead(0, false, false);
        assertEquals(-1, context.identityRegistry().findByStableId(stable));
        world.process();
        assertEquals(-1, context.identityRegistry().findByStableId(stable));
        assertEquals(oak, at(0, 352));
        assertTrue(history.canRedo());
        history.redo();
        world.process();
        assertEquals(at(0, 576), context.identityRegistry().findByStableId(stable));
    }

    @Test
    public void transferRepairPrecedesRelockingAndPreservesManagedOrder() throws Exception {
        batch(false, grove());
        world.process();
        int copy = at(1, 576);
        int z = world.getMapper(EntityIndexComponent.class).get(copy).zIndex;
        interruptHead(3, true, false);
        assertEquals(copy, at(1, 576));
        world.process();
        assertEquals(z, world.getMapper(EntityIndexComponent.class).get(copy).zIndex);
        assertEquals(copy, at(1, 576));
        assertTrue(context.layerProperties().read(context.layerProperties().target(context.layerService().getLayerEntity(1))).locked());
        history.undo();
        assertEquals(2, context.layerService().count());
        world.process();
        history.redo();
        world.process();
        assertEquals(1, history.getCursor());
        at(1, 576);
    }

    @Test
    public void alreadyReattachedGraphDoesNotRunAnotherInverse() throws Exception {
        studio.duplicate(scene, ref, 0, offset);
        world.process();
        int copy = at(0, 576);
        interruptHead(0, true, true);
        world.process();
        assertEquals(copy, at(0, 576));
        history.undo();
        assertEquals(0, history.getCursor());
    }

    @Test
    public void lockUndoCanRepairBeforeReversingEarlierWrites() throws Exception {
        batch(false, List.of(lock(decor, true)));
        interruptHead(0, true, false);
        world.process();
        int layer = context.layerService().getLayerEntity(1);
        assertTrue(context.layerProperties().read(context.layerProperties().target(layer)).locked());
        history.undo();
        assertFalse(context.layerProperties().read(context.layerProperties().target(layer)).locked());
    }

    // Decorate a real prepared operation in a private command. Leave the actual history head untouched.
    @SuppressWarnings("unchecked")
    private void interruptHead(int operation, boolean undo, boolean late) throws Exception {
        var head = (AtomicCommand) history.undoHead();
        var children = AtomicCommand.class.getDeclaredField("steps");
        var completion = AtomicCommand.class.getDeclaredField("completion");
        children.setAccessible(true);
        completion.setAccessible(true);
        var steps = new java.util.ArrayList<>((List<AtomicCommand.Step>) children.get(head));
        var step = steps.stream().filter(s -> s.index() == operation).findFirst().orElseThrow();
        if (!undo) {
            history.undo();
            world.process();
        }
        int[] calls = {0};
        steps.set(steps.indexOf(step), new AtomicCommand.Step() {
            public int index() {
                return operation;
            }

            public boolean matches(boolean after) {
                return step.matches(after);
            }

            public boolean repair(boolean applied) {
                return step.repair(applied);
            }

            public Command command() {
                return new Command() {
                    public String label() {
                        return "Interrupted";
                    }

                    public void redo() {
                        interrupt(false);
                    }

                    public void undo() {
                        interrupt(true);
                    }

                    private void interrupt(boolean reverse) {
                        calls[0]++;
                        if (reverse == undo || late) {
                            if (reverse) {
                                step.command().undo();
                            } else {
                                step.command().redo();
                            }
                        }
                        throw new IllegalStateException(reverse == undo ? "write" : "inverse");
                    }
                };
            }
        });
        var test = new AtomicCommand("Interrupted", steps, (AtomicCommand.Completion) completion.get(head));
        long revision = history.getMutationRevision();
        var failure = assertThrows(AtomicCommand.Failure.class, () -> {
            if (undo) {
                test.undo();
            } else {
                test.redo();
            }
        });
        assertEquals(2, calls[0]);
        assertEquals("write", failure.getCause().getMessage());
        assertEquals("inverse", failure.getCause().getSuppressed()[0].getCause().getMessage());
        assertFalse(failure.recoveryFailed);
        assertEquals(revision, history.getMutationRevision());
        if (undo) {
            assertSame(head, history.undoHead());
        }
    }

    @Test
    public void groveUsesOneTokenAndSurvivesOneHundredHistoryCycles() {
        int initial = context.sceneMeta().nextEntityStableId;
        var dry = batch(true, grove());
        assertFalse(dry.containsKey("undoToken"));
        assertFalse(dry.containsKey("aliases"));
        assertEquals("$oakA", rows(dry, "operations").get(2).get("resultRef"));
        assertEquals(initial, context.sceneMeta().nextEntityStableId);
        assertEquals(2, context.layerService().count());
        var result = batch(false, grove());
        assertEquals(dry.get("cost"), result.get("cost"));
        assertEquals(2, ((Map<?, ?>) result.get("cost")).get("copies"));
        var aliases = (Map<?, ?>) result.get("aliases");
        String layer = (String) ((Map<?, ?>) result.get("layerAliases")).get("$veg");
        assertEquals(layer, rows(result, "operations").get(3).get("layerRef"));
        int a = context.identityRegistry().getStableId(at(1, 576));
        int b = context.identityRegistry().getStableId(at(1, 800));
        var logical = new games.pixscape.studio.service.zorder.LayerLogicalOrderService(world);
        for (int i = 0; i < 100; i++) {
            world.process();
            assertEquals(1, history.getCursor());
            assertEquals(2 * i + 1, history.getMutationRevision());
            assertEquals(oak, at(0, 352));
            assertEquals(at(1, 576), context.identityRegistry().findByStableId(a));
            assertEquals(at(1, 800), context.identityRegistry().findByStableId(b));
            assertEquals(List.of(b, a), logical.derive(1).items().stream()
                    .map(item -> context.identityRegistry().getStableId(item.entityId())).toList());
            assertEquals(context.layerService().getLayerEntity(1), context.selectionService().getActivelayerId());
            if (i == 0) {
                var response = (LayerUndone) studio.undo(scene, 1, (String) result.get("undoToken"));
                assertFalse(response.exists());
            } else {
                history.undo();
            }
            world.process();
            assertEquals(0, history.getCursor());
            assertEquals(2 * i + 2, history.getMutationRevision());
            assertEquals(2, context.layerService().count());
            assertEquals(oak, at(0, 352));
            assertEquals(-1, context.identityRegistry().findByStableId(a));
            assertEquals(-1, context.identityRegistry().findByStableId(b));
            assertEquals(context.layerService().getLayerEntity(0), context.selectionService().getActivelayerId());
            history.redo();
        }
        world.process();
        refused("INVALID_REFERENCE", () -> entity((String) aliases.get("$oakA")));
        refused("INVALID_REFERENCE", () -> entity((String) aliases.get("$oakB")));
        refused("INVALID_REFERENCE", () -> batch(true, List.of(lock(layer, false))));
    }

    @Test
    public void transferUsesProjectedRightsAndRejectsLateErrorsWithoutConsumingUndo() {
        var layers = context.layerService();
        layers.setLayerLocked(layers.getLayerEntity(1), true);
        var plan = List.of(lock(decor, false), transfer(ref, decor), lock(decor, true));
        batch(true, plan);
        var result = batch(false, plan);
        assertEquals(oak, at(1, 352));
        for (boolean dry : List.of(true, false)) {
            refused("LAYER_LOCKED", () -> batch(dry, List.of(transfer(ref, source))));
            var failure = assertThrows(BatchFailure.class, () -> batch(dry,
                    List.of(lock(decor, false), transfer(ref, source), lock(source, true), copy(ref, "$x"))));
            assertEquals("LAYER_LOCKED", failure.getMessage());
            assertEquals(3, failure.index);
            refused("LAYER_LOCKED", () -> batch(dry,
                    List.of(lock(decor, false), lock(source, true), transfer(ref, source))));
            refused("ALIAS_TYPE", () -> batch(dry, List.of(vegetation(), transfer("$veg", decor))));
            refused("ALIAS_TYPE", () -> batch(dry, List.of(copy(ref, "$a"), transfer(ref, "$a"))));
            refused("DUPLICATE_ALIAS", () -> batch(dry, List.of(vegetation(), copy(ref, "$veg"))));
        }
        studio.undo(scene, 1, (String) result.get("undoToken"));
        assertEquals(oak, at(0, 352));
        refused("LAYER_LOCKED", () -> batch(true, List.of(transfer(ref, decor))));
    }

    @Test
    public void unrevisionedForeignRootPreventsRemovalAndManualActivationSurvivesUndo() {
        var result = batch(false, List.of(vegetation(), transfer(ref, "$veg"), copy(ref, "$a")));
        world.process();
        int manual = context.layerService().getLayerEntity(2);
        context.selectionService().setActivelayerId(manual);
        int foreign = create("Foreign", 0, 100);
        world.process();
        var token = (String) result.get("undoToken");
        refused("UNDO_CONFLICT", () -> studio.undo(scene, 1, token));
        assertEquals(foreign, at(0, 0));
        assertEquals(oak, at(0, 352));
        world.getMapper(EntityIndexComponent.class).get(foreign).layerIndex = 2;
        studio.undo(scene, 1, token);
        world.process();
        assertEquals(manual, context.selectionService().getActivelayerId());
        assertEquals(foreign, at(1, 0));
        assertEquals(oak, at(0, 352));
    }

    @Test
    public void saturatedDestinationMatchesNativeMoveAndNoopRetainsUndo() {
        int max = games.pixscape.runtime.render.SortKey64.MAX_Z;
        int a = create("A", 1, max);
        int b = create("B", 1, max);
        int c = create("C", 1, 7);
        create("D", 0, 50);
        world.process();
        var indices = world.getMapper(EntityIndexComponent.class);
        var nativeMove = studio.moveToLayer(scene, ref, 0, decor);
        var expected = List.of(indices.get(a).zIndex, indices.get(b).zIndex, indices.get(c).zIndex, indices.get(oak).zIndex);
        history.undo();
        var result = batch(false, List.of(transfer(ref, decor)));
        var row = rows(result, "operations").getFirst();
        for (var key : List.of("previousOrder", "order", "previousZ", "zIndex", "previousLayerRef", "layerRef")) {
            assertEquals(key, nativeMove.get(key), row.get(key));
        }
        assertEquals(expected, List.of(indices.get(a).zIndex, indices.get(b).zIndex, indices.get(c).zIndex, indices.get(oak).zIndex));
        assertEquals(false, batch(false, List.of(transfer(ref, decor))).get("changed"));
        indices.get(a).zIndex++;
        refused("UNDO_CONFLICT", () -> studio.undo(scene, 3, (String) result.get("undoToken")));
        indices.get(a).zIndex--;
        studio.undo(scene, 3, (String) result.get("undoToken"));
        assertEquals(max, indices.get(a).zIndex);
        assertEquals(max, indices.get(b).zIndex);
        assertEquals(7, indices.get(c).zIndex);
        assertEquals(30, indices.get(oak).zIndex);
    }

    @Test
    public void projectionsFollowOriginalsAndCrossLinkedAliasesThroughSeveralReorders() {
        int bush = create("Bush", 1, 30);
        String other = lookup("Bush");
        geometry(bush, 20, 20);
        geometry(oak, 20, 20);
        link(oak, bush);
        link(bush, oak);
        var move = Map.of("operation", "transform_entities", "mode", "TRANSLATE",
                "entityRefs", List.of("$aa", "$bb"), "dx", 7, "dy", 8);
        var actions = List.of(Map.of("operation", "create_layer", "below", source, "name", "Main", "resultRef", "$veg"),
                Map.of("operation", "reorder_layer", "layerRef", decor, "below", "$veg"),
                transfer(ref, "$veg"), pair(ref, other, "$a", "$b"), transfer("$b", "$veg"),
                Map.of("operation", "reorder_layer", "layerRef", "$veg", "above", source),
                pair("$a", "$b", "$aa", "$bb"), align("PACK_HORIZONTAL", "$aa", "$bb"), move);
        var dry = batch(true, actions);
        assertEquals(List.of("$a", "$b"), rows(dry, "operations").get(3).get("resultRefs"));
        var result = batch(false, actions);
        assertEquals(dry.get("cost"), result.get("cost"));
        assertEquals(rows(dry, "operations").getLast(), rows(result, "operations").getLast());
        var expected = cascadeModel();
        for (int i = 0; i < 3; i++) {
            world.process();
            assertEquals(expected, cascadeModel());
            if (i == 0) {
                studio.undo(scene, 1, (String) result.get("undoToken"));
            } else {
                history.undo();
            }
            world.process();
            assertEquals(oak, at(0, 352));
            assertEquals(bush, at(1, 0));
            assertEquals(oak, linked(bush));
            assertEquals(bush, linked(oak));
            if (i < 2) {
                history.redo();
            }
        }

        // Replay the same operations through the independent standalone tools on the restored fixture.
        var layers = rows(studio.layers(read(), page), "layers");
        String main = (String) layers.getLast().get("layerRef");
        var added = studio.createLayer(scene, history.getMutationRevision(), "Main", null, main);
        String veg = (String) added.get("layerRef");
        world.process();
        main = (String) rows(studio.layers(read(), page), "layers").get(1).get("layerRef");
        studio.reorderLayer(scene, history.getMutationRevision(), decor, null, veg);
        studio.moveToLayer(scene, ref, history.getMutationRevision(), veg);
        var first = nativePair(ref, other);
        studio.moveToLayer(scene, first.getLast(), history.getMutationRevision(), veg);
        studio.reorderLayer(scene, history.getMutationRevision(), veg, main, null);
        var second = nativePair(first.getFirst(), first.getLast());
        studio.align(scene, history.getMutationRevision(), second, "PACK_HORIZONTAL", null);
        studio.transform(scene, history.getMutationRevision(),
                Map.of("mode", "TRANSLATE", "entityRefs", second, "dx", 7, "dy", 8));
        assertEquals(expected, cascadeModel());
    }

    private List<String> nativePair(String first, String second) {
        var result = studio.duplicateEntities(scene, List.of(first, second),
                history.getMutationRevision(), new Position(100, 0));
        world.process();
        return rows(result, "copies").stream().map(row -> (String) row.get("entityRef")).toList();
    }

    private List<String> cascadeModel() {
        var ids = new IntArray();
        var result = new java.util.ArrayList<String>();
        context.identityRegistry().collectIndexedEntityIds(ids);
        var poses = world.getMapper(TransformComponent.class);
        for (int id : ids.toArray()) {
            var index = world.getMapper(EntityIndexComponent.class).getSafe(id, null);
            if (index != null) {
                int peer = linked(id);
                assertEquals(id, linked(peer));
                var pose = poses.get(id);
                result.add(index.layerIndex + "/" + index.zIndex + "/" + pose.x + "/" + pose.y + "/" + poses.get(peer).x);
            }
        }
        assertEquals(6, result.size());
        return result.stream().sorted().toList();
    }

    @Test
    public void mixedWorkLimitsIncludeNonTargetsAndRepeatedVisits() {
        for (int i = 1; i < 16; i++) {
            create("A" + i, 0, i);
        }
        world.process();
        var steps = java.util.Collections.nCopies(128, transfer(ref, source));
        assertEquals(false, batch(false, steps).get("changed"));
        create("Extra", 0, 100);
        world.process();
        refused("CONTENT_LIMIT", () -> batch(true, steps));
        for (int i = 17; i < SceneBatch.MAX_CONTENT; i++) {
            create("B" + i, 1, i);
        }
        world.process();
        assertEquals(true, batch(true, List.of(vegetation())).get("changed"));
        refused("CONTENT_LIMIT", () -> batch(false, List.of(vegetation(), copy(ref, "$a"))));
        create("One more", 1, 0);
        world.process();
        refused("CONTENT_LIMIT", () -> batch(true, List.of(vegetation())));
    }

    @Test
    public void mixedRightsCoverReusedTargetsAndProjectedPlacementOnInitiallyLockedLayers() {
        int b = create("Bush", 0, 60);
        geometry(oak, 20, 20);
        geometry(b, 20, 20);
        String other = lookup("Bush");
        var layers = context.layerService();
        var align = align("LEFT", ref, other);
        layers.setLayerLocked(layers.getLayerEntity(0), true);
        var result = batch(false, List.of(lock(source, false), align, lock(source, true)));
        assertEquals(true, result.get("changed"));
        studio.undo(scene, 1, (String) result.get("undoToken"));
        assertEquals(oak, at(0, 352));
        for (var operation : List.of(align, edit(ref, Map.of("name", "New")), copy(ref, "$a"), transfer(ref, decor))) {
            refused("LAYER_LOCKED", () -> batch(false,
                    List.of(lock(source, false), transfer(ref, source), lock(source, true), operation)));
        }
        assertTrue(history.canRedo());
        refused("INVALID_REFERENCE", () -> studio.batch("foreign", 2, "Test", true, grove()));
        refused("INVALID_OPERATION", () -> batch(false, List.of(vegetation(),
                Map.of("operation", "set_active_layer", "layerRef", "$veg"))));
        refused("INVALID_OPERATION", () -> batch(true, List.of(vegetation(),
                Map.of("operation", "delete_entity", "entityRef", ref, "previewOnly", false))));
    }

    @Test
    public void copiedRepresentativeAndExternalReferenceAreGuarded() {
        var result = batch(false, List.of(copy(ref, "$a"), transfer("$a", decor)));
        world.process();
        int copy = at(1, 576);
        link(oak, copy);
        String token = (String) result.get("undoToken");
        refused("OBJECT_REFERENCE_IN_USE", () -> studio.undo(scene, 1, token));
        world.getMapper(CustomPropertiesComponent.class).remove(oak);
        var response = (Undone) studio.undo(scene, 1, token);
        assertFalse(response.exists());
        assertEquals(((Map<?, ?>) result.get("aliases")).get("$a"), response.entityRef());
        assertEquals(oak, at(0, 352));
    }

    @Test
    public void projectedSpatialDestinationUsesTheOriginalBindingAfterInsertion() {
        var actors = context.layerService().getLayerEntity(0);
        world.getMapper(LayerComponent.class).get(actors).spatialEnabled = true;
        var footprints = world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class);
        footprints.create(oak);
        world.process();
        for (boolean dry : List.of(true, false)) {
            refused("MOVE_REJECTED", () -> batch(dry, List.of(vegetation(), transfer(ref, "$veg"))));
        }
        var plan = List.of(vegetation(), copy(ref, "$copy"));
        assertEquals(true, batch(true, plan).get("changed"));
        var result = batch(false, plan);
        world.process();
        assertTrue(footprints.has(at(1, 576)));
        studio.undo(scene, 1, (String) result.get("undoToken"));
        assertEquals(oak, at(0, 352));
    }

    @Test
    public void deletedAnchorAndComplexRootsRejectBothModesBeforeMutation() {
        studio.deleteLayer(scene, decor, 0, true, null);
        var removed = studio.deleteLayer(scene, decor, 0, false, List.of());
        for (boolean dry : List.of(true, false)) {
            refused("INVALID_REFERENCE", () -> batch(dry, List.of(vegetation(),
                    Map.of("operation", "reorder_layer", "layerRef", "$veg", "above", decor))));
        }
        var restored = (LayerUndone) studio.undo(scene, 1, (String) removed.get("undoToken"));
        world.process();
        var actions = List.of(vegetation(), transfer(ref, restored.layerRef()));
        world.getMapper(PhysicsBodyComponent.class).create(oak);
        refused("UNSUPPORTED_TARGET", () -> batch(true, actions));
        world.getMapper(PhysicsBodyComponent.class).remove(oak);
        world.getMapper(GameObjectComponent.class).create(oak);
        refused("UNSUPPORTED_TARGET", () -> batch(false, actions));
        world.getMapper(GameObjectComponent.class).remove(oak);
        world.getMapper(TiledLayerComponent.class).create(oak);
        refused("UNSUPPORTED_TARGET", () -> batch(true, actions));
        assertTrue(history.canRedo());
    }

    @Test
    public void selectedAnimationKeepsIdentityAcrossProjectedMovesAndLateRefusal() {
        world.getMapper(EntityMetaComponent.class).get(oak).kind = EntityKind.ANIMATION;
        world.getMapper(AnimationComponent.class).create(oak);
        world.process();
        studio.select(scene, 0, List.of(ref));
        var selection = studio.selection(read(), page).get("primaryRef");
        var plan = List.of(vegetation(), transfer(ref, "$veg"), transfer(ref, decor), lock(decor, true));
        batch(true, plan);
        var invalid = new java.util.ArrayList<>(plan);
        invalid.add(transfer(ref, source));
        refused("LAYER_LOCKED", () -> batch(false, invalid));
        assertEquals(selection, studio.selection(read(), page).get("primaryRef"));
        var result = batch(false, plan);
        assertEquals(oak, at(2, 352));
        assertEquals(selection, studio.selection(read(), page).get("primaryRef"));
        studio.undo(scene, 1, (String) result.get("undoToken"));
        assertEquals(selection, studio.selection(read(), page).get("primaryRef"));
        assertEquals(oak, at(0, 352));
    }

    @Test
    public void keyboardUndoRetiresMixedHandlesAcrossSessionsEvenWithoutAnInterveningRead() {
        var observer = new StudioAutomation(documents, ctx -> true, () -> null, () -> false, null);
        var secondary = observer.scene(page).sceneRef();
        var result = batch(false, grove());
        world.process();
        var read = new Read(secondary, 1L);
        var items = rows(observer.entities(read, new Filter(null, null, "Oak"), page), "entities");
        var copy = items.stream().filter(row -> row.get("layerIndex").equals(1)).findFirst().orElseThrow();
        var former = (String) copy.get("entityRef");
        var layer = (String) copy.get("layerRef");
        var original = items.stream().filter(row -> row.get("layerIndex").equals(0)).findFirst().orElseThrow();
        history.undo();
        world.process();
        history.redo();
        world.process();
        var current = new Read(secondary, 3L);
        refused("INVALID_REFERENCE", () -> observer.entity(current, former));
        refused("INVALID_REFERENCE", () -> observer.setActiveLayer(secondary, 3, layer));
        refused("INVALID_REFERENCE", () -> entity((String) ((Map<?, ?>) result.get("aliases")).get("$oakA")));
        observer.entity(current, (String) original.get("entityRef"));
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
    public void layerDeletionTracksNestedObjectsAndCrossLayerJointThroughRecycledSlots() {
        var ids = context.identityRegistry();
        var group = world.getMapper(GameObjectComponent.class);
        var members = world.getMapper(GameObjectMemberComponent.class);
        int root = create("Grove", 1, 21);
        int branch = create("Branch", 0, 3);
        int leaf = create("Leaf", 0, 4);
        int peer = create("Peer", 1, 5);
        group.create(root);
        group.create(branch);
        members.create(branch).parentStableId = ids.getStableId(root);
        members.create(leaf).parentStableId = ids.getStableId(branch);
        link(root, peer);
        link(peer, leaf);
        context.sceneMeta().physicsEnabled = true;
        for (int body : List.of(leaf, oak)) {
            world.getMapper(PhysicsBodyComponent.class).create(body).type = PhysicsBodyComponent.DYNAMIC;
            var shape = new PhysicsShapeData();
            shape.physicsShapeId = physics.allocateNewPhysicsShapeId();
            shape.geometry = new PhysicsGeometryData();
            shape.geometry.halfWidth = shape.geometry.halfHeight = 3;
            world.getMapper(PhysicsShapesComponent.class).create(body).shapes.add(shape);
        }
        int joint = world.create();
        var joints = world.getMapper(PhysicsJointComponent.class);
        var distance = joints.create(joint);
        distance.aEid = leaf;
        distance.bEid = oak;
        distance.type = PhysicsJointComponent.TYPE_DISTANCE;
        world.getMapper(PhysicsDistanceJointComponent.class).create(joint).lengthM = 2;
        ids.ensureStableId(joint);
        int rootKey = ids.getStableId(root);
        int jointKey = ids.getStableId(joint);
        int leafKey = ids.getStableId(leaf);
        world.process();
        var custom = world.getMapper(CustomPropertiesComponent.class);
        custom.create(oak).properties = new PropertySet().putClass("outer", "Box",
                new PropertySet().putObjectStableId("inner", leafKey));
        refused("OBJECT_REFERENCE_IN_USE", () -> studio.deleteLayer(scene, decor, 0, true, null));
        custom.remove(oak);
        context.layerService().setLayerLocked(context.layerService().getLayerEntity(0), true);
        refused("LAYER_LOCKED", () -> studio.deleteLayer(scene, decor, 0, true, null));
        context.layerService().setLayerLocked(context.layerService().getLayerEntity(0), false);
        var sel = context.selectionService();
        sel.replaceSelection(IntArray.with(oak, peer), games.pixscape.studio.service.SelectionService.SelectionSource.TREE);
        var before = studio.deleteLayer(scene, decor, 0, true, null);
        var rows = rows(before, "affected");
        assertEquals(5, rows.size());
        assertEquals(2, rows.stream().filter(r -> "descendant".equals(r.get("role"))).count());
        assertEquals(1, rows.stream().filter(r -> "dependency".equals(r.get("role"))).count());
        var removed = rows.stream().map(r -> r.get("entityRef")).toList();
        var result = studio.deleteLayer(scene, decor, 0, false, removed);
        assertTrue(sel.isOnlySelected(oak));
        world.process();
        int unrelated = create("Other", 0, 10);
        world.process();
        for (var old : removed) {
            assertThrows(Failure.class, () -> entity((String) old));
        }
        for (int i = 0; i < 3; i++) {
            assertEquals(-1, ids.findByStableId(jointKey));
            if (i == 0) {
                var layers = context.layerService();
                layers.setLayerLocked(layers.getLayerEntity(0), true);
                refused("UNDO_CONFLICT", () -> studio.undo(scene, 1, (String) result.get("undoToken")));
                layers.setLayerLocked(layers.getLayerEntity(0), false);
                studio.undo(scene, 1, (String) result.get("undoToken"));
            } else {
                history.undo();
            }
            world.process();
            int restored = ids.findByStableId(rootKey);
            int restoredLeaf = ids.findByStableId(leafKey);
            assertEquals(restoredLeaf, linked(linked(restored)));
            assertEquals(restoredLeaf, joints.get(ids.findByStableId(jointKey)).aEid);
            assertEquals(oak, joints.get(ids.findByStableId(jointKey)).bEid);
            assertEquals(1, context.layerService().getEffectiveLayerIndex(restoredLeaf));
            assertTrue(ids.getStableId(unrelated) > 0);
            history.redo();
            world.process();
        }
    }

    @Test
    public void entityAndLayerPreviewsAreIndependent() {
        int child = create("Branch", 0, 1);
        world.getMapper(GameObjectComponent.class).create(oak);
        world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId = context.identityRegistry().getStableId(oak);
        world.process();
        var preview = studio.delete(scene, ref, 0, true, null);
        studio.deleteLayer(scene, decor, 0, true, null);
        var refs = rows(preview, "affected").stream().map(r -> r.get("entityRef")).toList();
        assertEquals(true, studio.delete(scene, ref, 0, false, refs).get("changed"));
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
        String neighbor = lookupAfterCreate("Neighbor");
        refused("FORWARD_LIGHT_LIMIT", () -> studio.duplicateEntities(scene, List.of(neighbor, ref), 0, offset));
        assertTrue(context.sceneMeta().forwardLighting);
        assertEquals(2, studio.scene(page).entityTotal());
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
