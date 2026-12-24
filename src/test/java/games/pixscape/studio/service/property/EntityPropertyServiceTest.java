package games.pixscape.studio.service.property;

import com.artemis.World;
import com.artemis.WorldConfigurationBuilder;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.ShaderFloatParam;
import games.pixscape.runtime.component.ShaderParamsComponent;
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

import java.util.Map;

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
    public void canonicalColorNeverQuantizesTheStoredColorOrReplacesRedo() {
        var light = world.getMapper(PointLightComponent.class).create(id);
        light.r = .1234567f;
        light.g = .6789123f;
        light.b = .8765432f;
        String original = target.describe(COLOR).value();
        assertEquals("#1FADE0", original);
        assertEquals(UNCHANGED, target.write(COLOR, original.toLowerCase(java.util.Locale.ROOT)).status());
        assertEquals(REFUSED, target.write(COLOR, "#FFF").status());
        assertEquals(REFUSED, target.write(COLOR, "#FF8040FF").status());
        assertEquals(0, history.getMutationRevision());
        assertEquals(APPLIED, target.write(COLOR, "#ff8040").status());
        assertEquals("#FF8040", target.describe(COLOR).value());
        assertEquals(128f / 255, light.g, 0);
        assertEquals(1, history.getCursor());
        history.undo();
        assertEquals(.1234567f, light.r, 0);
        assertEquals(.6789123f, light.g, 0);
        assertEquals(.8765432f, light.b, 0);
        assertEquals(UNCHANGED, target.write(COLOR, original).status());
        assertEquals(REFUSED, target.writeGroup(Map.of(COLOR, "#000000", LightProperty.INTENSITY, 4f)).status());
        assertTrue(history.canRedo());
        assertFalse(history.isDirty());
        history.redo();
        assertEquals("#FF8040", target.describe(COLOR).value());
    }

    @Test
    public void zeroRadiusAndAsymmetricGeometryRoundTripWithoutMovingThePoint() {
        var light = world.getMapper(PointLightComponent.class).create(id);
        light.radius = 0;
        var size = world.getMapper(DimensionsComponent.class).create(id);
        size.width = 3;
        size.height = 9;
        assertEquals(0, target.describe(LightProperty.RADIUS).value(), 0);
        assertEquals(REFUSED, target.write(LightProperty.RADIUS, .5f).status());
        assertEquals(REFUSED, target.write(LightProperty.RADIUS, Float.MAX_VALUE).status());
        assertEquals(APPLIED, target.write(LightProperty.RADIUS, 1f).status());
        for (int i = 0; i < 3; i++) {
            assertEquals(2, size.width, 0);
            assertEquals(2, size.height, 0);
            assertEquals(1, transform.originX, 0);
            assertEquals(1, transform.originY, 0);
            assertEquals(50, transform.x, 0);
            assertEquals(90, transform.y, 0);
            history.undo();
            assertEquals(0, light.radius, 0);
            assertEquals(3, size.width, 0);
            assertEquals(9, size.height, 0);
            assertEquals(7, transform.originX, 0);
            assertEquals(19, transform.originY, 0);
            assertEquals(50, transform.x, 0);
            assertEquals(90, transform.y, 0);
            history.redo();
        }
    }

    @Test
    public void coneAzimuthUsesTransformAndLeavesSubMinimumRadiusIntact() {
        var light = world.getMapper(ConeLightComponent.class).create(id);
        var size = world.getMapper(DimensionsComponent.class).create(id);
        size.width = .8f;
        size.height = .6f;
        light.radius = .25f;
        light.rotationDeg = -7;
        transform.rotationRad = .324567f;
        assertEquals(Unit.AZIMUTH_DEGREES, target.describe(ROTATION).unit());
        assertEquals(APPLIED, target.write(ROTATION, 90f).status());
        assertEquals(Math.PI / 2, transform.rotationRad, .000001);
        assertEquals(-7, light.rotationDeg, 0);
        assertEquals(.25f, light.radius, 0);
        assertEquals(7, transform.originX, 0);
        assertEquals(.8f, size.width, 0);
        assertEquals(UNCHANGED, target.write(ROTATION, target.describe(ROTATION).value()).status());
        assertEquals(APPLIED, target.write(LightProperty.RADIUS, 70f).status());
        assertEquals(140, size.width, 0);
        history.undo();
        assertEquals(.25f, light.radius, 0);
        assertEquals(.8f, size.width, 0);
        assertEquals(.6f, size.height, 0);
        assertEquals(19, transform.originY, 0);
        assertEquals(50, transform.x, 0);
        assertEquals(90, transform.y, 0);
        history.undo();
        assertEquals(.324567f, transform.rotationRad, 0);
        assertFalse(history.isDirty());
    }

    @Test
    public void lightPositionIsAnAtomicPivotEvenWithAnAssetReference() {
        world.getMapper(PointLightComponent.class).create(id);
        assertEquals(Unit.WORLD_PIVOT, target.describe(X).unit());
        assertEquals(50, target.describe(X).value(), 0);
        assertEquals(REFUSED, target.writeGroup(Map.of(X, 51f, Y, Float.NaN)).status());
        assertEquals(50, transform.x, 0);
        assertEquals(APPLIED, target.writeGroup(Map.of(Y, -3f, X, 22f)).status());
        assertEquals(1, history.getCursor());
        assertEquals(22, transform.x, 0);
        assertEquals(-3, transform.y, 0);
        history.undo();
        assertEquals(50, transform.x, 0);
        assertEquals(90, transform.y, 0);
    }

    @Test
    public void repeatedUndoRestoresUniformOrderAndMissingEntriesExactly() {
        var cone = world.getMapper(ConeLightComponent.class).create(id);
        cone.coneAngleDeg = 80;
        cone.softness = .4f;
        cone.falloff = 2;
        var params = world.getMapper(ShaderParamsComponent.class).create(id);
        params.floats = ShaderParamsComponent.newShaderFloatArray();
        var left = new ShaderFloatParam("foreign", 8);
        var right = new ShaderFloatParam("custom", 9);
        params.floats.add(left);
        params.floats.add(new ShaderFloatParam("u_coneCos", .777f));
        params.floats.add(right);
        assertEquals(APPLIED, target.write(LightProperty.OPENING, 120f).status());
        assertEquals(APPLIED, target.write(LightProperty.SOFTNESS, 1f).status());
        assertEquals(APPLIED, target.write(LightProperty.FALLOFF, .5f).status());
        for (int i = 0; i < 3; i++) {
            assertEquals(5, params.floats.size);
            assertEquals(.5f, params.floats.get(1).value, .0003f);
            assertEquals("u_softness", params.floats.get(3).name);
            assertEquals(1f, params.floats.get(3).value, 0);
            assertEquals("u_falloff", params.floats.get(4).name);
            assertEquals(.5f, params.floats.get(4).value, 0);
            history.undo();
            history.undo();
            history.undo();
            assertEquals(3, params.floats.size);
            assertSame(left, params.floats.first());
            assertSame(right, params.floats.peek());
            assertEquals(.777f, params.floats.get(1).value, 0);
            assertEquals(80f, cone.coneAngleDeg, 0);
            assertEquals(.4f, cone.softness, 0);
            assertEquals(2f, cone.falloff, 0);
            history.redo();
            history.redo();
            history.redo();
        }
    }

    @Test
    public void pointFalloffNeedsNoShaderAndRestoresANullArray() {
        var point = world.getMapper(PointLightComponent.class).create(id);
        point.falloff = 2;
        var shaders = world.getMapper(ShaderParamsComponent.class);
        assertEquals(APPLIED, target.write(LightProperty.FALLOFF, 3f).status());
        assertFalse(shaders.has(id));
        history.undo();
        var params = shaders.create(id);
        params.floats = null;
        assertEquals(APPLIED, target.write(LightProperty.FALLOFF, 4f).status());
        assertEquals(4f, params.floats.first().value, 0);
        history.undo();
        assertNull(params.floats);
        params.floats = ShaderParamsComponent.newShaderFloatArray();
    }

    @Test
    public void sourceBoundariesAndDiscreteShadowChoicesAreEnforcedBeforeHistory() {
        world.getMapper(ConeLightComponent.class).create(id);
        for (var field : LightProperty.values()) {
            assertEquals(REFUSED, target.write(field, Float.NaN).status());
            assertEquals(REFUSED, target.write(field, Float.POSITIVE_INFINITY).status());
        }
        var invalid = Map.of(LightProperty.INTENSITY, -1f, LightProperty.FALLOFF, 0f, LightProperty.RADIUS, 0f,
                LightProperty.QUALITY, 1.5f, LightProperty.RESOLUTION, 128f, LightProperty.OPENING, 180f,
                LightProperty.INCLINATION, -91f, LightProperty.SOFTNESS, 1.1f);
        invalid.forEach((key, value) -> assertEquals(Reason.INVALID_VALUE, target.write(key, value).reason()));
        assertEquals(0, history.getMutationRevision());
        var valid = Map.of(LightProperty.INTENSITY, new float[]{0, 3}, LightProperty.HEIGHT, new float[]{-3, 0},
                LightProperty.QUALITY, new float[]{0, 1, 2}, LightProperty.RESOLUTION, new float[]{256, 512, 1024},
                LightProperty.OPENING, new float[]{1, 179}, LightProperty.INCLINATION, new float[]{-90, 90},
                LightProperty.SOFTNESS, new float[]{0, 1});
        valid.forEach((key, values) -> {
            for (float value : values) {
                var old = target.describe(key).value();
                var result = target.write(key, value);
                assertEquals(old == value ? UNCHANGED : APPLIED, result.status());
                assertEquals(value, target.describe(key).value(), 0);
                if (old != value) {
                    history.undo();
                    assertEquals(old, target.describe(key).value(), 0);
                }
            }
        });
        assertFalse(history.isDirty());
    }

    @Test
    public void forwardRefusalDoesNotQueueConfirmationButInspectorCanSwitchAndUndo() {
        var main = world.getMapper(PointLightComponent.class).create(id);
        main.enabled = true;
        int other = create();
        var second = world.getMapper(ConeLightComponent.class).create(other);
        second.enabled = false;
        var visible = world.getMapper(VisibilityComponent.class).create(other);
        visible.visible = true;
        world.process();
        var scene = context.sceneMeta();
        scene.lightingEnabled = scene.forwardLighting = true;
        var prompts = new java.util.ArrayList<Runnable>();
        history.configureSceneLighting(world, scene, prompts::add);
        var otherTarget = context.entityProperties().target(other);
        assertEquals(Reason.FORWARD_LIGHT_LIMIT, otherTarget.write(ENABLED, true).reason());
        assertFalse(second.enabled);
        second.enabled = true;
        visible.visible = false;
        assertEquals(Reason.FORWARD_LIGHT_LIMIT, otherTarget.write(VISIBLE, true).reason());
        assertTrue(prompts.isEmpty());
        assertEquals(0, history.getMutationRevision());
        assertTrue(scene.forwardLighting);
        assertFalse(visible.visible);
        otherTarget.requestActivation(VISIBLE, true);
        assertEquals(1, prompts.size());
        assertFalse(visible.visible);
        prompts.getFirst().run();
        assertTrue(visible.visible);
        assertFalse(scene.forwardLighting);
        assertEquals(1, history.getCursor());
        history.undo();
        assertFalse(visible.visible);
        assertTrue(scene.forwardLighting);
        assertFalse(history.isDirty());
    }

    @Test
    public void discoveryIsTypedAndDoesNotMaterializeMissingState() {
        var selection = context.selectionService();
        int other = create();
        var missing = context.entityProperties().target(other);
        assertEquals(23, KEYS.stream().map(Key::id).distinct().count());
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
        assertEquals(APPLIED, target.write(VISIBLE, false).status());
        assertTrue(history.undoHead() instanceof games.pixscape.studio.history.commands.ChangeLightActivationCommand);
        history.undo();
        assertTrue(target.describe(VISIBLE).value());
        assertEquals(APPLIED, target.write(NAME, "Point").status());
        int cone = create();
        world.getMapper(ConeLightComponent.class).create(cone);
        world.getMapper(VisibilityComponent.class).create(cone);
        var other = context.entityProperties().target(cone);
        assertEquals(UNCHANGED, other.write(VISIBLE, true).status());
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
