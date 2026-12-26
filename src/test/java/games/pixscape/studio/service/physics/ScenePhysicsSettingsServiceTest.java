package games.pixscape.studio.service.physics;

import com.artemis.World;
import com.badlogic.gdx.utils.GdxNativesLoader;
import games.pixscape.runtime.component.physics.*;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.service.physics.ScenePhysicsSettingsService.Request;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

public class ScenePhysicsSettingsServiceTest {
    private final World world = new World();
    private final SceneMeta meta = new SceneMeta();
    private final HistoryManager history = new HistoryManager(20);
    private final Request enable = new Request(true, -3f, 4f, 64f);
    private ScenePhysicsFixture fixture;
    private ScenePhysicsSettingsService settings;

    @Before
    public void start() {
        GdxNativesLoader.load();
        fixture = new ScenePhysicsFixture(world, meta, history);
        settings = fixture.settings;
    }

    @After
    public void close() {
        fixture.close();
        world.dispose();
    }

    private boolean apply(Request request) {
        return settings.apply(settings.prepare(request));
    }

    @Test
    public void projectionDoesNotBindOrAllocateAndAnEffectiveEditHasOneInverse() {
        var before = settings.current();
        var proposal = settings.prepare(enable);
        assertNull(fixture.box);
        assertEquals(0, history.getMutationRevision());
        assertTrue(settings.apply(proposal));
        assertEquals(1, history.getCursor());
        assertTrue(fixture.matches(proposal.after()));
        var box = fixture.box;
        history.undo();
        assertTrue(box.isDisposed());
        assertEquals(before, settings.current());
        assertFalse(history.isDirty());
        history.redo();
        assertEquals(3, history.getMutationRevision());
        assertTrue(fixture.matches(proposal.after()));
        assertEquals(3, fixture.notifications);
    }

    @Test
    public void strictPreconditionsAndNoOpsPreserveRedo() {
        assertThrows(IllegalArgumentException.class, () -> apply(new Request(false, 0f, 0f, null)));
        assertThrows(IllegalArgumentException.class, () -> new Request(false, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new Request(true, null, 2f, null));
        for (float value : new float[]{0f, -1f, Float.MIN_VALUE, Float.POSITIVE_INFINITY, Float.NaN}) {
            assertThrows(IllegalArgumentException.class, () -> apply(new Request(true, null, null, value)));
        }
        for (float value : new float[]{Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY}) {
            assertThrows(IllegalArgumentException.class, () -> apply(new Request(true, value, 0f, null)));
        }
        assertTrue(apply(enable));
        assertThrows(IllegalArgumentException.class, () -> apply(enable));
        var box = fixture.box;
        assertTrue(apply(new Request(false, 0f, -5f, 100f)));
        history.undo();
        assertFalse(apply(new Request(true, null, null, null)));
        assertFalse(apply(new Request(false, -3f, 4f, 64f)));
        assertTrue(history.canRedo());
        assertSame(box, fixture.box);
        assertEquals(3, history.getMutationRevision());
        assertEquals(3, fixture.notifications);
    }

    @Test
    public void publicationOfNewComponentsDoesNotHaveToWaitForAnEcsTurnToBlockUndo() {
        assertTrue(apply(enable));
        var box = fixture.box;
        int id = world.create();
        world.getMapper(PhysicsBodyComponent.class).create(id);
        history.undo();
        assertSame(box, fixture.box);
        assertEquals(1, history.getCursor());
        assertEquals(1, history.getMutationRevision());
        assertThrows(IllegalStateException.class, () -> apply(new Request(false, 0f, 0f, 50f)));
        assertEquals(-3f, meta.gravityX, 0);
        assertTrue(apply(new Request(false, 0f, 0f, 64f)));
        assertSame(box, fixture.box);
        assertTrue(settings.editInspector(new Request(false, null, null, 50f)));
        assertEquals(50f, box.ppm, 0);
        history.undo();
        history.undo();
        world.delete(id);
        world.process();
        history.undo();
        assertNull(fixture.box);
        assertTrue(history.canRedo());
        world.getMapper(PhysicsShapesComponent.class).create(world.create());
        history.redo();
        assertNull(fixture.box);
        assertTrue(history.canRedo());
    }

    @Test
    public void cacheOrJointResidueAndInactiveBindingsRejectUnchangedRevision() {
        var plan = settings.prepare(enable);
        int id = world.create();
        world.getMapper(PhysicsCompiledFixturesComponent.class).create(id);
        assertThrows(IllegalStateException.class, () -> settings.apply(plan));
        world.getMapper(PhysicsCompiledFixturesComponent.class).remove(id);
        world.getMapper(PhysicsJointComponent.class).create(id);
        assertThrows(IllegalStateException.class, () -> settings.apply(plan));
        world.getMapper(PhysicsJointComponent.class).remove(id);
        settings.setPurgePending(true);
        assertThrows(IllegalStateException.class, () -> settings.apply(plan));
        settings.setPurgePending(false);
        fixture.active = false;
        assertThrows(IllegalStateException.class, () -> settings.apply(plan));
        fixture.active = true;
        meta.gravityY = 2;
        assertThrows(IllegalStateException.class, () -> settings.apply(plan));
        assertEquals(0, history.getCursor());
        assertNull(fixture.box);
    }

    @Test
    public void activationAndDetachmentFaultsLeaveTheSourceStackIntact() {
        var before = settings.current();
        fixture.fault = "init";
        assertThrows(AtomicCommand.Failure.class, () -> apply(enable));
        assertEquals(before, settings.current());
        assertNull(fixture.box);
        assertEquals(0, history.getMutationRevision());
        assertTrue(apply(enable));
        var owned = fixture.box;
        fixture.fault = "detach";
        history.undo();
        assertSame(owned, fixture.box);
        assertTrue(meta.physicsEnabled);
        assertEquals(1, history.getMutationRevision());
        history.undo();
        fixture.fault = "init";
        history.redo();
        assertTrue(history.canRedo());
        assertNull(fixture.box);
        assertEquals(before, settings.current());
        assertEquals(2, history.getMutationRevision());
    }

    @Test
    public void partialNativeUpdatesAreCompensatedInBothDirections() {
        assertTrue(apply(enable));
        var original = settings.current();
        var box = fixture.box;
        for (String point : new String[]{"gravity", "scale"}) {
            var change = new Request(false, 5f, 0f, 80f);
            fixture.fault = point;
            assertThrows(AtomicCommand.Failure.class, () -> apply(change));
            assertTrue(fixture.matches(original));
            assertEquals(original, settings.current());
            assertTrue(apply(change));
            var changed = settings.current();
            fixture.fault = point;
            history.undo();
            assertEquals(changed, settings.current());
            assertTrue(fixture.matches(changed));
            assertEquals(2, history.getCursor());
            history.undo();
            fixture.fault = point;
            history.redo();
            assertEquals(1, history.getCursor());
            assertEquals(original, settings.current());
            assertTrue(fixture.matches(original));
            assertSame(box, fixture.box);
            assertEquals(0, history.getRecoveryFailures());
        }
    }

    @Test
    public void aLateObserverFailurePreservesTheCommittedStateAndItsInverse() {
        fixture.fault = "notify";
        assertTrue(assertThrows(AtomicCommand.Failure.class, () -> apply(enable)).applied());
        assertEquals(1, history.getCursor());
        assertTrue(fixture.matches(settings.current()));
        history.setListener((a, b, c, d, dirty) -> {
            throw new IllegalStateException("late publication");
        });
        assertThrows(IllegalStateException.class, history::undo);
        assertFalse(meta.physicsEnabled);
        assertNull(fixture.box);
        assertEquals(0, history.getCursor());
        assertThrows(IllegalStateException.class, history::redo);
        assertTrue(fixture.matches(settings.current()));
        assertEquals(1, history.getCursor());
    }
}
