package games.pixscape.studio.service;

import games.pixscape.runtime.component.QuadDeformComponent;
import games.pixscape.runtime.component.RenderRepeatComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.commands.EditTransformCommand.Snapshot;
import games.pixscape.studio.history.commands.TransformOp;
import games.pixscape.studio.service.AlignServiceTest.Fixture;
import games.pixscape.studio.service.GroupTransform.Mode;
import games.pixscape.studio.service.GroupTransform.Pivot;
import games.pixscape.studio.service.GroupTransform.Point;
import games.pixscape.studio.service.property.SceneBatch;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class GroupTransformTest {
    private static SceneBatch.Result apply(Fixture f, GroupTransform action, int... ids) {
        List<SceneBatch.Reference> refs = new ArrayList<>();
        for (int id : ids) {
            refs.add(new SceneBatch.Existing(f.context.identityRegistry().getStableId(id)));
        }
        return new SceneBatch(f.context).group(f.history.getMutationRevision(),
                new SceneBatch.Transform(refs, action), f.align.placement());
    }

    private static GroupTransform rotate(double angle, Pivot pivot) {
        return GroupTransform.around(Mode.ROTATE, angle, pivot, null);
    }

    private static GroupTransform scale(double factor, Pivot pivot) {
        return GroupTransform.around(Mode.SCALE, factor, pivot, null);
    }

    @Test
    public void sixOraclesAndExactHistoryOverFiftyCycles() throws Exception {
        try (var f = new Fixture()) {
            int a = f.sprite(100, 100, 48, 24);
            int b = f.target(1, 200, 100, 48, 24);
            for (int entity : new int[]{a, b}) {
                f.t.get(entity).originX = 24;
                f.t.get(entity).originY = 12;
            }
            f.select(b, a);
            var actions = List.of(GroupTransform.translate(20, -15), rotate(90, Pivot.BOUNDS_CENTER),
                    rotate(90, Pivot.INDIVIDUAL), scale(1.5, Pivot.BOUNDS_CENTER), scale(1.5, Pivot.INDIVIDUAL),
                    GroupTransform.around(Mode.ROTATE, 90, Pivot.WORLD_POINT, new Point(100, 100)));
            int[][] oracle = {{120, 85, 220, 85}, {150, 150, 150, 50}, {100, 100, 200, 100},
                    {75, 100, 225, 100}, {100, 100, 200, 100}, {100, 100, 100, 0}};
            var first = Snapshot.capture(f.t.get(a));
            var second = Snapshot.capture(f.t.get(b));
            for (int i = 0; i < actions.size(); i++) {
                var plan = apply(f, actions.get(i), a, b).placements().get(0);
                assertEquals(2, plan.independentCount());
                assertEquals(1, f.history.getCursor());
                f.process();
                boolean turned = i == 1 || i == 2 || i == 5;
                int width = turned ? 24 : i == 0 ? 48 : 72;
                int height = turned ? 48 : i == 0 ? 24 : 36;
                for (int k = 0; k < 2; k++) {
                    int id = k == 0 ? a : b;
                    int x = oracle[i][2 * k], y = oracle[i][2 * k + 1];
                    assertEquals(x, f.t.get(id).x, 0);
                    assertEquals(y, f.t.get(id).y, 0);
                    assertEquals(turned ? 1.5 * Math.PI : 0, f.t.get(id).rotationRad, 0.00001);
                    assertArrayEquals(new float[]{x - width / 2f, y - height / 2f, x + width / 2f, y + height / 2f},
                            f.bounds(id), 0.001f);
                }
                var endA = Snapshot.capture(f.t.get(a));
                var endB = Snapshot.capture(f.t.get(b));
                for (int n = 0; n < 50; n++) {
                    f.history.undo();
                    assertTrue(first.sameAs(Snapshot.capture(f.t.get(a))));
                    assertTrue(second.sameAs(Snapshot.capture(f.t.get(b))));
                    f.history.redo();
                    assertTrue(endA.sameAs(Snapshot.capture(f.t.get(a))));
                    assertTrue(endB.sameAs(Snapshot.capture(f.t.get(b))));
                }
                f.history.undo();
                f.process();
                assertEquals(b, f.selection.getFirstSelectedEntityId());
            }
        }
    }

    @Test
    public void nestedOriginUsesTheParentFrameAndSkipsSelectedDescendants() throws Exception {
        try (var f = new Fixture()) {
            int parent = f.root(100, 200);
            f.t.get(parent).originX = 5;
            f.t.get(parent).originY = 7;
            f.t.get(parent).rotationRad = (float) Math.PI / 2;
            f.t.get(parent).scaleX = f.t.get(parent).scaleY = 2;
            int group = f.root(15, 17);
            f.t.get(group).originX = 4;
            f.t.get(group).originY = 3;
            int child = f.sprite(10, 4, 20, 12);
            f.attach(group, parent);
            f.attach(child, group);
            int other = f.sprite(0, 0, 10, 10);
            f.select(child, group, other);
            var before = f.bounds(child);
            var action = GroupTransform.around(Mode.ROTATE, 90, Pivot.WORLD_POINT, new Point(100, 100));
            var plan = apply(f, action, child, group, other).placements().get(0);
            assertEquals(2, plan.independentCount());
            var change = plan.transformation().targets().getFirst();
            // (105,207) + 2 * R90 * ((15,17) + (4,3) - (5,7)).
            assertEquals(79, change.from().x(), 0.0001);
            assertEquals(235, change.from().y(), 0.0001);
            assertEquals(235, change.to().x(), 0.0001);
            assertEquals(121, change.to().y(), 0.0001);
            f.process();
            assertArrayEquals(new float[]{before[1], 200 - before[2], before[3], 200 - before[0]}, f.bounds(child), 0.002f);
            assertEquals(10, f.t.get(child).x, 0);
            assertEquals(4, f.t.get(child).y, 0);
            var rotated = f.bounds(child);
            apply(f, scale(1.5, Pivot.INDIVIDUAL), other, group);
            f.process();
            assertEquals(235 + 1.5 * (rotated[0] - 235), f.bounds(child)[0], 0.002);
            assertEquals(121 + 1.5 * (rotated[3] - 121), f.bounds(child)[3], 0.002);
            f.history.undo();
            f.history.undo();
            f.process();
            assertArrayEquals(before, f.bounds(child), 0);
        }
    }

    @Test
    public void mirroredDeformedMemberScalesAboutWorldPointWithoutChangingItsAxisRatio() throws Exception {
        try (var f = new Fixture()) {
            int root = f.root(50, 60);
            f.t.get(root).rotationRad = 0.63f;
            f.t.get(root).scaleX = f.t.get(root).scaleY = 2;
            int child = f.sprite(10, 30, 20, 12);
            f.attach(child, root);
            var pose = f.t.get(child);
            pose.originX = 7;
            pose.originY = 4;
            pose.scaleX = -2;
            pose.scaleY = 0.5f;
            f.world.getMapper(QuadDeformComponent.class).create(child).trX = 6;
            int other = f.sprite(15, 30, 10, 10);
            f.process();
            var bounds = f.bounds(child);
            apply(f, GroupTransform.around(Mode.SCALE, 2, Pivot.WORLD_POINT, new Point(10, 20)), child, other);
            f.process();
            assertEquals(-4, pose.scaleX, 0);
            assertEquals(1, pose.scaleY, 0);
            for (int i = 0; i < 4; i++) {
                assertEquals(2 * bounds[i] - (i % 2 == 0 ? 10 : 20), f.bounds(child)[i], 0.002);
            }
            f.history.undo();
            f.process();
            assertArrayEquals(bounds, f.bounds(child), 0);
        }
    }

    @Test
    public void repeatAndPositionNotificationsTravelWithOrientationAndScale() throws Exception {
        try (var f = new Fixture()) {
            int a = f.sprite(100, 40, 20, 12);
            int b = f.sprite(180, 90, 20, 12);
            var repeat = f.world.getMapper(RenderRepeatComponent.class);
            repeat.create(a).repeatX = true;
            f.process();
            var events = new ArrayList<TransformOp>();
            EventFlow.Listener<EventFlow.EntityChanged> listener = change -> {
                if (change.entityId() == a) {
                    events.add(change.op());
                }
            };
            EventFlow.i().subscribe(EventFlow.EntityChanged.class, listener);
            try {
                var plan = apply(f, rotate(30, Pivot.BOUNDS_CENTER), a, b).placements().get(0);
                f.process();
                assertTrue(plan.transformation().targets().getFirst().repeatDisabled());
                assertFalse(repeat.has(a));
                assertTrue(events.containsAll(List.of(TransformOp.ROTATE, TransformOp.MOVE)));
                f.history.undo();
                f.process();
                assertTrue(repeat.get(a).repeatX);
                assertFalse(repeat.get(a).repeatY);
                events.clear();
                apply(f, scale(2, Pivot.BOUNDS_CENTER), a, b);
                f.process();
                assertTrue(events.containsAll(List.of(TransformOp.SCALE, TransformOp.MOVE)));
            } finally {
                EventFlow.i().unsubscribe(EventFlow.EntityChanged.class, listener);
            }
        }
    }

    @Test
    public void invalidTargetAndPhysicsLockRejectTheEntireGroup() throws Exception {
        try (var f = new Fixture()) {
            int a = f.sprite(10, 20, 20, 12);
            int root = f.root(100, 100);
            int child = f.sprite(20, 30, 40, 20);
            f.attach(child, root);
            f.world.getMapper(PhysicsBodyComponent.class).create(child);
            f.process();
            var before = Snapshot.capture(f.t.get(a));
            assertEquals("PHYSICS_LOCKED", assertThrows(SceneBatch.Invalid.class,
                    () -> apply(f, scale(2, Pivot.BOUNDS_CENTER), a, root)).getMessage());
            f.world.getMapper(SpatialRepresentationComponent.class).create(a);
            assertThrows(SceneBatch.Invalid.class, () -> apply(f, GroupTransform.translate(5, 6), root, a));
            assertTrue(before.sameAs(Snapshot.capture(f.t.get(a))));
            assertEquals(100, f.t.get(root).x, 0);
            assertFalse(f.history.canUndo());
        }
    }
}
