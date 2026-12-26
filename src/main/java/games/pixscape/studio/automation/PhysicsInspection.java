package games.pixscape.studio.automation;

import com.artemis.World;
import games.pixscape.runtime.component.physics.*;
import games.pixscape.runtime.physics.PhysicsGeometryData;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.studio.service.physics.PhysicsBodyPropertyService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntFunction;

/** Cold projections of authored data. No Box2D objects, compiled fixture pieces or UI selection. */
final class PhysicsInspection {
    private PhysicsInspection() {
    }

    static Map<String, Object> body(World world, int id, String ref, String name) {
        var state = PhysicsBodyPropertyService.inspect(world, id);
        var v = state.values();
        var shapes = world.getMapper(PhysicsShapesComponent.class).getSafe(id, null);
        var out = new LinkedHashMap<String, Object>();
        out.put("entityRef", ref);
        out.put("name", name);
        out.put("shapeCount", shapes == null ? 0 : shapes.shapes.size);
        out.put("staticOnly", state.staticOnly());
        out.put("type", PhysicsBodyPropertyService.typeName(v.type()));
        out.put("gravityScale", finite(v.gravityScale()));
        out.put("linearDamping", finite(v.linearDamping()));
        out.put("angularDamping", finite(v.angularDamping()));
        out.put("fixedRotation", v.fixedRotation());
        out.put("bullet", v.bullet());
        out.put("allowSleep", v.allowSleep());
        return Map.copyOf(out);
    }

    static Map<String, Object> shape(PhysicsShapeData shape, String ref, float ppm, IntFunction<String> volume) {
        var out = new LinkedHashMap<String, Object>();
        out.put("shapeRef", ref);
        out.put("enabled", shape.enabled);
        out.put("sensor", shape.sensor);
        out.put("density", finite(shape.density));
        out.put("friction", finite(shape.friction));
        out.put("restitution", finite(shape.restitution));
        out.put("categoryBits", Short.toUnsignedInt(shape.categoryBits));
        out.put("maskBits", Short.toUnsignedInt(shape.maskBits));
        out.put("groupIndex", (int) shape.groupIndex);
        boolean linked = shape.spatialBlockId > 0;
        out.put("linked", linked);
        if (linked) {
            out.put("kind", "POLYGON");
            out.put("volumeRef", volume.apply(shape.spatialBlockId));
        } else {
            var g = shape.geometry;
            if (g == null) {
                throw new IllegalStateException("Missing shape geometry.");
            }
            out.put("offsetX", finite(g.offsetX * ppm));
            out.put("offsetY", finite(g.offsetY * ppm));
            out.put("angleDegrees", finite(g.angleDegrees));
            switch (g.shapeType) {
                case PhysicsGeometryData.SHAPE_BOX -> {
                    out.put("kind", "BOX");
                    out.put("width", finite(g.halfWidth * 2 * ppm));
                    out.put("height", finite(g.halfHeight * 2 * ppm));
                }
                case PhysicsGeometryData.SHAPE_CIRCLE -> {
                    out.put("kind", "CIRCLE");
                    out.put("diameter", finite(g.radius * 2 * ppm));
                }
                case PhysicsGeometryData.SHAPE_POLYGON -> {
                    out.put("kind", "POLYGON");
                    if (g.polygonVertexCount < 3 || g.polygonVertices == null
                            || g.polygonVertexCount > g.polygonVertices.length / 2) {
                        throw new IllegalStateException("Invalid polygon.");
                    }
                    var points = new ArrayList<Map<String, Float>>();
                    for (int i = 0; i < g.polygonVertexCount; i++) {
                        points.add(point(g.polygonVertices[2 * i], g.polygonVertices[2 * i + 1], ppm));
                    }
                    out.put("vertices", points);
                }
                default -> throw new IllegalStateException("Unknown shape.");
            }
        }
        return Map.copyOf(out);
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

    static Map<String, Object> joint(World world, int id, String ref, float ppm, IntFunction<String> body,
                                     IntFunction<String> source) {
        var base = required(world, PhysicsJointComponent.class, id);
        var out = new LinkedHashMap<String, Object>();
        out.put("jointRef", ref);
        out.put("bodyARef", body.apply(base.aEid));
        out.put("bodyBRef", body.apply(base.bEid));
        out.put("collideConnected", base.collideConnected);
        out.put("anchorA", point(base.anchorAx, base.anchorAy, ppm));
        out.put("anchorB", point(base.anchorBx, base.anchorBy, ppm));
        switch (base.type) {
            case PhysicsJointComponent.TYPE_DISTANCE -> {
                var j = required(world, PhysicsDistanceJointComponent.class, id);
                out.put("type", "DISTANCE");
                out.put("lengthM", j.lengthM);
                out.put("frequencyHz", j.frequencyHz);
                out.put("dampingRatio", j.dampingRatio);
            }
            case PhysicsJointComponent.TYPE_REVOLUTE -> {
                var j = required(world, PhysicsRevoluteJointComponent.class, id);
                out.put("type", "REVOLUTE");
                out.put("enableLimit", j.enableLimit);
                out.put("lowerAngleRad", j.lowerAngleRad);
                out.put("upperAngleRad", j.upperAngleRad);
                out.put("enableMotor", j.enableMotor);
                out.put("motorSpeedRad", j.motorSpeedRad);
                out.put("maxMotorTorque", j.maxMotorTorque);
            }
            case PhysicsJointComponent.TYPE_PRISMATIC -> {
                var j = required(world, PhysicsPrismaticJointComponent.class, id);
                out.put("type", "PRISMATIC");
                out.put("axis", point(j.axisX, j.axisY, 1));
                out.put("enableLimit", j.enableLimit);
                out.put("lowerTranslationM", j.lowerTranslationM);
                out.put("upperTranslationM", j.upperTranslationM);
                out.put("enableMotor", j.enableMotor);
                out.put("motorSpeedMps", j.motorSpeedMps);
                out.put("maxMotorForce", j.maxMotorForce);
            }
            case PhysicsJointComponent.TYPE_WHEEL -> {
                var j = required(world, PhysicsWheelJointComponent.class, id);
                out.put("type", "WHEEL");
                out.put("axis", point(j.axisX, j.axisY, 1));
                out.put("frequencyHz", j.frequencyHz);
                out.put("dampingRatio", j.dampingRatio);
                out.put("enableMotor", j.enableMotor);
                out.put("motorSpeedRad", j.motorSpeedRad);
                out.put("maxMotorTorque", j.maxMotorTorque);
            }
            case PhysicsJointComponent.TYPE_WELD -> {
                var j = required(world, PhysicsWeldJointComponent.class, id);
                out.put("type", "WELD");
                out.put("referenceAngleRad", j.referenceAngleRad);
                out.put("frequencyHz", j.frequencyHz);
                out.put("dampingRatio", j.dampingRatio);
            }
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
        for (var value : out.values()) {
            if (value instanceof Float number) {
                finite(number);
            }
        }
        return Map.copyOf(out);
    }
}
