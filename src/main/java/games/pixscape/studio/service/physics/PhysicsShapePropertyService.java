package games.pixscape.studio.service.physics;

import games.pixscape.runtime.component.DimensionsComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.physics.PhysicsGeometryData;
import games.pixscape.runtime.physics.PolygonValidator;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.runtime.render.PhysicsDirtyBits;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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

    public record SpriteSize(float width, float height, float scaleX, float scaleY) {
        public static SpriteSize read(DimensionsComponent dimensions, TransformComponent transform) {
            require(dimensions != null && transform != null);
            return new SpriteSize(dimensions.width, dimensions.height, transform.scaleX, transform.scaleY);
        }

        public Map<String, Float> patch(PhysicsShapeData source, Policy policy) {
            require(source != null && source.geometry != null);
            float w = Math.abs(width * scaleX);
            float h = Math.abs(height * scaleY);
            require(Float.isFinite(w) && Float.isFinite(h));
            require(policy == Policy.INSPECTOR || width > 0 && height > 0 && w > 0 && h > 0);
            return switch (source.geometry.shapeType) {
                case PhysicsGeometryData.SHAPE_BOX -> Map.of("width", w, "height", h);
                case PhysicsGeometryData.SHAPE_CIRCLE -> Map.of("diameter", Math.min(w, h));
                default -> throw new IllegalArgumentException("Only boxes and circles support auto size");
            };
        }
    }

    /** Freeze coordinates by numeric value, retaining their order and precision for confirmation. */
    public static Map<String, ?> freeze(Map<String, ?> patch) {
        require(patch != null && patch.size() <= 13);
        if (!patch.containsKey("vertices")) {
            return Map.copyOf(patch);
        }
        var copy = new LinkedHashMap<String, Object>(patch);
        var points = points(patch.get("vertices"));
        var result = new ArrayList<Map<String, BigDecimal>>(points.size());
        for (var point : points) {
            require(point instanceof Map<?, ?>);
            var pair = (Map<?, ?>) point;
            require(pair.size() == 2);
            result.add(Map.of("x", coordinate(pair.get("x")), "y", coordinate(pair.get("y"))));
        }
        copy.put("vertices", List.copyOf(result));
        return Map.copyOf(copy);
    }

    private static BigDecimal coordinate(Object value) {
        require(value instanceof Number && value.toString().length() <= 64);
        var decimal = new BigDecimal(value.toString()).stripTrailingZeros();
        number(decimal);
        return decimal;
    }

    private static List<?> points(Object value) {
        require(value instanceof List<?> list && list.size() >= 3 && list.size() <= BodyDependencies.MAX_ITEMS);
        return (List<?>) value;
    }

    private static void contour(PhysicsGeometryData geometry, Object value, float ppm) {
        var points = points(value);
        float[] vertices = new float[points.size() * 2];
        int i = 0;
        for (var point : points) {
            require(point instanceof Map<?, ?> pair && pair.size() == 2);
            var pair = (Map<?, ?>) point;
            vertices[i++] = meters(number(pair.get("x")), ppm);
            vertices[i++] = meters(number(pair.get("y")), ppm);
        }
        geometry.polygonVertices = vertices;
        geometry.polygonVertexCount = points.size();
    }

    public static Projection project(PhysicsShapeData source, float ppm, Map<String, ?> patch, Policy policy) {
        require(source != null && !patch.isEmpty() && Float.isFinite(ppm) && ppm > 0);
        boolean strict = policy == Policy.STRICT;
        var shape = source.copy();
        var g = shape.geometry;
        int original = g == null ? -1 : g.shapeType;
        require(!strict || source.spatialBlockId == 0 && (original == PhysicsGeometryData.SHAPE_BOX
                || original == PhysicsGeometryData.SHAPE_CIRCLE || original == PhysicsGeometryData.SHAPE_POLYGON));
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
                case "vertices" -> {
                    require(g != null && g.shapeType == PhysicsGeometryData.SHAPE_POLYGON);
                    contour(g, v, ppm);
                }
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
        if (g != null && g.shapeType == PhysicsGeometryData.SHAPE_POLYGON) {
            var build = PhysicsPolygonAuthoringService.buildFromSource(g.polygonVertices, g.polygonVertexCount, g);
            require(build.isValid());
            if (patch.containsKey("vertices")) {
                g.polygonVertices = build.sourceVertices();
            }
            if (strict) {
                validatePolygon(shape, ppm);
            }
        } else if (strict) {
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

    private static void validatePolygon(PhysicsShapeData shape, float ppm) {
        var g = shape.geometry;
        worldUnits(g.offsetX, ppm);
        worldUnits(g.offsetY, ppm);
        double extent = 0;
        for (int i = 0; i < g.polygonVertexCount * 2; i++) {
            worldUnits(g.polygonVertices[i], ppm);
            extent = Math.max(extent, Math.abs(g.polygonVertices[i]));
        }
        extent = extent * 2 + Math.max(Math.abs(g.offsetX), Math.abs(g.offsetY));
        double area = Math.abs(PolygonValidator.signedArea(g.polygonVertices, g.polygonVertexCount));
        require(area > PolygonValidator.EPS && Float.isFinite((float) area)
                && Float.isFinite((float) (extent * extent))
                && Float.isFinite((float) (area * shape.density))
                && Float.isFinite((float) (area * shape.density * extent * extent)));
    }

    static void requireDimensions(Map<String, ?> patch) {
        require(switch (kind(patch.get("kind"))) {
            case PhysicsGeometryData.SHAPE_BOX -> patch.containsKey("width") && patch.containsKey("height");
            case PhysicsGeometryData.SHAPE_CIRCLE -> patch.containsKey("diameter");
            default -> patch.containsKey("vertices");
        });
    }

    private static int kind(Object value) {
        require(value instanceof String);
        return switch ((String) value) {
            case "BOX" -> PhysicsGeometryData.SHAPE_BOX;
            case "CIRCLE" -> PhysicsGeometryData.SHAPE_CIRCLE;
            case "POLYGON" -> PhysicsGeometryData.SHAPE_POLYGON;
            default -> throw new IllegalArgumentException("Unsupported shape kind");
        };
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
