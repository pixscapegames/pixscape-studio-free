package games.pixscape.studio.ui.property.entityproperties;

import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.component.physics.*;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.ui.property.entityproperties.EntityActionsInspectorTest.Harness;
import org.junit.Test;

import static org.junit.Assert.*;

public class PhysicsBodyLifecycleTest {
    @org.junit.BeforeClass
    public static void loadSkin() {
        EntityActionsInspectorTest.loadSkin();
    }

    @org.junit.AfterClass
    public static void unloadSkin() {
        EntityActionsInspectorTest.unloadSkin();
    }

    @Test
    public void previewReservesNothingAndUndoRemovesOnlyAnUnusedNewTransform() throws Exception {
        try (var h = new Harness()) {
            h.enableBodyEditing();
            int id = h.sprite();
            var transforms = h.world.getMapper(TransformComponent.class);
            transforms.remove(id);
            h.select(id);
            var bodies = h.document.bodies();
            int next = h.meta.nextPhysicsShapeId;
            for (int i = 0; i < 100; i++) {
                var preview = bodies.prepareAdd(id, PhysicsBodyComponent.DYNAMIC);
                assertTrue(preview.createsTransform());
                assertEquals(.5f, preview.sources().getFirst().copy().geometry.halfWidth, 0);
                assertEquals(next, h.meta.nextPhysicsShapeId);
                assertTrue(h.history.historyIds().historyIdOfEntity(id) <= 0);
                assertFalse(transforms.has(id));
            }
            bodies.apply(bodies.prepareAdd(id, PhysicsBodyComponent.KINEMATIC));
            assertTrue(transforms.has(id));
            assertThrows(IllegalStateException.class, () -> bodies.prepareAdd(id, 0));
            transforms.get(id).x = 5;
            h.history.undo();
            assertEquals(1, h.history.getCursor());
            transforms.get(id).x = 0;
            var footprints = h.world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class);
            footprints.create(id);
            h.history.undo();
            assertTrue(transforms.has(id));
            assertEquals(1, h.history.getCursor());
            footprints.remove(id);
            h.history.undo();
            assertFalse(transforms.has(id));
            assertEquals(0, h.history.getCursor());
            h.history.redo();
            assertEquals(next + 1, h.meta.nextPhysicsShapeId);
            assertEquals(next, h.world.getMapper(PhysicsShapesComponent.class).get(id).shapes.first().physicsShapeId);
        }
    }

    @Test
    public void refuseOrphansScaledParentsMissingMemberTransformAndLockedLayer() throws Exception {
        try (var h = new Harness()) {
            h.enableBodyEditing();
            int root = h.sprite();
            int member = h.sprite();
            var w = h.world;
            w.getMapper(GameObjectComponent.class).create(root);
            w.getMapper(GameObjectMemberComponent.class).create(member).parentStableId = h.identities.getStableId(root);
            h.select(member);
            var bodies = h.document.bodies();
            var scale = w.getMapper(TransformComponent.class).get(root);
            scale.scaleY = 2;
            assertThrows(IllegalStateException.class, () -> bodies.prepareAdd(member, 2));
            scale.scaleY = 1;
            var plan = bodies.prepareAdd(member, 2);
            h.document.layerService().setLayerLocked(h.layer, true);
            assertThrows(IllegalStateException.class, () -> bodies.apply(plan));
            h.document.layerService().setLayerLocked(h.layer, false);
            w.getMapper(PhysicsShapesComponent.class).create(member);
            assertThrows(IllegalStateException.class, () -> bodies.apply(plan));
            w.getMapper(PhysicsShapesComponent.class).remove(member);
            w.getMapper(TransformComponent.class).remove(member);
            assertThrows(IllegalStateException.class, () -> bodies.apply(plan));
            assertEquals(0, h.history.getMutationRevision());
        }
    }

    @Test
    public void staleShapesLinkedShapesAndNewJointPreventUnsafeRemoval() throws Exception {
        try (var h = new Harness()) {
            h.enableBodyEditing();
            int peer = h.sprite();
            int id = h.sprite();
            h.select(id);
            var bodies = h.document.bodies();
            bodies.apply(bodies.prepareAdd(peer, 0));
            bodies.apply(bodies.prepareAdd(id, 2));
            var w = h.world;
            var plan = bodies.prepareRemove(id);
            var list = w.getMapper(PhysicsShapesComponent.class).get(id).shapes;
            list.set(0, list.first().copy());
            assertThrows(IllegalStateException.class, () -> bodies.apply(plan));
            list.first().spatialBlockId = 8;
            assertThrows(IllegalStateException.class, () -> bodies.prepareRemove(id));
            list.first().spatialBlockId = 0;
            var j = w.getMapper(PhysicsJointComponent.class).create(w.create());
            j.aEid = peer;
            j.bEid = id;
            h.history.undo();
            assertTrue(((AtomicCommand) h.history.undoHead()).failure().refused);
            assertEquals(2, h.history.getCursor());
            assertTrue(w.getMapper(PhysicsBodyComponent.class).has(id));
        }
    }
}
