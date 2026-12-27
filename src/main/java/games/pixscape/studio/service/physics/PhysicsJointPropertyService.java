package games.pixscape.studio.service.physics;

import com.artemis.World;
import com.badlogic.gdx.math.MathUtils;
import com.badlogic.gdx.math.Vector2;
import games.pixscape.runtime.component.physics.PhysicsDistanceJointComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.component.physics.PhysicsRevoluteJointComponent;
import games.pixscape.runtime.component.physics.PhysicsPrismaticJointComponent;
import games.pixscape.runtime.component.physics.PhysicsWheelJointComponent;
import games.pixscape.runtime.component.physics.PhysicsWeldJointComponent;
import games.pixscape.studio.history.commands.EditWeldJointCommand;
import games.pixscape.studio.history.commands.EditPrismaticJointCommand;
import games.pixscape.studio.history.commands.EditWheelJointCommand;
import games.pixscape.studio.helper.GeometryHelper;
import games.pixscape.studio.history.commands.EditDistanceJointCommand;
import games.pixscape.studio.history.commands.EditJointBaseCommand;
import games.pixscape.studio.history.commands.EditRevoluteJointCommand;

import java.math.BigDecimal;
import java.util.Map;

import static games.pixscape.runtime.component.physics.PhysicsJointComponent.TYPE_DISTANCE;
import static games.pixscape.runtime.component.physics.PhysicsJointComponent.TYPE_REVOLUTE;
import static games.pixscape.runtime.component.physics.PhysicsJointComponent.TYPE_PRISMATIC;
import static games.pixscape.runtime.component.physics.PhysicsJointComponent.TYPE_WHEEL;
import static games.pixscape.runtime.component.physics.PhysicsJointComponent.TYPE_WELD;

/** Detached projections. Local anchors are stored in metres, all angular quantities in radians. */
public final class PhysicsJointPropertyService {
    public static final int MAX_PATCH_FIELDS = 10;

    private PhysicsJointPropertyService() {
    }

    public enum Policy {
        INSPECTOR, STRICT
    }

    public record Point(float x, float y) {
        public static Point read(Object value) {
            require(value instanceof Map<?, ?> pair && pair.size() == 2);
            var pair = (Map<?, ?>) value;
            return new Point(number(pair.get("x")), number(pair.get("y")));
        }
    }

    public record State(EditJointBaseCommand.Snapshot base, EditDistanceJointCommand.Snapshot distance,
                        EditRevoluteJointCommand.Snapshot revolute, EditPrismaticJointCommand.Snapshot prismatic,
                        EditWheelJointCommand.Snapshot wheel, EditWeldJointCommand.Snapshot weld) {
        public State {
            require(base != null && (distance != null ? 1 : 0) + (revolute != null ? 1 : 0)
                    + (prismatic != null ? 1 : 0) + (wheel != null ? 1 : 0) + (weld != null ? 1 : 0) == 1);
        }

        public boolean same(State other) {
            return other != null && base.sameAs(other.base)
                    && (distance != null ? distance.sameAs(other.distance)
                    : revolute != null ? revolute.sameAs(other.revolute)
                    : prismatic != null ? prismatic.sameAs(other.prismatic)
                    : wheel != null ? wheel.sameAs(other.wheel) : weld.sameAs(other.weld));
        }

        public Map<String, Object> values(float ppm) {
            var j = new PhysicsJointComponent();
            base.apply(j);
            var d = distance == null ? null : new PhysicsDistanceJointComponent();
            var r = revolute == null ? null : new PhysicsRevoluteJointComponent();
            var p = prismatic == null ? null : new PhysicsPrismaticJointComponent();
            var w = wheel == null ? null : new PhysicsWheelJointComponent();
            var weldData = weld == null ? null : new PhysicsWeldJointComponent();
            if (d != null) {
                distance.apply(d);
            } else if (r != null) {
                revolute.apply(r);
            } else if (p != null) {
                prismatic.apply(p);
            } else if (w != null) {
                wheel.apply(w);
            } else {
                weld.apply(weldData);
            }
            return PhysicsJointState.editable(j, d, r, p, w, weldData, ppm);
        }
    }

    public static float clockwise(float radians) {
        return radians == 0 ? 0 : -GeometryHelper.radToDeg(radians);
    }

    public static float radians(float clockwise) {
        return clockwise == 0 ? 0 : -GeometryHelper.degToRad(clockwise);
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException("Invalid joint parameters");
        }
    }

    static float number(Object value) {
        require(value instanceof Number && value.toString().length() <= 64);
        float result = ((Number) value).floatValue();
        require(Float.isFinite(result) && (result != 0 || new BigDecimal(value.toString()).signum() == 0));
        return result;
    }

    private static boolean flag(Object value) {
        require(value instanceof Boolean);
        return (boolean) value;
    }

    private static float bounded(Object value, float min, float max, Policy policy) {
        float n = number(value);
        require(policy == Policy.INSPECTOR || n >= min && n <= max);
        return Math.clamp(n, min, max);
    }

    public static EditJointBaseCommand.Snapshot base(EditJointBaseCommand.Snapshot source, String key, Object v) {
        return switch (key) {
            case "anchorAx" -> source.withAnchorAx(number(v));
            case "anchorAy" -> source.withAnchorAy(number(v));
            case "anchorBx" -> source.withAnchorBx(number(v));
            case "anchorBy" -> source.withAnchorBy(number(v));
            case "collideConnected" -> source.withCollideConnected(flag(v));
            default -> throw new IllegalArgumentException("Unknown joint field");
        };
    }

    public static EditDistanceJointCommand.Snapshot distance(EditDistanceJointCommand.Snapshot source,
                                                               String key, Object v, Policy policy) {
        return switch (key) {
            case "lengthM" -> source.withLengthM(bounded(v, .001f, Float.MAX_VALUE, policy));
            case "frequencyHz" -> source.withFrequencyHz(bounded(v, 0, Float.MAX_VALUE, policy));
            case "dampingRatio" -> source.withDampingRatio(bounded(v, 0, 1, policy));
            default -> throw new IllegalArgumentException("Unknown distance field");
        };
    }

    public static EditRevoluteJointCommand.Snapshot revolute(EditRevoluteJointCommand.Snapshot source,
                                                               String key, Object v, Policy policy) {
        var result = switch (key) {
            case "enableLimit" -> source.withEnableLimit(flag(v));
            case "enableMotor" -> source.withEnableMotor(flag(v));
            case "lowerAngleRad" -> source.withLowerAngleRad(number(v));
            case "upperAngleRad" -> source.withUpperAngleRad(number(v));
            case "motorSpeedRad" -> source.withMotorSpeedRad(number(v));
            case "maxMotorTorque" -> source.withMaxMotorTorque(bounded(v, 0, Float.MAX_VALUE, policy));
            default -> throw new IllegalArgumentException("Unknown revolute field");
        };
        return policy == Policy.INSPECTOR && !result.ordered() ? source : result;
    }

    private static Point axis(Object value) {
        var p = Point.read(value);
        // Check the actual float intermediates as well as the robust authoring norm.
        float squared = p.x * p.x + p.y * p.y;
        require(Math.hypot(p.x, p.y) >= 1e-6f && Float.isFinite(squared) && squared >= 1e-12f);
        return p;
    }

    public static EditPrismaticJointCommand.Snapshot prismatic(EditPrismaticJointCommand.Snapshot source,
                                                               String key, Object v, Policy policy) {
        var result = switch (key) {
            case "axis" -> {
                var point = axis(v);
                yield source.withAxis(point.x, point.y);
            }
            case "enableLimit" -> source.withEnableLimit(flag(v));
            case "lowerTranslationM" -> source.withLowerTranslationM(number(v));
            case "upperTranslationM" -> source.withUpperTranslationM(number(v));
            case "enableMotor" -> source.withEnableMotor(flag(v));
            case "motorSpeedMps" -> source.withMotorSpeedMps(number(v));
            case "maxMotorForce" -> source.withMaxMotorForce(bounded(v, 0, Float.MAX_VALUE, policy));
            default -> throw new IllegalArgumentException("Unknown prismatic field");
        };
        return policy == Policy.INSPECTOR && !result.ordered() ? source : result;
    }

    public static EditWheelJointCommand.Snapshot wheel(EditWheelJointCommand.Snapshot source,
                                                      String key, Object v, Policy policy) {
        return switch (key) {
            case "axis" -> {
                var point = axis(v);
                yield source.withAxisX(point.x).withAxisY(point.y);
            }
            case "frequencyHz" -> source.withFrequencyHz(bounded(v, 0, Float.MAX_VALUE, policy));
            case "dampingRatio" -> source.withDampingRatio(bounded(v, 0, Float.MAX_VALUE, policy));
            case "enableMotor" -> source.withEnableMotor(flag(v));
            case "motorSpeedRad" -> source.withMotorSpeedRad(number(v));
            case "maxMotorTorque" -> source.withMaxMotorTorque(bounded(v, 0, Float.MAX_VALUE, policy));
            default -> throw new IllegalArgumentException("Unknown wheel field");
        };
    }

    public static EditWeldJointCommand.Snapshot weld(EditWeldJointCommand.Snapshot source,
                                                    String key, Object v, Policy policy) {
        return switch (key) {
            case "referenceAngleRad" -> source.withReferenceAngleRad(number(v));
            case "frequencyHz" -> source.withFrequencyHz(bounded(v, 0, Float.MAX_VALUE, policy));
            case "dampingRatio" -> source.withDampingRatio(bounded(v, 0, 1, policy));
            default -> throw new IllegalArgumentException("Unknown weld field");
        };
    }

    static State capture(World world, int id) {
        var j = world.getMapper(PhysicsJointComponent.class).get(id);
        var d = world.getMapper(PhysicsDistanceJointComponent.class).getSafe(id, null);
        var r = world.getMapper(PhysicsRevoluteJointComponent.class).getSafe(id, null);
        var p = world.getMapper(PhysicsPrismaticJointComponent.class).getSafe(id, null);
        var w = world.getMapper(PhysicsWheelJointComponent.class).getSafe(id, null);
        var weld = world.getMapper(PhysicsWeldJointComponent.class).getSafe(id, null);
        require((d != null) == (j.type == TYPE_DISTANCE) && (r != null) == (j.type == TYPE_REVOLUTE)
                && (p != null) == (j.type == TYPE_PRISMATIC) && (w != null) == (j.type == TYPE_WHEEL)
                && (weld != null) == (j.type == TYPE_WELD));
        return new State(EditJointBaseCommand.Snapshot.capture(j), EditDistanceJointCommand.Snapshot.capture(d),
                EditRevoluteJointCommand.Snapshot.capture(r), EditPrismaticJointCommand.Snapshot.capture(p),
                EditWheelJointCommand.Snapshot.capture(w), EditWeldJointCommand.Snapshot.capture(weld));
    }

    static State initial(int type, Point pivot, ResolvedPhysicsPose.Pose a, ResolvedPhysicsPose.Pose b, float ppm) {
        var base = new EditJointBaseCommand.Snapshot(false, 0, 0, 0, 0);
        if (type == TYPE_DISTANCE) {
            require(pivot == null);
            float length = Vector2.dst(a.x, a.y, b.x, b.y);
            return new State(base, new EditDistanceJointCommand.Snapshot(
                    Math.max(.001f, PhysicsShapePropertyService.meters(length, ppm)), 0, 0), null, null, null, null);
        }
        require(pivot != null);
        var anchors = pivot(base, pivot, a, b, ppm);
        return switch (type) {
            case TYPE_REVOLUTE -> new State(anchors, null,
                    EditRevoluteJointCommand.Snapshot.capture(new PhysicsRevoluteJointComponent()), null, null, null);
            case TYPE_PRISMATIC -> new State(anchors, null, null,
                    EditPrismaticJointCommand.Snapshot.capture(new PhysicsPrismaticJointComponent()), null, null);
            case TYPE_WHEEL -> new State(anchors, null, null, null,
                    EditWheelJointCommand.Snapshot.capture(new PhysicsWheelJointComponent()), null);
            case TYPE_WELD -> new State(anchors, null, null, null, null,
                    new EditWeldJointCommand.Snapshot(number(b.rotationRad - a.rotationRad), 0, 0));
            default -> throw new IllegalArgumentException("Unsupported joint type");
        };
    }

    static State project(State before, Map<String, ?> patch, ResolvedPhysicsPose.Pose a,
                         ResolvedPhysicsPose.Pose b, float ppm) {
        var common = before.base;
        var d = before.distance;
        var r = before.revolute;
        var prism = before.prismatic;
        var w = before.wheel;
        var weld = before.weld;
        require(!patch.isEmpty() && patch.size() <= MAX_PATCH_FIELDS);
        for (var field : patch.entrySet()) {
            var key = field.getKey();
            var value = field.getValue();
            switch (key) {
                case "anchorA", "anchorB" -> {
                    var p = Point.read(value);
                    common = base(common, key + "x", PhysicsShapePropertyService.meters(p.x, ppm));
                    common = base(common, key + "y", PhysicsShapePropertyService.meters(p.y, ppm));
                }
                case "collideConnected" -> common = base(common, key, value);
                case "pivotWorld" -> {
                    require(d == null && !patch.containsKey("anchorA") && !patch.containsKey("anchorB"));
                    common = pivot(common, Point.read(value), a, b, ppm);
                }
                default -> {
                    if (d != null) {
                        d = distance(d, key, value, Policy.STRICT);
                    } else if (r != null) {
                        r = revolute(r, key, value, Policy.STRICT);
                    } else if (prism != null) {
                        prism = prismatic(prism, key, value, Policy.STRICT);
                    } else if (w != null) {
                        w = wheel(w, key, value, Policy.STRICT);
                    } else {
                        weld = weld(weld, key, value, Policy.STRICT);
                    }
                }
            }
        }
        require(r == null || r.ordered());
        require(prism == null || prism.ordered());
        return new State(common, d, r, prism, w, weld);
    }

    private static EditJointBaseCommand.Snapshot pivot(EditJointBaseCommand.Snapshot base, Point pivot,
                                                       ResolvedPhysicsPose.Pose a, ResolvedPhysicsPose.Pose b, float ppm) {
        var first = local(pivot, a, ppm);
        var second = local(pivot, b, ppm);
        return base.withAnchorAx(first.x).withAnchorAy(first.y).withAnchorBx(second.x).withAnchorBy(second.y);
    }

    private static Point local(Point pivot, ResolvedPhysicsPose.Pose pose, float ppm) {
        float x = PhysicsShapePropertyService.meters(pivot.x - pose.x, ppm);
        float y = PhysicsShapePropertyService.meters(pivot.y - pose.y, ppm);
        float cos = MathUtils.cos(pose.rotationRad);
        float sin = MathUtils.sin(pose.rotationRad);
        return new Point(number(x * cos + y * sin), number(-x * sin + y * cos));
    }
}
