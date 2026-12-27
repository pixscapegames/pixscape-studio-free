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

    @Test
    public void projectsTenFieldsInEitherOrderAndChecksFinalLimits() {
        var before = initial(TYPE_PRISMATIC, new Point(32, 0), a, b, 64);
        var patch = new java.util.LinkedHashMap<String, Object>();
        patch.put("lowerTranslationM", 2);
        patch.put("upperTranslationM", 3);
        patch.put("enableLimit", true);
        patch.put("enableMotor", true);
        patch.put("axis", Map.of("x", 3, "y", 4));
        patch.put("motorSpeedMps", -2);
        patch.put("maxMotorForce", 120);
        patch.put("anchorA", Map.of("x", 12, "y", 0));
        patch.put("anchorB", Map.of("x", 0, "y", 0));
        patch.put("collideConnected", true);
        var result = project(before, patch, a, b, 64);
        assertTrue(result.same(project(before, patch.reversed(), a, b, 64)));
        assertTrue(result.same(project(result, patch, a, b, 64)));
        assertEquals(Map.of("x", .6f, "y", .8f), result.values(64).get("axis"));
        assertEquals(-2f, result.values(64).get("motorSpeedMps"));
        assertThrows(IllegalArgumentException.class, () -> project(result, Map.of("upperTranslationM", 1), a, b, 64));
        patch.put("other", false);
        assertThrows(IllegalArgumentException.class, () -> project(result, patch, a, b, 64));
    }

    @Test
    public void onlyExplicitAxisEditsNormalizePrismaticAndWheelRetainsItsRawAxis() {
        var raw = new games.pixscape.runtime.component.physics.PhysicsPrismaticJointComponent();
        raw.axisX = 3;
        raw.axisY = 4;
        var snap = games.pixscape.studio.history.commands.EditPrismaticJointCommand.Snapshot.capture(raw);
        prismatic(snap, "motorSpeedMps", 1, Policy.STRICT).apply(raw);
        assertEquals(3, raw.axisX, 0);
        assertEquals(4, raw.axisY, 0);
        var wheel = initial(TYPE_WHEEL, new Point(32, 0), a, b, 80);
        assertEquals(4f, wheel.values(80).get("frequencyHz"));
        assertEquals(.7f, wheel.values(80).get("dampingRatio"));
        var opposite = Map.of("x", -3f, "y", -4f);
        var after = project(wheel, Map.of("axis", opposite, "motorSpeedRad", Math.PI, "dampingRatio", 1.2), a, b, 80);
        assertEquals(opposite, after.values(80).get("axis"));
        assertEquals(1.2f, after.values(80).get("dampingRatio"));
        assertEquals(-180, clockwise((float) after.values(80).get("motorSpeedRad")), .001);
        assertTrue(after.same(project(after, Map.of("axis", opposite), a, b, 80)));
        assertThrows(IllegalArgumentException.class, () -> new State(after.base(), null, null, snap, after.wheel(), null));
    }

    @Test
    public void rejectsFallbackAndFloatOverflowAndMismatchedParameters() {
        for (int type : new int[]{TYPE_PRISMATIC, TYPE_WHEEL}) {
            var start = initial(type, new Point(0, 0), a, b, 64);
            for (var invalid : java.util.List.of(Map.of("x", 0, "y", 0), Map.of("x", 1e-8, "y", 0),
                    Map.of("x", Float.MAX_VALUE, "y", 1), Map.of("x", Double.NaN, "y", 1), Map.of("y", 2))) {
                assertThrows(IllegalArgumentException.class, () -> project(start, Map.of("axis", invalid), a, b, 64));
            }
            assertThrows(IllegalArgumentException.class, () -> project(start, Map.of("axisX", 0), a, b, 64));
            assertThrows(IllegalArgumentException.class, () -> project(start,
                    Map.of(type == TYPE_WHEEL ? "motorSpeedMps" : "motorSpeedRad", 1), a, b, 64));
            assertThrows(IllegalArgumentException.class, () -> initial(type, null, a, b, 64));
        }
    }

    @Test
    public void weldUsesOrderedRelativeAnglesWithoutWrapping() {
        a.rotationRad = (float) Math.PI / 6;
        b.rotationRad = (float) -Math.PI / 3;
        var start = initial(TYPE_WELD, new Point(32, 0), a, b, 64);
        assertEquals(90, clockwise((float) start.values(64).get("referenceAngleRad")), .001);
        var other = project(start, Map.of("referenceAngleRad", 1.5 * Math.PI), a, b, 64);
        assertFalse(start.same(other));
        assertEquals(-270, clockwise((float) other.values(64).get("referenceAngleRad")), .001);
        assertEquals(-720, clockwise(radians(-720)), .001);
        assertEquals(a.rotationRad - b.rotationRad,
                initial(TYPE_WELD, new Point(32, 0), b, a, 80).values(80).get("referenceAngleRad"));
    }

    @Test
    public void weldLimitsDampingAndRejectsOtherTypes() {
        var start = initial(TYPE_WELD, new Point(0, 0), a, b, 64);
        for (var invalid : java.util.List.of(Map.of("axis", Map.of("x", 1, "y", 0)),
                Map.of("motorSpeedRad", 3), Map.of("frequencyHz", -1), Map.of("dampingRatio", 1.01),
                Map.of("referenceAngle", 35), Map.of("enableMotor", false))) {
            assertThrows(IllegalArgumentException.class, () -> project(start, invalid, a, b, 64));
        }
        var snapshot = weld(start.weld(), "dampingRatio", 3, Policy.INSPECTOR);
        var data = new games.pixscape.runtime.component.physics.PhysicsWeldJointComponent();
        snapshot.apply(data);
        assertEquals(1, data.dampingRatio, 0);
    }
}
