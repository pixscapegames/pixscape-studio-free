package games.pixscape.studio.service.property;

import com.artemis.World;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.LayerParallaxComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.VisibilityComponent;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.ChangeLayerOrderCommand;
import games.pixscape.studio.history.commands.DeleteLayerCommand;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.LayerService;
import games.pixscape.studio.service.SelectionService;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.property.LayerPropertyService.Patch;
import games.pixscape.studio.service.property.LayerPropertyService.State;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static games.pixscape.studio.service.property.LayerPropertyService.Result.*;
import static org.junit.Assert.*;

public class LayerPropertyServiceTest {
    private final SceneEditorContext context = new SceneEditorContext("scene", new StudioEditingModeService());
    private final HistoryManager history = context.historyManager();
    private final World world = new World();
    private LayerService layers;
    private LayerPropertyService service;
    private LayerPropertyService.Target vegetation;
    private int middle;

    @Before
    public void open() {
        context.initializeWorld(world, new TiledAllocatorService(), new SceneMeta());
        context.attached();
        layers = context.layerService();
        service = context.layerProperties();
        layers.addLayerTop("Background");
        layers.addLayerTop("Vegetation");
        layers.addLayerTop("Foreground");
        world.process();
        middle = layers.getLayerEntity(1);
        layers.setLayerLocked(layers.getLayerEntity(0), true);
        layers.setLayerVisible(middle, false);
        context.selectionService().setActivelayerId(middle);
        vegetation = service.target(middle);
        context.markSaved();
        EventFlow.i().discardPending();
    }

    @After
    public void close() {
        context.dispose();
        EventFlow.i().discardPending();
    }

    private List<State> states() {
        return List.of(service.read(service.target(layers.getLayerEntity(0))),
                service.read(service.target(layers.getLayerEntity(1))),
                service.read(service.target(layers.getLayerEntity(2))));
    }

    private void position(long revision, int cursor) {
        assertEquals(revision, history.getMutationRevision());
        assertEquals(cursor, history.getCursor());
        assertEquals(cursor != 0, context.isDirty());
    }

    @Test
    public void interruptedLockRestoresSavedStateAndKeepsRedo() {
        assertEquals(APPLIED, service.apply(vegetation, Patch.visibility(true)));
        history.undo();
        var before = states();
        var plan = interruptBinding(Patch.lock(true), false);
        assertEquals(REJECTED, plan.execute());
        assertRepaired(plan);
        assertEquals(before, states());
        world.process();
        assertEquals(before, states());
        position(2, 0);
        history.redo();
        assertTrue(service.read(vegetation).visible());
        history.undo();
        position(4, 0);
    }

    @Test
    public void interruptedVisibilityRestoresAbsentComponent() {
        world.getMapper(VisibilityComponent.class).remove(middle);
        world.process();
        var plan = interruptBinding(Patch.visibility(true), false);
        assertEquals(REJECTED, plan.execute());
        assertRepaired(plan);
        assertFalse(world.getMapper(VisibilityComponent.class).has(middle));
        world.process();
        assertFalse(world.getMapper(VisibilityComponent.class).has(middle));
        position(0, 0);
    }

    @Test
    public void lostGenerationDuringRepairProtectsBothDirections() {
        service.apply(vegetation, Patch.lock(true));
        service.apply(vegetation, Patch.visibility(true));
        history.undo();
        var plan = interruptBinding(Patch.lock(false), true);
        var failure = assertThrows(AtomicCommand.Failure.class, plan::execute);
        assertTrue(failure.recoveryFailed);
        assertFalse(service.read(vegetation).locked());
        assertFalse(history.canUndo());
        assertFalse(history.canRedo());
        history.undo();
        history.redo();
        position(3, 1);
        assertEquals(1, history.getRecoveryFailures());
    }

    private LayerPropertyService.Preparation interruptBinding(Patch patch, boolean replaceScene) {
        // Fail the real generation supplier during postcondition and inverse preflight.
        int[] reads = {-1};
        var subject = new LayerPropertyService(layers, history, () -> true, () -> {
            int read = reads[0] < 0 ? 0 : ++reads[0];
            if (read == 2 || read == 3) {
                throw new IllegalStateException("Generation read " + read);
            }
            return replaceScene && read > 3 ? 2 : 1;
        }, () -> 1);
        var plan = subject.prepare(subject.target(middle), patch);
        reads[0] = 0;
        return plan;
    }

    private void assertRepaired(LayerPropertyService.Preparation plan) {
        var failure = plan.command().failure();
        assertFalse(failure.recoveryFailed);
        assertEquals("Generation read 2", failure.getCause().getMessage());
        assertEquals("Generation read 3", failure.getCause().getSuppressed()[0].getCause().getMessage());
        assertEquals(0, history.getRecoveryFailures());
    }

    @Test
    public void onePatchPreservesFullPrecisionAndExactComponentPresence() {
        State original = service.read(vegetation);
        var patch = new Patch("  D\u00e9cor v\u00e9g\u00e9tal  ", " !? ", true, true, true, .30123456f, .757811f);
        var plan = service.prepare(vegetation, patch);
        assertEquals(READY, plan.result());
        assertEquals(original, service.read(vegetation));
        position(0, 0);
        assertEquals(APPLIED, plan.execute());
        var changed = new State("D\u00e9cor v\u00e9g\u00e9tal", "!?", true, true, true, .30123456f, .757811f);
        assertEquals(changed, service.read(vegetation));
        position(1, 1);
        assertEquals(APPLIED, service.apply(vegetation, new Patch(null, "", false, false, false, null, null)));
        assertFalse(world.getMapper(LayerParallaxComponent.class).has(middle));
        assertEquals("", service.read(vegetation).description());
        history.undo();
        assertEquals(changed, service.read(vegetation));
        history.undo();
        position(4, 0);
        assertEquals(original, service.read(vegetation));
        history.redo();
        assertEquals(changed, service.read(vegetation));
        history.redo();
        position(6, 2);
        assertFalse(world.getMapper(LayerParallaxComponent.class).has(middle));
    }

    @Test
    public void invalidAndUnchangedRequestsLeaveRedoAndIdentitiesAlone() {
        var before = states();
        assertEquals(APPLIED, service.apply(vegetation, Patch.lock(true)));
        history.undo();
        int next = context.sceneMeta().nextEntityStableId;
        for (String invalid : List.of("", "   ", "a/b", "invalid.", "a\tb")) {
            assertEquals(INVALID_NAME, service.apply(vegetation, new Patch(invalid, "x", true, true, true, 0f, 10f)));
        }
        for (float value : new float[]{-.01f, 10.001f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            assertEquals(INVALID_FACTOR, service.apply(vegetation, new Patch("ok", "", true, true, true, 1f, value)));
        }
        assertEquals(PARALLAX_DISABLED, service.apply(vegetation, new Patch(null, null, true, null, null, 1f, null)));
        assertEquals(PARALLAX_DISABLED, service.apply(vegetation, new Patch(null, null, null, false, false, null, 0f)));
        assertEquals(UNCHANGED, service.apply(vegetation, new Patch(" Vegetation ", "", false, false, false, null, null)));
        assertEquals(before, states());
        assertEquals(next, context.sceneMeta().nextEntityStableId);
        assertFalse(world.getMapper(LayerParallaxComponent.class).has(middle));
        assertTrue(history.canRedo());
        position(2, 0);
        assertEquals(APPLIED, service.apply(vegetation, new Patch("Background", "", null, null, true, 0f, 10f)));
        assertEquals(new State("Background", "", false, false, true, 0f, 10f), service.read(vegetation));
        assertFalse(history.canRedo());
        position(3, 1);
    }

    @Test
    public void legacyValuesDoNotBlockIndependentEdits() {
        layers.meta(1).name = "old.map!";
        var parallax = world.getMapper(LayerParallaxComponent.class).create(middle);
        parallax.factorX = 12f;
        parallax.factorY = Float.NaN;
        var before = states();
        assertEquals(APPLIED, service.apply(vegetation, Patch.lock(true)));
        history.undo();
        assertEquals(before, states());
    }

    @Test
    public void onlySceneHostsAreEditableAndTiledFocusIsPreserved() {
        int child = world.create();
        world.getMapper(EntityIndexComponent.class).create(child).layerIndex = 1;
        world.getMapper(TiledLayerComponent.class).create(child);
        var visibility = world.getMapper(VisibilityComponent.class).create(child);
        visibility.visible = false;
        world.process();
        context.selectionService().setTiledMapEditingTarget(child, SelectionService.SelectionSource.TREE);
        int next = context.sceneMeta().nextEntityStableId;
        for (int id : new int[]{-1, child, Integer.MAX_VALUE}) {
            var target = service.target(id);
            assertNull(service.read(target));
            assertEquals(INVALID_TARGET, service.apply(target, Patch.lock(true)));
        }
        assertEquals(-1L, history.historyIds().historyIdOfEntity(child));
        assertEquals(next, context.sceneMeta().nextEntityStableId);
        position(0, 0);
        assertEquals(APPLIED, service.apply(vegetation, Patch.visibility(true)));
        assertFalse(visibility.visible);
        history.undo();
        assertEquals(child, context.selectionService().peekTiledMapEditingTarget());
        assertEquals(middle, context.selectionService().getActivelayerId());
        position(2, 0);
    }

    @Test
    public void staleAndForeignBindingsAreRejectedButHistorySurvivesTabs() {
        var other = new SceneEditorContext("other", new StudioEditingModeService());
        try {
            other.initializeWorld(new World(), new TiledAllocatorService(), new SceneMeta());
            other.attached();
            other.layerService().addLayerTop("One");
            other.layerService().addLayerTop("Two");
            assertEquals(INVALID_TARGET, other.layerProperties().apply(vegetation, Patch.lock(true)));
            assertFalse(other.isDirty());
        } finally {
            other.dispose();
        }
        var plan = service.prepare(vegetation, Patch.lock(true));
        assertEquals(INVALID_TARGET, CompletableFuture.supplyAsync(plan::execute).join());
        assertEquals(APPLIED, service.apply(vegetation, Patch.visibility(true)));
        context.detached();
        context.attached();
        assertEquals(INVALID_TARGET, plan.execute());
        assertEquals(INVALID_TARGET, service.apply(vegetation, Patch.lock(true)));
        history.undo();
        position(2, 0);
        assertFalse(service.read(service.target(middle)).visible());
    }

    @Test
    public void mixedStatesRoundTripWithOneRevisionAndNoDrift() {
        var original = states();
        assertEquals(APPLIED, service.prepareAllVisible(false).execute());
        assertEquals(UNCHANGED, service.prepareAllVisible(false).execute());
        assertEquals(APPLIED, service.prepareAllLocked(true).execute());
        var changed = states();
        assertTrue(changed.stream().allMatch(s -> s.locked() && !s.visible()));
        for (int i = 0; i < 10; i++) {
            history.undo();
            history.undo();
            assertEquals(original, states());
            position(4L * i + 4, 0);
            history.redo();
            history.redo();
            assertEquals(changed, states());
            position(4L * i + 6, 2);
        }
        assertEquals(middle, context.selectionService().getActivelayerId());
    }

    @Test
    public void unboundLayerRejectsWholeRequestWithoutAllocatingHistory() {
        int last = layers.getLayerEntity(2);
        history.historyIds().unbindEntity(last);
        assertEquals(INVALID_TARGET, service.prepareAllLocked(true).execute());
        assertEquals(-1L, history.historyIds().historyIdOfEntity(last));
        assertFalse(layers.meta(1).locked);
        position(0, 0);
    }

    @Test
    public void staleSecondStepCompensatesFirstAndDiscardsItsNotifications() {
        int[] events = {0};
        context.collectActiveUiSubscriptions(() ->
                EventFlow.i().subscribe(EventFlow.LayerLockChanged.class, event -> events[0]++));
        var plan = service.prepareAllLocked(true);
        layers.meta(2).locked = true;
        assertEquals(REJECTED, plan.execute());
        assertFalse(plan.command().failure().recoveryFailed);
        EventFlow.i().flush();
        assertEquals(0, events[0]);
        assertFalse(layers.meta(1).locked);
        assertTrue(layers.meta(2).locked);
        position(0, 0);
    }

    @Test
    public void replayResolvesHistoryIdAfterMoveDeletionAndEcsReuse() {
        var original = states();
        assertEquals(APPLIED, service.apply(vegetation, new Patch("New", "test", true, true, true, .331f, .995f)));
        var changed = states();
        history.execute(new ChangeLayerOrderCommand(layers, middle, 2));
        history.execute(new DeleteLayerCommand(layers, middle, null));
        world.process();
        assertNull(service.read(vegetation));
        int reused = world.create();
        assertEquals(middle, reused);
        history.undo();
        world.process();
        assertNotEquals(middle, layers.getLayerEntity(2));
        assertEquals(changed.get(1), service.read(vegetation));
        history.undo();
        assertEquals(changed, states());
        history.undo();
        assertEquals(original, states());
        position(6, 0);
        history.redo();
        assertEquals(changed, states());
        history.redo();
        assertEquals(changed.get(1), states().get(2));
        history.redo();
        assertEquals(2, layers.count());
        assertEquals("Foreground", layers.getNameByIndex(1));
        assertFalse(world.getMapper(LayerParallaxComponent.class).has(reused));
        position(9, 3);
    }
}
