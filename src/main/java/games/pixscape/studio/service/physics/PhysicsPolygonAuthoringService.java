package games.pixscape.studio.service.physics;

import com.artemis.World;
import com.badlogic.gdx.math.MathUtils;
import games.pixscape.runtime.physics.PhysicsGeometryData;
import games.pixscape.runtime.physics.PolygonValidator;
import games.pixscape.runtime.physics.PolygonValidationResult;
import games.pixscape.runtime.physics.PolygonBuildResult;
import games.pixscape.runtime.physics.PolygonDecomposer;

/**
 * Shared polygon-source validation used by Studio authoring tools.
 */
public final class PhysicsPolygonAuthoringService {
    public PhysicsPolygonAuthoringService(World world) {
        if (world == null) {
            throw new IllegalArgumentException("world cannot be null");
        }
    }

    public PolygonBuildResult buildFromSource(float[] vertices, int vertexCount) {
        return buildFromSource(vertices, vertexCount, null);
    }

    /** Box2D welds points nearer than half its linear slop before building the convex hull. */
    private static final float WELD_METERS = 0.0025f;

    public static PolygonBuildResult buildFromSource(float[] vertices, int count, PhysicsGeometryData pose) {
        var build = PolygonDecomposer.build(vertices, count);
        if (!build.isValid()) {
            return build;
        }
        float angle = pose == null ? 0f : pose.angleDegrees * MathUtils.degreesToRadians;
        float cos = MathUtils.cos(angle);
        float sin = MathUtils.sin(angle);
        float ox = pose == null ? 0f : pose.offsetX;
        float oy = pose == null ? 0f : pose.offsetY;
        float[] local = new float[2 * PolygonDecomposer.BOX2D_MAX_POLYGON_VERTICES];
        for (var part : build.parts()) {
            // Validate the actual float coordinates consumed by Box2D, at most eight per part.
            for (int i = 0; i < part.vertexCount * 2; i += 2) {
                float x = part.vertices[i];
                float y = part.vertices[i + 1];
                local[i] = x * cos - y * sin + ox;
                local[i + 1] = x * sin + y * cos + oy;
                for (int j = 0; j < i; j += 2) {
                    float dx = local[i] - local[j];
                    float dy = local[i + 1] - local[j + 1];
                    if (dx * dx + dy * dy < WELD_METERS * WELD_METERS) {
                        return PolygonBuildResult.failure(PolygonValidationResult.error(
                                PolygonValidationResult.DEGENERATE_EDGE, "Box2D would merge polygon vertices."));
                    }
                }
            }
            var validation = PolygonValidator.validate(local, part.vertexCount);
            if (!validation.isValid()) {
                return PolygonBuildResult.failure(validation);
            }
            if (!PolygonValidator.isConvex(local, part.vertexCount)
                    || PolygonValidator.signedArea(local, part.vertexCount) <= 0) {
                return PolygonBuildResult.failure(PolygonValidationResult.error(
                        PolygonValidationResult.DEGENERATE_ANGLE, "Invalid transformed convex part."));
            }
        }
        return build;
    }
}
