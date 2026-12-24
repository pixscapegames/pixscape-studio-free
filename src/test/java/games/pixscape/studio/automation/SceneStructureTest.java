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
                    case "placement" -> new games.pixscape.studio.service.EntityPlacementService(
                            world, context.selectionService(), () -> null);
                    case "validateDuplicateAssets" -> null;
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
                new SceneBatch.Edit(new SceneBatch.Created(1), Map.of(EntityPropertyService.Field.ORIGIN_X, 50f)),
                new SceneBatch.Duplicate(new SceneBatch.Created(1), 5, 0));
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
        int id = context.identityRegistry().findByStableId(result.created().get(3));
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
