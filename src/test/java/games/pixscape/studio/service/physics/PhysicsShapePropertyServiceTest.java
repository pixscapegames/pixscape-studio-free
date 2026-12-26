package games.pixscape.studio.service.physics;

import games.pixscape.runtime.render.PhysicsDirtyBits;
import games.pixscape.runtime.service.PhysicsService;
import org.junit.Test;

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
}
