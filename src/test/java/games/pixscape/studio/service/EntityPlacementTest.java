package games.pixscape.studio.service;

import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.QuadDeformComponent;
import games.pixscape.runtime.component.VisibilityComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.studio.service.AlignService.Operation;
import games.pixscape.studio.service.AlignServiceTest.Fixture;
import games.pixscape.studio.service.property.SceneBatch;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class EntityPlacementTest {
    private static SceneBatch.Result execute(Fixture f, Operation mode, int reference, int... targets) {
        var refs = new ArrayList<SceneBatch.Reference>();
        for (int entity : targets) {
            refs.add(new SceneBatch.Existing(f.context.identityRegistry().getStableId(entity)));
        }
        var operation = new SceneBatch.Align(refs, reference < 0 ? null : refs.get(reference), mode, null);
        return new SceneBatch(f.context).align(f.history.getMutationRevision(), operation, f.align.placement());
    }

    @Test
    public void explicitMemberUsesTheInverseParentAndCurrentStateBetweenCommands() throws Exception {
        try (var f = new Fixture()) {
            int root = f.root(125, 45);
            var parent = f.t.get(root);
            parent.scaleX = parent.scaleY = 2;
            parent.rotationRad = 0.72f;
            parent.originX = 12;
            parent.originY = 3;
            int child = f.sprite(15, -12, 38, 21);
            f.attach(child, root);
            var pose = f.t.get(child);
            pose.originX = 6;
            pose.originY = 13;
            pose.rotationRad = -0.3f;
            f.world.getMapper(QuadDeformComponent.class).create(child).trX = 17;
            int animation = f.target(1, 200, 125, 30, 70);
            int witness = f.sprite(40, 70, 10, 10);
            f.select(witness);
            var bounds = f.bounds(child);
            var anchor = f.bounds(animation);
            var first = execute(f, Operation.RIGHT, 1, child, animation).placements().get(0);
            assertEquals(1, first.referenceIndex());
            assertEquals(1, first.moves().size());
            assertEquals(anchor[2] - bounds[2], first.moves().getFirst().dx(), 0.02);
            assertEquals(0, first.moves().getFirst().dy(), 0);
            assertNotEquals(15, pose.x, 0.01);
            assertNotEquals(-12, pose.y, 0.01);
            assertTrue(execute(f, Operation.RIGHT, 1, child, animation).targets().isEmpty());
            assertEquals(1, f.history.getCursor());
            f.process();
            assertEquals(anchor[2], f.bounds(child)[2], 0.02);
            assertEquals(bounds[1], f.bounds(child)[1], 0.02);
            assertEquals(witness, f.selection.getFirstSelectedEntityId());
            f.history.undo();
            f.process();
            assertArrayEquals(bounds, f.bounds(child), 0.02f);
            f.history.redo();
            f.process();
            assertEquals(anchor[2], f.bounds(child)[2], 0.02);
        }
    }

    @Test
    public void contentUnionNormalizesTheReferenceAndOmitsHiddenChildren() throws Exception {
        try (var f = new Fixture()) {
            int root = f.root(170, 61);
            int child = f.sprite(5, 15, 20, 40);
            int hidden = f.sprite(9, -900, 12, 12);
            f.attach(child, root);
            f.attach(hidden, root);
            f.world.getMapper(VisibilityComponent.class).get(hidden).visible = false;
            f.world.getMapper(QuadDeformComponent.class).create(child).blY = -8;
            int image = f.sprite(-30, 10, 32, 24);
            int animation = f.target(1, 40, 85, 10, 30);
            f.process();
            float bottom = f.bounds(child)[1];
            var plan = execute(f, Operation.BOTTOM, 1, image, child, animation, root).placements().get(0);
            assertEquals(3, plan.independentCount());
            assertEquals(3, plan.referenceIndex());
            assertEquals(2, plan.moves().size());
            assertEquals(1, f.history.getMutationRevision());
            f.process();
            assertEquals(bottom, f.bounds(animation)[1], 0.01);
            assertEquals(bottom, f.bounds(image)[1], 0.01);
            assertEquals(61, f.t.get(root).y, 0);
            assertEquals(15, f.t.get(child).y, 0);
            assertEquals("INSUFFICIENT_TARGETS", assertThrows(SceneBatch.Invalid.class,
                    () -> execute(f, Operation.LEFT, 0, child, root)).getMessage());
            f.world.getMapper(VisibilityComponent.class).get(child).visible = false;
            assertEquals("NO_PLACEMENT_BOUNDS", assertThrows(SceneBatch.Invalid.class,
                    () -> execute(f, Operation.TOP, 0, image, root)).getMessage());
            assertEquals(1, f.history.getCursor());
        }
    }

    @Test
    public void collisionsWithLocksPhysicsAndExpansionBudgetFailBeforeMovement() throws Exception {
        try (var f = new Fixture()) {
            int image = f.sprite(3, 10, 20, 35);
            int root = f.root(80, 60);
            int child = f.sprite(40, 50, 20, 30);
            f.attach(child, root);
            f.process();
            var service = f.align.placement();
            assertEquals("PLACEMENT_LIMIT", assertThrows(EntityPlacementService.Invalid.class,
                    () -> service.current(IntArray.with(image, root), 0, Operation.TOP, 2)).getMessage());
            int layer = f.context.layerService().getLayerEntity(0);
            f.context.layerService().setLayerLocked(layer, true);
            assertEquals("LAYER_LOCKED", assertThrows(SceneBatch.Invalid.class,
                    () -> execute(f, Operation.TOP, 0, child, image)).getMessage());
            f.context.layerService().setLayerLocked(layer, false);
            f.t.get(root).scaleX = f.t.get(root).scaleY = 2;
            f.world.getMapper(PhysicsBodyComponent.class).create(child);
            assertEquals("PHYSICS_LOCKED", assertThrows(SceneBatch.Invalid.class,
                    () -> execute(f, Operation.TOP, 0, image, child)).getMessage());
            assertEquals(50, f.t.get(child).y, 0);
            assertFalse(f.history.canUndo());
        }
    }

    @Test
    public void standalonePackingPreservesEntityOrderOnTiesAndReplaysExactPoses() throws Exception {
        try (var f = new Fixture()) {
            int first = f.sprite(5, 30, 20, 10);
            int second = f.sprite(5, 60, 42, 30);
            int third = f.sprite(100, 10, 10, 12);
            f.process();
            var plan = execute(f, Operation.PACK_HORIZONTAL, -1, third, second, first).placements().get(0);
            assertEquals(-1, plan.referenceIndex());
            assertEquals(List.of(1, 0), plan.moves().stream().map(EntityPlacementService.Move::index).toList());
            for (int i = 0; i < 3; i++) {
                f.process();
                assertEquals(f.bounds(first)[2], f.bounds(second)[0], 0.001);
                assertEquals(f.bounds(second)[2], f.bounds(third)[0], 0.001);
                f.history.undo();
                assertEquals(5, f.t.get(second).x, 0);
                assertEquals(100, f.t.get(third).x, 0);
                f.history.redo();
            }
        }
    }
}
