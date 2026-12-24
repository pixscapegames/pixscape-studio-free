package games.pixscape.studio.service.property;

import com.artemis.World;
import com.artemis.WorldConfigurationBuilder;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.DimensionsComponent;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.ParticleEmitterComponent;
import games.pixscape.runtime.component.RenderRepeatComponent;
import games.pixscape.runtime.component.TiledMapComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.component.VisibilityComponent;
import games.pixscape.runtime.component.light.ConeLightComponent;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static games.pixscape.studio.service.property.EntityPropertyService.*;
import static games.pixscape.studio.service.property.EntityPropertyService.Field.*;
import static games.pixscape.studio.service.property.EntityPropertyService.Status.*;
import static org.junit.Assert.*;

/** Real document and command stack, without a Stage, a UI skin or an MCP session. */
public class EntityPropertyServiceTest {
    private final SceneEditorContext context = new SceneEditorContext("scene", new StudioEditingModeService());
    private final World world = new World(new WorldConfigurationBuilder()
            .with(new DirtyTrackerSystem(32), new GameObjectHierarchySystem(32)).build());
    private final HistoryManager history = context.historyManager();
    private int id;
    private TransformComponent transform;
    private EntityPropertyService.Target target;

    @Before
    public void open() {
        context.initializeWorld(world, new TiledAllocatorService(), new SceneMeta());
        context.layerService().addLayerTop("Layer");
        context.attached();
        id = create();
        transform = world.getMapper(TransformComponent.class).get(id);
        transform.x = 50;
        transform.y = 90;
        transform.originX = 7;
        transform.originY = 19;
        world.getMapper(AssetRefComponent.class).create(id);
        world.getMapper(VisibilityComponent.class).create(id).visible = true;
        world.process();
        target = context.entityProperties().target(id);
        history.markSaved();
    }

    private int create() {
        int entity = world.create();
        context.identityRegistry().ensureStableId(entity);
        context.identityRegistry().setName(entity, "Test");
        world.getMapper(EntityIndexComponent.class).create(entity).layerIndex = 0;
        var t = world.getMapper(TransformComponent.class).create(entity);
        t.scaleX = t.scaleY = 1;
        return entity;
    }

    @After
    public void close() {
        context.dispose();
        EventFlow.i().flush();
    }

    @Test
    public void discoveryIsTypedAndDoesNotMaterializeMissingState() {
        var selection = context.selectionService();
        int other = create();
        var missing = context.entityProperties().target(other);
        assertEquals(12, KEYS.stream().map(Key::id).distinct().count());
        for (var key : KEYS) {
            var property = missing.describe(key);
            assertSame(key, property.key());
            if (property.applicable()) {
                assertTrue(key.type().isInstance(property.value()));
            }
        }
        assertFalse(missing.describe(VISIBLE).applicable());
        assertFalse(missing.describe(WIDTH).applicable());
        assertFalse(world.getMapper(VisibilityComponent.class).has(other));
        assertFalse(world.getMapper(DimensionsComponent.class).has(other));
        assertEquals(-1L, history.historyIds().historyIdOfEntity(other));
        assertEquals(-1L, history.historyIds().historyIdOfEntity(id));
        assertEquals(0, selection.getSelectionSnapshot().size);
        assertEquals(0, history.getMutationRevision());
        assertFalse(history.isDirty());
        assertFalse(history.canUndo());
        assertEquals("transform.x", X.id());
        assertEquals(Unit.WORLD_MINUS_ORIGIN, target.describe(X).unit());
        assertEquals(43f, target.describe(X).value(), 0);
        assertEquals(71f, target.describe(Y).value(), 0);
    }

    @Test
    public void asymmetricOriginsRoundTripAndEachEditIsOneCommand() {
        assertEquals(APPLIED, target.write(X, 10f).status());
        assertEquals(APPLIED, target.write(Y, 30f).status());
        assertEquals(17f, transform.x, 0);
        assertEquals(49f, transform.y, 0);
        assertEquals(APPLIED, target.write(ORIGIN_X, 4f).status());
        assertEquals(13f, target.describe(X).value(), 0);
        assertEquals(APPLIED, target.write(ORIGIN_Y, 2f).status());
        assertEquals(47f, target.describe(Y).value(), 0);
        assertEquals(APPLIED, target.write(SCALE_X, -2f).status());
        assertEquals(5, history.getCursor());
        assertEquals(5, history.getMutationRevision());
        for (int i = 0; i < 5; i++) {
            history.undo();
        }
        assertFalse(history.isDirty());
        assertEquals(43f, target.describe(X).value(), 0);
        assertEquals(71f, target.describe(Y).value(), 0);
        for (int i = 0; i < 5; i++) {
            history.redo();
        }
        assertEquals(-2, transform.scaleX, 0);
        assertEquals(15, history.getMutationRevision());
    }

    @Test
    public void rotationUsesEditorDegreesAndRestoresRepeatAtomically() {
        var repeat = world.getMapper(RenderRepeatComponent.class);
        repeat.create(id).repeatX = true;
        assertEquals(APPLIED, target.write(ROTATION, 90f).status());
        assertEquals(1.5 * Math.PI, transform.rotationRad, .00001);
        assertEquals(90f, target.describe(ROTATION).value(), .0001f);
        assertFalse(repeat.has(id));
        assertEquals(1, history.getCursor());
        history.undo();
        assertTrue(repeat.get(id).repeatX);
        assertEquals(0f, transform.rotationRad, 0);
        assertFalse(history.isDirty());
        history.redo();
        assertFalse(repeat.has(id));
    }

    @Test
    public void unchangedAndRefusedWritesPreserveRedoAndSavedState() {
        assertEquals(APPLIED, target.write(NAME, "Beacon").status());
        assertEquals(id, context.identityRegistry().firstByName("Beacon"));
        assertEquals(-1, context.identityRegistry().firstByName("Test"));
        history.undo();
        assertEquals(id, context.identityRegistry().firstByName("Test"));
        assertEquals(-1, context.identityRegistry().firstByName("Beacon"));
        assertEquals("Test", target.describe(NAME).value());
        long revision = history.getMutationRevision();
        assertEquals(UNCHANGED, target.write(NAME, "Test").status());
        assertEquals(UNCHANGED, target.write(VISIBLE, true).status());
        assertEquals(UNCHANGED, target.write(X, 43f).status());
        assertEquals(UNCHANGED, target.write(ROTATION, 360f).status());
        assertEquals(Reason.INVALID_VALUE, target.write(X, Float.NaN).reason());
        assertEquals(Reason.INVALID_VALUE, target.write(Y, Float.NEGATIVE_INFINITY).reason());
        assertEquals(Reason.INVALID_VALUE, target.write(NAME, null).reason());
        assertEquals(Reason.NOT_APPLICABLE, target.write(SCALE, 2f).reason());
        world.getMapper(DimensionsComponent.class).create(id).width = 45;
        assertEquals(Reason.READ_ONLY, target.write(WIDTH, 20f).reason());
        assertEquals(45f, target.describe(WIDTH).value(), 0);
        assertEquals(revision, history.getMutationRevision());
        assertEquals(0, history.getCursor());
        assertFalse(history.isDirty());
        assertTrue(history.canRedo());
        history.redo();
        assertEquals("Beacon", target.describe(NAME).value());
        assertEquals(id, context.identityRegistry().firstByName("Beacon"));
    }

    @Test
    public void hiddenLayerDoesNotReplaceAuthoredVisibility() {
        var layers = context.layerService();
        int layer = layers.getFirstLayerEntity();
        layers.setLayerVisible(layer, false);
        assertFalse(layers.isPublishedContentVisible(id));
        assertTrue(target.describe(VISIBLE).value());
        assertEquals(APPLIED, target.write(VISIBLE, false).status());
        assertFalse(target.describe(VISIBLE).value());
        assertEquals(1, history.getCursor());
        history.undo();
        assertTrue(target.describe(VISIBLE).value());
        assertFalse(layers.isPublishedContentVisible(id));
        assertFalse(history.isDirty());
        history.redo();
        assertFalse(target.describe(VISIBLE).value());
        assertEquals(3, history.getMutationRevision());
        assertFalse(context.entityProperties().target(layer).describe(VISIBLE).applicable());
    }

    @Test
    public void visibilityHistoryFollowsReboundIdentity() {
        assertEquals(APPLIED, target.write(VISIBLE, false).status());
        long historyId = history.historyIds().historyIdOfEntity(id);
        int restored = create();
        var visibility = world.getMapper(VisibilityComponent.class);
        visibility.create(restored).visible = false;
        history.historyIds().unbindEntity(id);
        history.historyIds().bind(restored, historyId);
        history.undo();
        assertTrue(visibility.get(restored).visible);
        assertFalse(visibility.get(id).visible);
        history.redo();
        assertFalse(visibility.get(restored).visible);
    }

    @Test
    public void particlesKeepTheirOwnPositionEvenWithAnAsset() {
        world.getMapper(ParticleEmitterComponent.class).create(id);
        assertEquals(50f, target.describe(X).value(), 0);
        assertEquals(APPLIED, target.write(Y, 15f).status());
        assertEquals(15f, transform.y, 0);
        for (Field field : new Field[]{ROTATION, SCALE_X, SCALE_Y, ORIGIN_X, ORIGIN_Y}) {
            assertEquals(Reason.NOT_APPLICABLE, target.write(field, 3f).reason());
        }
        assertEquals(1, history.getCursor());
    }

    @Test
    public void localMembersAndUniformParentScaleDoNotUseWorldCoordinates() {
        int parent = create();
        world.getMapper(GameObjectComponent.class).create(parent);
        world.getMapper(TransformComponent.class).get(parent).x = 100;
        world.getMapper(GameObjectMemberComponent.class).create(id).parentStableId =
                context.identityRegistry().getStableId(parent);
        world.process();
        var group = context.entityProperties().target(parent);
        assertEquals(Unit.LOCAL_MINUS_ORIGIN, target.describe(X).unit());
        assertEquals(APPLIED, target.write(X, 12f).status());
        assertEquals(19f, transform.x, 0);
        assertEquals(Reason.NOT_APPLICABLE, group.write(SCALE_X, 2f).reason());
        assertEquals(Reason.INVALID_VALUE, group.write(SCALE, 0f).reason());
        assertEquals(Reason.INVALID_VALUE, group.write(SCALE, -1f).reason());
        assertEquals(APPLIED, group.write(SCALE, 2f).status());
        var pose = world.getMapper(TransformComponent.class).get(parent);
        assertEquals(2f, pose.scaleX, 0);
        assertEquals(2f, pose.scaleY, 0);
        history.undo();
        world.getMapper(PhysicsBodyComponent.class).create(id);
        world.process();
        assertEquals(Reason.PHYSICS_LOCKED, group.describe(SCALE).reason());
        assertEquals(Reason.PHYSICS_LOCKED, group.write(SCALE, 2f).reason());
        assertTrue(history.canRedo());
        assertEquals(1f, pose.scaleX, 0);
    }

    @Test
    public void tiledMapAllowsOnlyTranslation() {
        int map = create();
        world.getMapper(TiledMapComponent.class).create(map);
        world.getMapper(GameObjectComponent.class).create(map);
        var tiled = context.entityProperties().target(map);
        assertEquals(Reason.NOT_APPLICABLE, tiled.write(ROTATION, 0f).reason());
        assertEquals(Reason.NOT_APPLICABLE, tiled.write(SCALE, 1f).reason());
        assertEquals(Reason.NOT_APPLICABLE, tiled.write(ORIGIN_X, 10f).reason());
        assertEquals(-1L, history.historyIds().historyIdOfEntity(map));
        assertEquals(APPLIED, tiled.write(X, 7f).status());
        assertEquals(7f, tiled.describe(X).value(), 0);
    }

    @Test
    public void specializedLightsRetainActivationControls() {
        world.getMapper(PointLightComponent.class).create(id);
        assertEquals(Reason.SPECIALIZED_CONTROL, target.write(VISIBLE, false).reason());
        assertEquals(-1L, history.historyIds().historyIdOfEntity(id));
        assertEquals(APPLIED, target.write(NAME, "Point").status());
        int cone = create();
        world.getMapper(ConeLightComponent.class).create(cone);
        world.getMapper(VisibilityComponent.class).create(cone);
        var other = context.entityProperties().target(cone);
        assertEquals(Reason.SPECIALIZED_CONTROL, other.write(VISIBLE, true).reason());
        assertEquals(APPLIED, other.write(NAME, "Cone").status());
        assertEquals(2, history.getCursor());
    }

    @Test
    public void staleTargetsCannotFollowRecycledIdsOrDocumentChanges() {
        world.delete(id);
        world.process();
        assertEquals(Reason.INVALID_TARGET, target.write(NAME, "deleted").reason());
        assertEquals(id, create());
        world.process();
        assertEquals(Reason.INVALID_TARGET, target.write(NAME, "recycled").reason());
        var fresh = context.entityProperties().target(id);
        context.detached();
        assertEquals(Reason.INVALID_TARGET, fresh.write(NAME, "inactive").reason());
        context.attached();
        assertEquals(Reason.INVALID_TARGET, fresh.write(NAME, "old tab").reason());
        fresh = context.entityProperties().target(id);
        context.resetForSceneReplacement(0);
        context.bindSceneIdentity("scene");
        assertEquals(Reason.INVALID_TARGET, fresh.write(NAME, "replaced").reason());
        var live = context.entityProperties().target(id);
        assertEquals("Test", live.describe(NAME).value());
        context.dispose();
        assertEquals(Reason.INVALID_TARGET, live.write(NAME, "disposed").reason());
        assertEquals(0, history.getMutationRevision());
    }

    @Test
    public void equalEntityIdsInDifferentDocumentsStayIndependent() {
        var other = new SceneEditorContext("scene", new StudioEditingModeService());
        try {
            World second = new World();
            other.initializeWorld(second, new TiledAllocatorService(), new SceneMeta());
            other.layerService().addLayerTop("Layer");
            int sameId = second.create();
            assertEquals(id, sameId);
            other.identityRegistry().ensureStableId(sameId);
            other.identityRegistry().setName(sameId, "Other");
            second.process();
            assertFalse(target.matches(second, sameId));
            context.detached();
            other.attached();
            assertEquals(Reason.INVALID_TARGET, target.write(NAME, "stale").reason());
            var live = other.entityProperties().target(sameId);
            assertEquals("Other", live.describe(NAME).value());
            assertEquals(APPLIED, live.write(NAME, "  Another  ").status());
            assertEquals("  Another  ", live.describe(NAME).value());
            assertEquals(sameId, other.identityRegistry().firstByName("Another"));
            assertEquals("Test", context.identityRegistry().getName(id));
            assertFalse(history.canUndo());
            assertEquals(1, other.historyManager().getCursor());
        } finally {
            other.dispose();
        }
    }

    @Test
    public void invalidAndBusyOperationsDoNotAllocateHistoryIds() {
        transform.originX = Float.MAX_VALUE;
        assertEquals(Reason.INVALID_VALUE, target.write(X, Float.MAX_VALUE).reason());
        history.beginGroup("busy");
        assertEquals(Reason.HISTORY_BUSY, target.write(VISIBLE, false).reason());
        history.endGroup();
        assertEquals(-1L, history.historyIds().historyIdOfEntity(id));
        assertFalse(history.canUndo());
        assertEquals(0, history.getMutationRevision());
    }
}
