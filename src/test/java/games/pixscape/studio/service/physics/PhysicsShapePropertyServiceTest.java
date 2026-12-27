package games.pixscape.studio.service.physics;

import games.pixscape.runtime.physics.PolygonValidator;
import games.pixscape.runtime.render.PhysicsDirtyBits;
import games.pixscape.runtime.service.PhysicsService;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static games.pixscape.studio.service.physics.PhysicsShapePropertyService.Policy.*;
import static games.pixscape.studio.service.physics.PhysicsShapePropertyService.project;
import static org.junit.Assert.*;

public class PhysicsShapePropertyServiceTest {
    @Test
    public void mixedPatchPreservesUnrequestedValuesAndCombinesDirtyBits() {
        var source = PhysicsService.createDefaultShape(3);
        source.enabled = false;
        source.geometry.angleDegrees = 36;
        var before = source.copy();
        var result = project(source, 64, Map.of("width", 48, "height", 24, "offsetX", 8,
                "offsetY", -4, "density", 3, "sensor", true, "friction", 2, "restitution", 1.5,
                "categoryBits", 65535, "groupIndex", -32768), STRICT);
        assertTrue(source.contentEquals(before));
        var s = result.data();
        assertFalse(s.enabled);
        assertEquals(36, s.geometry.angleDegrees, 0);
        assertEquals(.375, s.geometry.halfWidth, 0);
        assertEquals(.1875, s.geometry.halfHeight, 0);
        assertEquals(.125, s.geometry.offsetX, 0);
        assertEquals(-.0625, s.geometry.offsetY, 0);
        assertEquals(PhysicsDirtyBits.FIXTURE | PhysicsDirtyBits.FILTER, result.dirtyMask());
        assertEquals(65535, Short.toUnsignedInt(s.categoryBits));
        assertEquals(Short.MIN_VALUE, s.groupIndex);
        assertEquals(PhysicsDirtyBits.FILTER, project(s, 64, Map.of("maskBits", 0), STRICT).dirtyMask());
    }

    @Test
    public void conversionRequiresDestinationDimensionsAndRejectsConflictingFields() {
        var box = PhysicsService.createDefaultShape(7);
        var round = project(box, 80, Map.of("kind", "CIRCLE", "diameter", 80), STRICT);
        assertTrue(round.typeChanged());
        assertEquals(.5, round.data().geometry.radius, 0);
        assertThrows(IllegalArgumentException.class, () -> project(box, 80, Map.of("kind", "CIRCLE"), STRICT));
        assertThrows(IllegalArgumentException.class, () -> project(round.data(), 80, Map.of("width", 2), STRICT));
        assertThrows(IllegalArgumentException.class, () -> project(round.data(), 80, Map.of("kind", "BOX", "width", 2), STRICT));
        assertThrows(IllegalArgumentException.class, () -> project(box, 80, Map.of("angleDegrees", 10), STRICT));
        assertThrows(IllegalArgumentException.class, () -> project(box, 80, Map.of("kind", "POLYGON"), STRICT));
    }

    @Test
    public void inspectorClampsWhileStrictRequestsRejectLossyValues() {
        var box = PhysicsService.createDefaultShape(1);
        var s = project(box, 64, Map.of("height", -24, "width", 0, "groupIndex", 99999), INSPECTOR).data();
        assertEquals(.1875, s.geometry.halfHeight, 0);
        assertEquals(.001f, s.geometry.halfWidth, 0);
        assertEquals(32767, s.groupIndex);
        for (var entry : Map.of("height", -24, "width", .127, "maskBits", 65536, "groupIndex", -32769,
                "categoryBits", .5, "friction", -1, "density", Double.NaN, "sensor", 1, "offsetX", Float.MIN_VALUE,
                "offsetY", Double.MAX_VALUE).entrySet()) {
            assertThrows(IllegalArgumentException.class,
                    () -> project(box, 64, Map.of(entry.getKey(), entry.getValue()), STRICT));
        }
        assertEquals(.001f, project(box, 64, Map.of("width", .128), STRICT).data().geometry.halfWidth, 0);
        assertThrows(IllegalArgumentException.class, () -> project(box, 0, Map.of("width", 5), STRICT));
    }

    private static List<Map<String, Number>> ring(int count) {
        var points = new java.util.ArrayList<Map<String, Number>>();
        for (int i = 0; i < count; i++) {
            double a = 2 * Math.PI * i / count;
            points.add(Map.of("x", 128 * Math.cos(a), "y", 128 * Math.sin(a)));
        }
        return points;
    }

    @Test
    public void contoursAreBoundedValidatedAndNormalizedWithoutFragmentingTheirSource() {
        var box = PhysicsService.createDefaultShape(3);
        for (int count : new int[]{3, 8, 9, 100}) {
            var points = ring(count);
            var result = project(box, 64, Map.of("kind", "POLYGON", "vertices", points.reversed()), STRICT);
            var g = result.data().geometry;
            assertEquals(count, g.polygonVertexCount);
            assertEquals(2f, g.polygonVertices[0], 0);
            var build = games.pixscape.runtime.physics.PolygonDecomposer.build(g.polygonVertices, count);
            assertTrue(build.isValid());
            assertEquals(count <= 8 ? 1 : count - 2, build.parts().size);
            for (var part : build.parts()) {
                assertTrue(part.vertexCount <= 8);
                assertTrue(PolygonValidator.isConvex(part.vertices, part.vertexCount));
            }
        }
        for (int count : new int[]{2, 101}) {
            assertThrows(IllegalArgumentException.class,
                    () -> project(box, 64, Map.of("kind", "POLYGON", "vertices", ring(count)), STRICT));
        }
    }

    @Test
    public void contourCannotBeChangedThroughTheOriginalRequestOrInactiveFields() {
        var points = ring(4);
        var patch = PhysicsShapePropertyService.freeze(Map.of("kind", "POLYGON", "vertices", points));
        points.clear();
        var box = PhysicsService.createDefaultShape(4);
        var polygon = project(box, 64, patch, STRICT).data();
        var dormant = project(polygon, 64, Map.of("kind", "BOX", "width", 12, "height", 6), STRICT).data();
        assertArrayEquals(polygon.geometry.polygonVertices, dormant.geometry.polygonVertices, 0);
        assertNotSame(polygon.geometry.polygonVertices, dormant.geometry.polygonVertices);
        assertThrows(IllegalArgumentException.class, () -> project(dormant, 64, Map.of("kind", "POLYGON"), STRICT));
        var restored = project(dormant, 64, patch, STRICT).data();
        assertArrayEquals(polygon.geometry.polygonVertices, restored.geometry.polygonVertices, 0);
        assertThrows(IllegalArgumentException.class, () -> project(restored, 64, Map.of("diameter", 64), STRICT));
        assertThrows(IllegalArgumentException.class, () -> project(box, 64, Map.of("vertices", ring(3)), STRICT));
    }

    @Test
    public void rejectDegenerateAndUnrepresentableContoursBeforePublication() {
        var box = PhysicsService.createDefaultShape(5);
        var a = Map.of("x", 0, "y", 0);
        var b = Map.of("x", 128, "y", 0);
        var c = Map.of("x", 0, "y", 128);
        for (var contour : List.of(List.of(a, b, c, a), List.of(a, b, b, c),
                List.of(a, b, Map.of("x", 1, "y", 0)),
                List.of(a, b, c, Map.of("x", 128, "y", 128)),
                List.of(a, b, Map.of("x", 128.00000001, "y", 0), c),
                List.of(a, b, Map.of("x", Double.NaN, "y", 1)),
                List.of(a, b, Map.of("x", Float.MIN_VALUE, "y", 1)),
                List.of(a, b, Map.of("x", Double.MAX_VALUE, "y", 1)))) {
            assertThrows(IllegalArgumentException.class,
                    () -> project(box, 64, Map.of("kind", "POLYGON", "vertices", contour), STRICT));
        }
    }

    @Test
    public void rejectNativeVertexWeldingAndOffsetPrecisionLoss() {
        var box = PhysicsService.createDefaultShape(6);
        var triangle = List.of(Map.of("x", 0, "y", 0), Map.of("x", .1, "y", 0), Map.of("x", 0, "y", .1));
        assertThrows(IllegalArgumentException.class,
                () -> project(box, 64, Map.of("kind", "POLYGON", "vertices", triangle), STRICT));
        assertThrows(IllegalArgumentException.class,
                () -> project(box, 64, Map.of("kind", "POLYGON", "vertices", ring(4), "offsetX", 1e15), STRICT));
    }

    @Test
    public void autoSizeUsesOnlyLocalDimensionsAndAbsoluteVisualScale() {
        var size = new PhysicsShapePropertyService.SpriteSize(160, 208, -1.25f, .75f);
        var box = PhysicsService.createDefaultShape(1);
        box.geometry.angleDegrees = 37;
        box.geometry.offsetX = .5f;
        var patch = size.patch(box, STRICT);
        var result = project(box, 64, patch, STRICT).data();
        assertTrue(result.contentEquals(project(box, 64, size.patch(box, INSPECTOR), INSPECTOR).data()));
        assertEquals(1.5625f, result.geometry.halfWidth, 0);
        assertEquals(1.21875f, result.geometry.halfHeight, 0);
        assertEquals(37f, result.geometry.angleDegrees, 0);
        assertEquals(.5f, result.geometry.offsetX, 0);
        var circle = project(box, 64, Map.of("kind", "CIRCLE", "diameter", 1), STRICT).data();
        assertEquals(1.21875f, project(circle, 64, size.patch(circle, STRICT), STRICT).data().geometry.radius, 0);
        assertThrows(IllegalArgumentException.class,
                () -> new PhysicsShapePropertyService.SpriteSize(0, 208, 1, 1).patch(box, STRICT));
    }
}
