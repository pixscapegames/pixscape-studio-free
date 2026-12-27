package games.pixscape.studio.automation;

import com.artemis.World;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.physics.PhysicsGeometryData;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.studio.service.physics.PhysicsBodyPropertyService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
        if (ref != null) {
            out.put("shapeRef", ref);
        }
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
                    out.put("vertices", List.copyOf(points));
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
}
