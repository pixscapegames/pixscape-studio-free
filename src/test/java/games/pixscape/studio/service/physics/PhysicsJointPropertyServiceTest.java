package games.pixscape.studio.service.physics;

import games.pixscape.runtime.component.physics.PhysicsDistanceJointComponent;
import games.pixscape.studio.history.commands.EditDistanceJointCommand;
import games.pixscape.studio.service.physics.PhysicsJointPropertyService.Point;
import org.junit.Test;

import java.util.Map;

import static games.pixscape.runtime.component.physics.PhysicsJointComponent.*;
import static games.pixscape.studio.service.physics.PhysicsJointPropertyService.*;
import static org.junit.Assert.*;

public class PhysicsJointPropertyServiceTest {
    private final ResolvedPhysicsPose.Pose a = new ResolvedPhysicsPose.Pose();
    private final ResolvedPhysicsPose.Pose b = new ResolvedPhysicsPose.Pose();

    @Test
    public void preservesSignedTurnsAndValidatesOnlyFinalBounds() {
        var before = initial(TYPE_REVOLUTE, new Point(32, 0), a, b, 64);
        var after = project(before, Map.of("lowerAngleRad", 4, "upperAngleRad", 6,
                "motorSpeedRad", radians(720)), a, b, 64);
        assertEquals(720, clockwise((float) after.values(64).get("motorSpeedRad")), .001);
        assertEquals(-90, clockwise((float) Math.PI / 2), .001);
        assertEquals(30, clockwise((float) -Math.PI / 6), .001);
        assertThrows(IllegalArgumentException.class,
                () -> project(after, Map.of("lowerAngleRad", 7), a, b, 64));
    }

    @Test
    public void distanceAnchorsDoNotRetensionTheSpring() {
        b.x = 192;
        var before = initial(TYPE_DISTANCE, null, a, b, 64);
        var after = project(before, Map.of("anchorA", Map.of("x", 32, "y", 0)), a, b, 64);
        assertEquals(3f, after.values(64).get("lengthM"));
        assertEquals(Map.of("x", .5f, "y", 0f), after.values(1).get("anchorA"));
        assertEquals(Map.of("x", 0f, "y", 0f), before.values(1).get("anchorA"));
    }

    @Test
    public void rejectsMixedCoordinatesAndInvalidStrictValues() {
        var hinge = initial(TYPE_REVOLUTE, new Point(0, 0), a, b, 64);
        var xy = Map.of("x", 1, "y", 2);
        for (var patch : java.util.List.of(Map.of("pivotWorld", xy, "anchorA", xy),
                Map.of("anchorA", Map.of("x", 0)), Map.of("maxMotorTorque", -1),
                Map.of("motorSpeedRad", Double.NaN), Map.of("bodyARef", "other"),
                Map.of("lengthM", 4), Map.of("anchorB", Map.of("x", 1e-70, "y", 0)))) {
            assertThrows(IllegalArgumentException.class, () -> project(hinge, patch, a, b, 64));
        }
    }

    @Test
    public void snapshotRetainsRawValuesWhileInspectorClampsOnlyEditedField() {
        var d = new PhysicsDistanceJointComponent();
        d.lengthM = 0;
        d.dampingRatio = -1;
        var original = EditDistanceJointCommand.Snapshot.capture(d);
        distance(original, "dampingRatio", 4, Policy.INSPECTOR).apply(d);
        assertEquals(1, d.dampingRatio, 0);
        assertEquals(0, d.lengthM, 0);
        original.apply(d);
        assertEquals(-1, d.dampingRatio, 0);
        assertThrows(IllegalArgumentException.class, () -> distance(original, "lengthM", .0009, Policy.STRICT));
    }
}
