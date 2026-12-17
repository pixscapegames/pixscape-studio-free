package games.pixscape.studio.history.commands;

import com.artemis.World;
import com.artemis.WorldConfiguration;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.loading.SceneMetaRuntime;
import games.pixscape.runtime.render.lighting.LocalSurfaceDescription;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static games.pixscape.runtime.component.SurfaceLightingComponent.Surface.*;
import static org.junit.Assert.*;

public class EditLightingSurfaceCommandTest {
    private final World world = new World(new WorldConfiguration());
    private final HistoryManager history = new HistoryManager(20);
    private final IdentityRegistry identities = new IdentityRegistry();

    @Before
    public void bind() {
        identities.bind(world, new SceneMetaRuntime());
    }

    @After
    public void dispose() {
        identities.bind(null, null);
        world.dispose();
    }

    private int sprite() {
        int id = world.create();
        identities.ensureStableId(id);
        world.getMapper(EntityMetaComponent.class).create(id).kind = EntityKind.SPRITE;
        world.getMapper(TransformComponent.class).create(id);
        world.getMapper(RenderMaterialComponent.class).create(id);
        world.getMapper(TextureRegionComponent.class).create(id);
        world.getMapper(EntityIndexComponent.class).create(id);
        return id;
    }

    private void attach(int child, int parent) {
        world.getMapper(GameObjectComponent.class).create(parent);
        world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId = identities.getStableId(parent);
    }

    private EditLightingCommand altitude(int entity, float value) {
        return new EditLightingCommand(world, history.historyIds(), entity, EditLightingCommand.Property.ALTITUDE, value);
    }

    @Test
    public void directAltitudeCallsValidateBeforeMutationAndRecheckPendingAncestry() {
        int owner = sprite(), child = sprite();
        var surfaces = world.getMapper(SurfaceLightingComponent.class);
        altitude(child, 0).redo();
        assertThrows(IllegalArgumentException.class, () -> altitude(child, Float.NaN));
        var pending = altitude(child, 150);
        attach(child, owner);
        world.getMapper(SpatialFootprintComponent.class).create(owner);
        assertThrows(IllegalArgumentException.class, pending::redo);
        assertThrows(IllegalArgumentException.class, () -> altitude(child, -1));
        assertFalse(surfaces.has(child));
        assertFalse(history.isDirty());
    }

    private void ground(int entity) {
        history.execute(new EditLightingSurfaceCommand(world, history.historyIds(), entity, GROUND));
    }

    @Test
    public void redoResolvesHistoryIdentityAndRechecksPendingOwnerZeroBeforePublishing() {
        int owner = sprite();
        assertEquals(0, owner);
        int middle = sprite();
        int old = sprite();
        world.process();
        var surfaces = world.getMapper(SurfaceLightingComponent.class);
        ground(old);
        long logical = history.historyIds().historyIdOfEntity(old);
        history.undo();
        assertFalse(surfaces.has(old));
        history.historyIds().unbindEntity(old);
        world.delete(old);
        world.process();
        int reused = sprite();
        assertEquals(old, reused);
        int restored = sprite();
        history.historyIds().bind(restored, logical);
        world.getMapper(SpatialFootprintComponent.class).create(owner);
        attach(middle, owner);
        attach(restored, middle);
        assertEquals(0, SpatialActorAdmission.authoredOwner(world, restored));
        long revision = history.getMutationRevision();
        history.redo();
        assertTrue(history.canRedo());
        assertEquals(revision, history.getMutationRevision());
        assertFalse(surfaces.has(reused));
        assertFalse(surfaces.has(restored));
        world.getMapper(SpatialFootprintComponent.class).remove(owner);
        history.redo();
        assertFalse(surfaces.has(reused));
        assertEquals(GROUND, surfaces.get(restored).surface);
        assertEquals(logical, history.historyIds().historyIdOfEntity(restored));
    }

    @Test
    public void rejectsDirectOwnerAndIncompatibleDomainsIncludingCustomDescriptions() {
        var surfaces = world.getMapper(SurfaceLightingComponent.class);
        for (int i = 0; i < 6; i++) {
            int id = sprite();
            switch (i) {
                case 0 -> world.getMapper(SpatialFootprintComponent.class).create(id);
                case 1 -> world.getMapper(ParticleEmitterComponent.class).create(id);
                case 2 -> world.getMapper(PointLightComponent.class).create(id);
                case 3 -> world.getMapper(TiledMapLayerComponent.class).create(id);
                case 4 -> world.getMapper(EntityMetaComponent.class).get(id).kind = EntityKind.POLYGON;
                case 5 -> world.getMapper(TextureRegionComponent.class).remove(id);
            }
            assertThrows(IllegalArgumentException.class, () -> altitude(id, 150));
            ground(id);
            assertFalse("domain " + i, surfaces.has(id));
            assertFalse(history.canUndo());
        }
        int id = sprite();
        var custom = surfaces.create(id);
        custom.description = new LocalSurfaceDescription();
        custom.description.xyz = new float[]{7, 8, 9};
        assertThrows(IllegalArgumentException.class, () -> altitude(id, 150));
        var original = custom.description;
        ground(id);
        assertSame(original, custom.description);
        assertEquals(SPRITE, custom.surface);
        assertFalse(history.canUndo());
        history.execute(new EditLightingCommand(world, history.historyIds(), id, EditLightingCommand.Property.RECEIVE, 0));
        history.undo();
        assertArrayEquals(new float[]{7, 8, 9}, custom.description.xyz, 0);
    }

    @Test
    public void attachAndFootprintRefusalsPrecedePromotionAndRepresentationInitialization() {
        int owner = sprite(), group = sprite(), nested = sprite(), child = sprite();
        attach(child, nested);
        attach(nested, group);
        world.getMapper(SpatialFootprintComponent.class).create(owner);
        world.getMapper(TransformComponent.class).get(group).x = 57;
        world.process();
        identities.rebuild();
        ground(child);
        int cursor = history.getCursor();
        var error = assertThrows(IllegalArgumentException.class, () -> new AddEntityToGameObjectCommand(
                world, history.historyIds(), identities, group, owner, 0));
        assertTrue(error.getMessage(), error.getMessage().contains("Ground"));
        history.execute(new ToggleSpatialActorCommand(world, history.historyIds(), group,
                true, true, new SpatialFootprintComponent(), EditorDocumentType.GAME_OBJECT));
        assertEquals(cursor, history.getCursor());
        assertFalse(world.getMapper(GameObjectComponent.class).has(owner));
        assertFalse(world.getMapper(SpatialFootprintComponent.class).has(group));
        assertFalse(world.getMapper(GameObjectMemberComponent.class).has(group));
        assertEquals(57, world.getMapper(TransformComponent.class).get(group).x, 0);
        assertEquals(nested, identities.findByStableId(world.getMapper(GameObjectMemberComponent.class)
                .get(child).parentStableId));
        assertFalse(world.getMapper(SpatialRepresentationComponent.class).has(child));
        assertEquals(GROUND, world.getMapper(SurfaceLightingComponent.class).get(child).surface);
    }

    @Test
    public void rejectsNonFiniteGroundCandidateAndIgnoresUnchangedValues() {
        int id = sprite();
        var c = world.getMapper(SurfaceLightingComponent.class).create(id);
        c.shadowCaster = true;
        c.altitude = Float.NaN;
        ground(id);
        assertEquals(SPRITE, c.surface);
        assertTrue(c.shadowCaster);
        c.altitude = 2;
        history.execute(new EditLightingSurfaceCommand(world, history.historyIds(), id, SPRITE));
        assertTrue(c.shadowCaster);
        assertFalse(history.canUndo());
        ground(id);
        ground(id);
        history.execute(new EditLightingCommand(world, history.historyIds(), id, EditLightingCommand.Property.ALTITUDE, 2));
        assertEquals(1, history.getCursor());
        assertFalse(c.shadowCaster);
        assertThrows(IllegalArgumentException.class, () -> new EditLightingCommand(world, history.historyIds(),
                id, EditLightingCommand.Property.ALTITUDE, Float.POSITIVE_INFINITY));
        assertEquals(2, c.altitude, 0);
    }
}
