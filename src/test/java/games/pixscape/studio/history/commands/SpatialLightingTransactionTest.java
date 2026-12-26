package games.pixscape.studio.history.commands;

import com.artemis.World;
import com.artemis.WorldConfiguration;
import games.pixscape.runtime.component.*;
import java.util.List;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.loading.SceneMetaRuntime;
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

public class SpatialLightingTransactionTest {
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

    private SurfaceLightingComponent ground(int id) {
        var light = world.getMapper(SurfaceLightingComponent.class).create(id);
        light.surface = GROUND;
        light.receiveLight = false;
        light.alphaThreshold = .2f;
        light.altitude = -7.5f;
        light.anchorU = .3f;
        light.anchorV = .4f;
        light.directionX = -.5f;
        light.directionY = .7f;
        world.getMapper(PixscapeIdentityComponent.class).get(id).name = "Grass";
        return light;
    }

    private SpatialLightingTransaction enable(int id) {
        return SpatialLightingTransaction.enable(world, history, id,
                new SpatialFootprintComponent(), EditorDocumentType.GAME_OBJECT);
    }

    private void check(int id, SurfaceLightingComponent.Surface mode) {
        var light = world.getMapper(SurfaceLightingComponent.class).get(id);
        assertEquals(mode, light.surface);
        assertFalse(light.receiveLight);
        assertFalse(light.shadowCaster);
        assertEquals(.2f, light.alphaThreshold, 0);
        assertEquals(.3f, light.anchorU, 0);
        assertEquals(.4f, light.anchorV, 0);
        assertEquals(-.5f, light.directionX, 0);
        assertEquals(.7f, light.directionY, 0);
        assertEquals(-7.5f, light.altitude, 0);
    }

    @Test
    public void pendingNestedHiddenAnimationAndIndependentOwnerRoundTripThroughOneEntry() {
        int root = sprite(), middle = sprite(), child = sprite(), other = sprite();
        assertEquals(0, root);
        world.process();
        attach(child, middle);
        attach(middle, root);
        attach(other, root);
        world.getMapper(VisibilityComponent.class).create(child).visible = false;
        world.getMapper(EntityMetaComponent.class).get(child).kind = EntityKind.ANIMATION;
        world.getMapper(AnimationComponent.class).create(child).currentClip = "walk";
        world.getMapper(AssetRefComponent.class).create(child).assetId = 12;
        var feet = world.getMapper(SpatialFootprintComponent.class);
        feet.create(other).altitude = 12;
        var representations = world.getMapper(SpatialRepresentationComponent.class);
        var dormant = new games.pixscape.runtime.spatial.ActorSpatialRectangles();
        dormant.staticRectangle = new games.pixscape.runtime.spatial.ActorSpatialRectangleData();
        dormant.staticRectangle.pivotY = 4;
        representations.create(child).rectangles = dormant;
        ground(root);
        ground(child);
        history.markSaved();
        var plan = enable(root);
        assertEquals(2, plan.visuals().size());
        assertNotEquals(plan.visuals().getFirst(), plan.visuals().getLast());
        check(root, GROUND);
        assertFalse(feet.has(root));
        assertNull(dormant.get(12, "walk"));
        assertFalse(history.canUndo());
        history.execute(plan);
        assertEquals(1, history.getCursor());
        check(root, SPRITE);
        check(child, SPRITE);
        assertEquals(0, SpatialActorAdmission.authoredOwner(world, child));
        assertEquals(other, SpatialActorAdmission.authoredOwner(world, other));
        assertNotNull(representations.get(child).rectangles.get(12, "walk"));
        assertFalse(representations.has(other));
        assertFalse(world.getMapper(SurfaceLightingComponent.class).has(middle));
        history.undo();
        assertFalse(history.isDirty());
        check(child, GROUND);
        check(root, GROUND);
        assertFalse(feet.has(root));
        assertEquals(12, feet.get(other).altitude, 0);
        assertFalse(representations.has(middle));
        assertNull(representations.get(child).rectangles.get(12, "walk"));
        assertEquals(4, representations.get(child).rectangles.staticRectangle.pivotY, 0);
        history.redo();
        assertEquals(1, history.getCursor());
        check(child, SPRITE);
        history.markSaved();
        history.undo();
        assertTrue(history.isDirty());
        history.execute(new EditLightingSurfaceCommand(world, history.historyIds(), child, SPRITE));
        assertFalse(history.canRedo());
        assertTrue(history.isDirty());
    }

    @Test
    public void lateDescendantChangedLightingAndRecycledIdentityInvalidateApproval() {
        int root = sprite(), child = sprite();
        attach(child, root);
        ground(child);
        world.process();
        var stale = enable(root);
        int extra = sprite();
        attach(extra, root);
        var settings = ground(extra);
        history.execute(stale);
        assertFalse(history.canUndo());
        check(child, GROUND);
        check(extra, GROUND);
        var changed = enable(root);
        settings.altitude = 89;
        history.execute(changed);
        assertFalse(history.canUndo());
        assertEquals(89, settings.altitude, 0);
        settings.shadowCaster = true;
        assertThrows(IllegalArgumentException.class, () -> enable(root));
        settings.shadowCaster = false;
        var recycled = enable(root);
        IdentityRegistry.unindexEntityImmediately(world, child);
        world.delete(child);
        world.process();
        int replacement = sprite();
        assertEquals(child, replacement);
        ground(replacement);
        attach(replacement, root);
        history.execute(recycled);
        assertFalse(history.canUndo());
        check(replacement, GROUND);
        assertFalse(world.getMapper(SpatialFootprintComponent.class).has(root));
    }

    @Test
    public void invalidCustomGeometryOrIncompleteAnimationRejectsAllBeforeConfirmation() {
        int root = sprite(), child = sprite();
        attach(child, root);
        ground(root);
        var custom = world.getMapper(SurfaceLightingComponent.class).create(child);
        custom.description = new games.pixscape.runtime.render.lighting.LocalSurfaceDescription();
        assertThrows(IllegalArgumentException.class, () -> enable(root));
        custom.description = null;
        world.getMapper(AnimationComponent.class).create(child).currentClip = "walk";
        assertThrows(IllegalArgumentException.class, () -> enable(root));
        assertEquals(SPRITE, custom.surface);
        assertFalse(world.getMapper(SpatialRepresentationComponent.class).has(child));
        check(root, GROUND);
        assertFalse(history.canUndo());
    }

    @Test
    public void staleOwnerAndRejectionPreserveRedoAndSavedPoint() {
        int root = sprite();
        ground(root);
        var feet = world.getMapper(SpatialFootprintComponent.class);
        history.execute(enable(root));
        history.markSaved();
        feet.get(root).altitude = 7;
        history.undo();
        assertFalse(history.isDirty());
        assertEquals(1, history.getCursor());
        check(root, SPRITE);
        feet.get(root).altitude = new SpatialFootprintComponent().altitude;
        history.undo();
        check(root, GROUND);
        var stale = enable(root);
        world.getMapper(TransformComponent.class).get(root).x++;
        history.execute(stale);
        history.redo();
        assertTrue(history.canRedo());
        assertEquals(0, history.getCursor());
        world.getMapper(TransformComponent.class).get(root).x--;
        history.redo();
        assertFalse(history.isDirty());
        check(root, SPRITE);
        history.execute(new ToggleSpatialActorCommand(world, history.historyIds(), root, false, true, null,
                EditorDocumentType.GAME_OBJECT));
        check(root, SPRITE);
        assertFalse(feet.has(root));
    }

    @Test
    public void attachmentPromotesOnlyAfterApprovalAndRestoresPose() {
        int parent = sprite(), child = sprite();
        var groups = world.getMapper(GameObjectComponent.class);
        var transforms = world.getMapper(TransformComponent.class);
        transforms.get(parent).x = 10;
        transforms.get(child).x = 45;
        ground(child);
        world.getMapper(SpatialFootprintComponent.class).create(parent);
        world.process();
        var change = SpatialLightingTransaction.attach(world, history, child, parent, 8, EditorDocumentType.GAME_OBJECT);
        assertFalse(groups.has(parent));
        assertEquals(1, change.visuals().size());
        history.execute(change);
        assertTrue(groups.has(parent));
        check(child, SPRITE);
        assertEquals(35, transforms.get(child).x, .001f);
        history.undo();
        assertFalse(groups.has(parent));
        check(child, GROUND);
        assertEquals(45, transforms.get(child).x, 0);
        history.redo();
        assertTrue(groups.has(parent));
        check(child, SPRITE);
    }

    @Test
    public void failureAtStructuralBoundaryAfterOneAndThreeConversionsRestoresAllSurfaces() {
        int root = sprite();
        ground(root);
        history.markSaved();
        for (int count : new int[]{1, 3}) {
            if (count == 3) {
                for (int i = 0; i < 2; i++) {
                    int child = sprite();
                    attach(child, root);
                    ground(child);
                }
            }
            var plan = new SpatialLightingTransaction(world, history, List.of(identities.getStableId(root)),
                    0, true, () -> {
                        for (int i = 0; i < count; i++) check(i, SPRITE);
                        throw new IllegalStateException("Injected failure");
                    });
            assertEquals(count, plan.visuals().size());
            assertThrows(IllegalStateException.class, () -> history.execute(plan));
            for (int i = 0; i < count; i++) check(i, GROUND);
            assertFalse(history.isDirty());
            assertFalse(history.canUndo());
            assertFalse(world.getMapper(SpatialFootprintComponent.class).has(root));
            assertFalse(world.getMapper(SpatialRepresentationComponent.class).has(root));
        }
    }

    @Test
    public void rejectedOrUnchangedStructuralChildDoesNotPublishConvertedSurfaces() {
        int root = sprite();
        ground(root);
        for (var outcome : List.of(CommandOutcome.REJECTED, CommandOutcome.NO_CHANGE)) {
            class Refused implements Command, OutcomeAwareCommand {
                public String label() { return "Refused"; }
                public void redo() { fail(); }
                public void undo() { fail(); }
                public CommandOutcome executeOutcome() {
                    check(root, SPRITE);
                    return outcome;
                }
                public CommandOutcome redoOutcome() { return outcome; }
                public CommandOutcome undoOutcome() { return outcome; }
            }
            history.execute(new SpatialLightingTransaction(world, history,
                    List.of(identities.getStableId(root)), 0, true, Refused::new));
            check(root, GROUND);
            assertFalse(history.canUndo());
            assertFalse(history.isDirty());
        }
    }

    @Test
    public void structuralPostconditionFailureRunsInverseBeforeRestoringGround() {
        int root = sprite();
        ground(root);
        var transforms = world.getMapper(TransformComponent.class);
        var plan = new SpatialLightingTransaction(world, history, List.of(identities.getStableId(root)),
                0, true, () -> new Command() {
                    final Command toggle = new ToggleSpatialActorCommand(world, history.historyIds(), root, true,
                            true, new SpatialFootprintComponent(), EditorDocumentType.GAME_OBJECT);

                    public String label() { return "Fault injection"; }

                    public void redo() {
                        toggle.redo();
                        transforms.get(root).x = Float.NaN;
                    }

                    public void undo() {
                        transforms.get(root).x = 0;
                        toggle.undo();
                    }
                });
        assertThrows(IllegalArgumentException.class, () -> history.execute(plan));
        assertFalse(world.getMapper(SpatialFootprintComponent.class).has(root));
        assertFalse(world.getMapper(SpatialRepresentationComponent.class).has(root));
        assertEquals(0, transforms.get(root).x, 0);
        check(root, GROUND);
        assertFalse(history.isDirty());
    }
}
