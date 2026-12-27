package games.pixscape.studio.service.physics;

import com.artemis.World;
import games.pixscape.runtime.component.physics.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntFunction;

/** One lossless authored projection shared by inspection and dependency validation. */
public final class PhysicsJointState {
    private PhysicsJointState() {
    }

    private static float finite(float value) {
        if (!Float.isFinite(value)) {
            throw new IllegalStateException("Non-finite physics data.");
        }
        return value;
    }

    private static Map<String, Float> point(float x, float y, float ppm) {
        return Map.of("x", finite(x * ppm), "y", finite(y * ppm));
    }

    private static <T extends com.artemis.Component> T required(World world, Class<T> type, int id) {
        T component = world.getMapper(type).getSafe(id, null);
        if (component == null) {
            throw new IllegalStateException("Missing joint data.");
        }
        return component;
    }

    private static void common(Map<String, Object> out, PhysicsJointComponent base, float ppm) {
        out.put("collideConnected", base.collideConnected);
        out.put("anchorA", point(base.anchorAx, base.anchorAy, ppm));
        out.put("anchorB", point(base.anchorBx, base.anchorBy, ppm));
    }

    private static void distance(Map<String, Object> out, PhysicsDistanceJointComponent j) {
        out.put("type", "DISTANCE");
        out.put("lengthM", j.lengthM);
        out.put("frequencyHz", j.frequencyHz);
        out.put("dampingRatio", j.dampingRatio);
    }

    private static void revolute(Map<String, Object> out, PhysicsRevoluteJointComponent j) {
        out.put("type", "REVOLUTE");
        out.put("enableLimit", j.enableLimit);
        out.put("lowerAngleRad", j.lowerAngleRad);
        out.put("upperAngleRad", j.upperAngleRad);
        out.put("enableMotor", j.enableMotor);
        out.put("motorSpeedRad", j.motorSpeedRad);
        out.put("maxMotorTorque", j.maxMotorTorque);
    }

    private static void prismatic(Map<String, Object> out, PhysicsPrismaticJointComponent j) {
        out.put("type", "PRISMATIC");
        out.put("axis", point(j.axisX, j.axisY, 1));
        out.put("enableLimit", j.enableLimit);
        out.put("lowerTranslationM", j.lowerTranslationM);
        out.put("upperTranslationM", j.upperTranslationM);
        out.put("enableMotor", j.enableMotor);
        out.put("motorSpeedMps", j.motorSpeedMps);
        out.put("maxMotorForce", j.maxMotorForce);
    }

    private static void wheel(Map<String, Object> out, PhysicsWheelJointComponent j) {
        out.put("type", "WHEEL");
        out.put("axis", point(j.axisX, j.axisY, 1));
        out.put("frequencyHz", j.frequencyHz);
        out.put("dampingRatio", j.dampingRatio);
        out.put("enableMotor", j.enableMotor);
        out.put("motorSpeedRad", j.motorSpeedRad);
        out.put("maxMotorTorque", j.maxMotorTorque);
    }

    private static void weld(Map<String, Object> out, PhysicsWeldJointComponent j) {
        out.put("type", "WELD");
        out.put("referenceAngleRad", j.referenceAngleRad);
        out.put("frequencyHz", j.frequencyHz);
        out.put("dampingRatio", j.dampingRatio);
    }

    static Map<String, Object> editable(PhysicsJointComponent base, PhysicsDistanceJointComponent d,
                                        PhysicsRevoluteJointComponent r, PhysicsPrismaticJointComponent p,
                                        PhysicsWheelJointComponent w, PhysicsWeldJointComponent weld, float ppm) {
        var out = new LinkedHashMap<String, Object>();
        common(out, base, ppm);
        if (d != null) {
            distance(out, d);
        } else if (r != null) {
            revolute(out, r);
        } else if (p != null) {
            prismatic(out, p);
        } else if (w != null) {
            wheel(out, w);
        } else {
            weld(out, weld);
        }
        return validated(out);
    }

    public static Map<String, Object> joint(World world, int id, String ref, float ppm, IntFunction<String> body,
                                     IntFunction<String> source) {
        var base = required(world, PhysicsJointComponent.class, id);
        var out = new LinkedHashMap<String, Object>();
        out.put("jointRef", ref);
        out.put("bodyARef", body.apply(base.aEid));
        out.put("bodyBRef", body.apply(base.bEid));
        common(out, base, ppm);
        switch (base.type) {
            case PhysicsJointComponent.TYPE_DISTANCE -> distance(out,
                    required(world, PhysicsDistanceJointComponent.class, id));
            case PhysicsJointComponent.TYPE_REVOLUTE -> revolute(out,
                    required(world, PhysicsRevoluteJointComponent.class, id));
            case PhysicsJointComponent.TYPE_PRISMATIC -> prismatic(out,
                    required(world, PhysicsPrismaticJointComponent.class, id));
            case PhysicsJointComponent.TYPE_WHEEL -> wheel(out,
                    required(world, PhysicsWheelJointComponent.class, id));
            case PhysicsJointComponent.TYPE_WELD -> weld(out,
                    required(world, PhysicsWeldJointComponent.class, id));
            case PhysicsJointComponent.TYPE_FRICTION -> {
                var j = required(world, PhysicsFrictionJointComponent.class, id);
                out.put("type", "FRICTION");
                out.put("maxForce", j.maxForce);
                out.put("maxTorque", j.maxTorque);
            }
            case PhysicsJointComponent.TYPE_MOTOR -> {
                var j = required(world, PhysicsMotorJointComponent.class, id);
                out.put("type", "MOTOR");
                out.put("linearOffset", point(j.linearOffsetX, j.linearOffsetY, ppm));
                out.put("angularOffsetRad", j.angularOffsetRad);
                out.put("maxForce", j.maxForce);
                out.put("maxTorque", j.maxTorque);
                out.put("correctionFactor", j.correctionFactor);
            }
            case PhysicsJointComponent.TYPE_PULLEY -> {
                var j = required(world, PhysicsPulleyJointComponent.class, id);
                out.put("type", "PULLEY");
                out.put("groundA", point(j.groundAx, j.groundAy, ppm));
                out.put("groundB", point(j.groundBx, j.groundBy, ppm));
                out.put("lengthAM", j.lengthAM);
                out.put("lengthBM", j.lengthBM);
                out.put("ratio", j.ratio);
            }
            case PhysicsJointComponent.TYPE_GEAR -> {
                var j = required(world, PhysicsGearJointComponent.class, id);
                out.put("type", "GEAR");
                out.put("joint1Ref", source.apply(j.joint1Eid));
                out.put("joint2Ref", source.apply(j.joint2Eid));
                out.put("ratio", j.ratio);
            }
            default -> throw new IllegalStateException("Unsupported authored joint.");
        }
        return validated(out);
    }

    private static Map<String, Object> validated(Map<String, Object> out) {
        for (var value : out.values()) {
            if (value instanceof Float number) {
                finite(number);
            }
        }
        return Map.copyOf(out);
    }
}
