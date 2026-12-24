package games.pixscape.studio.service;

import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.QuadDeformComponent;
import games.pixscape.studio.service.AlignService.Operation;
import games.pixscape.studio.service.AlignServiceTest.Fixture;
import games.pixscape.studio.service.EntityPlacementService.Invalid;
import org.junit.Test;

import static org.junit.Assert.*;

public class PlacementDistributionTest {
    @Test
    public void translatedOracleOnBothAxesAndSingleUndoRedo() throws Exception {
        for (boolean x : new boolean[]{true, false}) {
            for (float offset : new float[]{0, -180, 400}) {
                try (var f = new Fixture()) {
                    int a = f.sprite(offset, offset, 20, 20);
                    int b = f.sprite(offset + 30, offset + 30, 40, 40);
                    int c = f.sprite(offset + 150, offset + 150, 60, 60);
                    f.select(c, a, b);
                    var center = x ? Operation.DISTRIBUTE_HORIZONTAL : Operation.DISTRIBUTE_VERTICAL;
                    var space = x ? Operation.SPACE_HORIZONTAL : Operation.SPACE_VERTICAL;
                    var pack = x ? Operation.PACK_HORIZONTAL : Operation.PACK_VERTICAL;
                    int[][] bounds = {{75, 150}, {65, 150}, {32, 84}, {20, 60}, {20, 60}};
                    Double[] gaps = {null, null, 12d, 0d, null};
                    for (int i = 0; i < bounds.length; i++) {
                        Operation op = i == 0 ? center : i == 4 ? pack : space;
                        f.align.execute(op, gaps[i]);
                        f.align.execute(op, gaps[i]);
                        assertEquals(1, f.history.getCursor());
                        f.process();
                        for (int j = 0; j < 3; j++) {
                            int entity = j == 0 ? a : j == 1 ? b : c;
                            float low = offset + (j == 0 ? 0 : bounds[i][j - 1]);
                            float size = (j + 1) * 20;
                            float fixed = offset + (j == 0 ? 0 : j == 1 ? 30 : 150);
                            float[] expected = x ? new float[]{low, fixed, low + size, fixed + size}
                                    : new float[]{fixed, low, fixed + size, low + size};
                            assertArrayEquals(expected, f.bounds(entity), 0);
                        }
                        f.history.undo();
                        assertEquals(offset + 30, f.t.get(b).x, 0);
                        assertEquals(offset + 30, f.t.get(b).y, 0);
                        f.history.redo();
                        assertEquals(offset + bounds[i][0], x ? f.t.get(b).x : f.t.get(b).y, 0);
                        f.history.undo();
                    }
                }
            }
        }
    }

    @Test
    public void overlapCanBeResolvedButInsufficientSpaceKeepsEndpointsAndRedo() throws Exception {
        try (var f = new Fixture()) {
            int a = f.sprite(0, 0, 20, 10);
            int b = f.sprite(5, 0, 40, 10);
            int c = f.sprite(150, 0, 60, 10);
            f.select(b, c, a);
            f.align.execute(Operation.SPACE_HORIZONTAL, null);
            assertEquals(65, f.t.get(b).x, 0);
            f.history.undo();
            f.t.get(c).x = 30;
            Invalid error = assertThrows(Invalid.class, () -> f.align.execute(Operation.SPACE_HORIZONTAL, null));
            assertEquals("INSUFFICIENT_SPACE", error.getMessage());
            assertEquals(30, error.missingSpace, 0);
            assertTrue(f.history.canRedo());
            assertEquals(5, f.t.get(b).x, 0);
            assertEquals(30, f.t.get(c).x, 0);
            f.align.execute(Operation.DISTRIBUTE_HORIZONTAL, null);
            assertEquals(15, f.t.get(b).x, 0);
        }
    }

    @Test
    public void independentCountAndUniformCenters() throws Exception {
        try (var f = new Fixture()) {
            int root = f.root(0, 0);
            int member = f.sprite(0, 0, 20, 10);
            f.attach(member, root);
            int b = f.sprite(-10, 0, 40, 10);
            int c = f.sprite(-20, 0, 60, 10);
            f.select(member, b, root);
            assertEquals(2, f.align.independentCountAfterEcsStep());
            assertEquals("INSUFFICIENT_TARGETS", assertThrows(Invalid.class,
                    () -> f.align.execute(Operation.DISTRIBUTE_HORIZONTAL, null)).getMessage());
            assertThrows(Invalid.class, () -> f.align.execute(Operation.SPACE_VERTICAL, null));
            f.select(b, member, c, root);
            f.align.execute(Operation.DISTRIBUTE_HORIZONTAL, null);
            assertFalse(f.history.canUndo());
            f.select(member, root, b);
            f.align.execute(Operation.SPACE_HORIZONTAL, 2.5);
            assertEquals(32.5, f.t.get(root).x, 0);
            assertEquals(0, f.t.get(member).x, 0);
            assertEquals(1, f.history.getCursor());
        }
    }

    @Test
    public void independentMemberWithRotatedScaledParentAndDeformedQuad() throws Exception {
        try (var f = new Fixture()) {
            int root = f.root(45, 70);
            var parent = f.t.get(root);
            parent.scaleX = parent.scaleY = 2;
            parent.rotationRad = 0.53f;
            int child = f.sprite(30, 15, 25, 16);
            f.t.get(child).originX = 7;
            f.t.get(child).originY = 2;
            f.attach(child, root);
            f.world.getMapper(QuadDeformComponent.class).create(child).tlX = -6;
            int a = f.sprite(-90, -10, 30, 20);
            int c = f.sprite(450, 120, 45, 18);
            f.select(c, child, a);
            float low = f.bounds(child)[1];
            f.align.execute(Operation.SPACE_HORIZONTAL, 24d);
            f.align.execute(Operation.SPACE_HORIZONTAL, 24d);
            assertEquals(1, f.history.getCursor());
            f.process();
            assertEquals(24, f.bounds(child)[0] - f.bounds(a)[2], 0.0001);
            assertEquals(24, f.bounds(c)[0] - f.bounds(child)[2], 0.0001);
            assertEquals(low, f.bounds(child)[1], 0.0001);
            assertNotEquals(30, f.t.get(child).x, 0);
            assertNotEquals(15, f.t.get(child).y, 0);
        }
    }

    @Test
    public void rejectLossOfPrecisionNonfiniteAndInvalidGapsBeforeMutation() throws Exception {
        try (var f = new Fixture()) {
            int a = f.sprite(16777216, 0, 20, 10);
            int b = f.sprite(16777300, 0, 40, 10);
            f.select(a, b);
            for (double gap : new double[]{0.25, 1, Double.NaN, Double.POSITIVE_INFINITY, -1, Double.MAX_VALUE}) {
                assertThrows(Invalid.class, () -> f.align.execute(Operation.SPACE_HORIZONTAL, gap));
            }
            assertThrows(Invalid.class, () -> f.align.execute(Operation.LEFT, 0d));
            f.t.get(b).x = Float.NaN;
            assertThrows(Invalid.class, () -> f.align.placement().current(IntArray.with(a, b), 0,
                    Operation.SPACE_HORIZONTAL, 64, 12d));
            assertFalse(f.history.canUndo());
        }
    }
}
