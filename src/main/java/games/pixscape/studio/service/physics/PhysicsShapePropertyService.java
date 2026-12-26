package games.pixscape.studio.service.physics;

import games.pixscape.runtime.physics.PhysicsGeometryData;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.runtime.render.PhysicsDirtyBits;

import java.math.BigDecimal;
import java.util.Map;

/** Project Inspector or automation values onto one detached source, never onto compiled pieces. */
public final class PhysicsShapePropertyService {
    public static final float MIN_SHAPE_HALF_M = 0.001f;

    public enum Policy {
        INSPECTOR, STRICT
    }

    public record Projection(PhysicsShapeData data, int dirtyMask, boolean typeChanged) {}

    private PhysicsShapePropertyService() {}

    public static float meters(float world, float ppm) {
        float value = world / ppm;
        require(Float.isFinite(ppm) && ppm > 0 && Float.isFinite(value) && (value != 0 || world == 0));
        return value;
    }

    public static float worldUnits(float meters, float ppm) {
        double value = (double) meters * ppm;
        require(Float.isFinite(ppm) && ppm > 0 && Float.isFinite((float) value)
                && ((float) value != 0 || meters == 0));
        return (float) value;
    }

    public static Projection project(PhysicsShapeData source, float ppm, Map<String, ?> patch, Policy policy) {
        require(source != null && !patch.isEmpty() && Float.isFinite(ppm) && ppm > 0);
        boolean strict = policy == Policy.STRICT;
        var shape = source.copy();
        var g = shape.geometry;
        int original = g == null ? -1 : g.shapeType;
        require(!strict || source.spatialBlockId == 0 && (original == PhysicsGeometryData.SHAPE_BOX
                || original == PhysicsGeometryData.SHAPE_CIRCLE));
        if (patch.containsKey("kind")) {
            require(g != null);
            g.shapeType = kind(patch.get("kind"));
        }
        boolean box = g != null && g.shapeType == PhysicsGeometryData.SHAPE_BOX;
        boolean circle = g != null && g.shapeType == PhysicsGeometryData.SHAPE_CIRCLE;
        boolean changed = g != null && original != g.shapeType;
        if (changed && strict) {
            requireDimensions(patch);
        }
        int dirty = 0;
        for (var entry : patch.entrySet()) {
            Object v = entry.getValue();
            String key = entry.getKey();
            switch (key) {
                case "kind" -> { /* resolved before dimensions */ }
                case "width" -> {
                    require(box);
                    g.halfWidth = half(v, ppm, strict);
                }
                case "height" -> {
                    require(box);
                    g.halfHeight = half(v, ppm, strict);
                }
                case "diameter" -> {
                    require(circle);
                    g.radius = half(v, ppm, strict);
                }
                case "offsetX", "offsetY" -> {
                    require(g != null);
                    float value = meters(number(v), ppm);
                    if ("offsetX".equals(key)) {
                        g.offsetX = value;
                    } else {
                        g.offsetY = value;
                    }
                }
                case "density" -> shape.density = number(v);
                case "friction" -> shape.friction = number(v);
                case "restitution" -> shape.restitution = number(v);
                case "sensor" -> {
                    require(v instanceof Boolean);
                    shape.sensor = (boolean) v;
                }
                case "categoryBits", "maskBits", "groupIndex" -> {
                    boolean signed = "groupIndex".equals(key);
                    short bits = bits(v, signed, strict);
                    if (signed) {
                        shape.groupIndex = bits;
                    } else if ("categoryBits".equals(key)) {
                        shape.categoryBits = bits;
                    } else {
                        shape.maskBits = bits;
                    }
                    dirty |= PhysicsDirtyBits.FILTER;
                    continue;
                }
                default -> throw new IllegalArgumentException("Unknown shape field");
            }
            dirty |= PhysicsDirtyBits.FIXTURE;
        }
        shape.validateStructure();
        if (strict) {
            float x = box ? g.halfWidth : g.radius;
            float y = box ? g.halfHeight : g.radius;
            require(x >= MIN_SHAPE_HALF_M && y >= MIN_SHAPE_HALF_M);
            worldUnits(2f * x, ppm);
            worldUnits(2f * y, ppm);
            worldUnits(g.offsetX, ppm);
            worldUnits(g.offsetY, ppm);
            // Reject overflow in float mass and inertia before publishing to Box2D.
            double area = (box ? 4d : Math.PI) * x * y;
            double extent = Math.max(Math.abs(g.offsetX) + (double) x, Math.abs(g.offsetY) + (double) y);
            require(Float.isFinite((float) area) && Float.isFinite((float) (extent * extent))
                    && Float.isFinite((float) (area * shape.density))
                    && Float.isFinite((float) (area * shape.density * extent * extent)));
        }
        return new Projection(shape, dirty, changed);
    }

    static void requireDimensions(Map<String, ?> patch) {
        require(kind(patch.get("kind")) == PhysicsGeometryData.SHAPE_BOX
                ? patch.containsKey("width") && patch.containsKey("height") : patch.containsKey("diameter"));
    }

    private static int kind(Object value) {
        require("BOX".equals(value) || "CIRCLE".equals(value));
        return "BOX".equals(value) ? PhysicsGeometryData.SHAPE_BOX : PhysicsGeometryData.SHAPE_CIRCLE;
    }

    private static float half(Object value, float ppm, boolean strict) {
        float half = meters(number(value), ppm) * 0.5f;
        require(!strict || half >= MIN_SHAPE_HALF_M);
        return Math.max(MIN_SHAPE_HALF_M, Math.abs(half));
    }

    private static short bits(Object value, boolean signed, boolean strict) {
        require(value instanceof Number);
        int n;
        try {
            n = new BigDecimal(value.toString()).intValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("Expected integer", invalid);
        }
        int clamped = Math.clamp(n, signed ? Short.MIN_VALUE : 0, signed ? Short.MAX_VALUE : 65535);
        require(!strict || n == clamped);
        return (short) clamped;
    }

    private static float number(Object value) {
        require(value instanceof Number);
        float n = ((Number) value).floatValue();
        require(Float.isFinite(n) && (n != 0 || new BigDecimal(value.toString()).signum() == 0));
        return n;
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException("Invalid physics shape value");
        }
    }
}
