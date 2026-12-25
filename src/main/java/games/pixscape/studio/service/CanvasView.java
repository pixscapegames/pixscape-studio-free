package games.pixscape.studio.service;

import com.badlogic.gdx.graphics.OrthographicCamera;
import com.badlogic.gdx.math.Matrix4;
import com.badlogic.gdx.math.Rectangle;
import com.badlogic.gdx.utils.viewport.Viewport;

import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** One Studio-thread observation shared by every client of this canvas attachment. */
public final class CanvasView {
    public static final float MIN_ZOOM = 0.1f;
    public static final float MAX_ZOOM = 20f;

    public record Pose(float x, float y, float zoom) {}
    public record Bounds(double minX, double minY, double maxX, double maxY) {}
    public record Area(int x, int y, int width, int height, Bounds world) {}
    public record Snapshot(String viewId, Pose camera, Area canvas, Area clearArea) {}

    private final Viewport viewport;
    private final OrthographicCamera camera;
    private final Supplier<Rectangle> layout;
    private final Consumer<Pose> apply;
    private final Rectangle observedCenter = new Rectangle();
    private Snapshot observed;

    public CanvasView(Viewport viewport, Supplier<Rectangle> layout, Consumer<Pose> apply) {
        this.viewport = viewport;
        this.camera = (OrthographicCamera) viewport.getCamera();
        this.layout = layout;
        this.apply = apply;
    }

    public void invalidate() {
        observed = null;
    }

    public void cameraChanged() {
        if (observed != null && !matches(observed.camera)) {
            invalidate();
        }
    }

    /** Track intermediate changes even if the user returns to the same layout before the next read. */
    public void layoutChanged(Rectangle center) {
        if (observed != null && (!observedCenter.equals(center)
                || observed.canvas.x != viewport.getScreenX() || observed.canvas.y != viewport.getScreenY()
                || observed.canvas.width != viewport.getScreenWidth() || observed.canvas.height != viewport.getScreenHeight())) {
            invalidate();
        }
        cameraChanged();
    }

    private boolean matches(Pose pose) {
        return pose.x == camera.position.x && pose.y == camera.position.y && pose.zoom == camera.zoom;
    }

    public Snapshot read() {
        Rectangle center = layout.get();
        layoutChanged(center);
        if (center == null || viewport.getScreenWidth() <= 0 || viewport.getScreenHeight() <= 0) {
            return null;
        }
        if (observed != null) {
            return observed;
        }
        float[] m = camera.combined.val;
        if (!(m[Matrix4.M00] > 0 && m[Matrix4.M11] > 0) || m[Matrix4.M01] != 0 || m[Matrix4.M10] != 0
                || !valid(camera.position.x, camera.position.y, camera.zoom)) {
            return null;
        }
        int x = viewport.getScreenX();
        int y = viewport.getScreenY();
        int right = x + viewport.getScreenWidth();
        int top = y + viewport.getScreenHeight();
        var full = area(x, y, right, top);
        if (full == null) {
            return null;
        }
        var clear = area(Math.max(x, Math.round(center.x)), Math.max(y, Math.round(center.y)),
                Math.min(right, Math.round(center.x + center.width)), Math.min(top, Math.round(center.y + center.height)));
        observedCenter.set(center);
        observed = new Snapshot(UUID.randomUUID().toString(),
                new Pose(camera.position.x, camera.position.y, camera.zoom), full, clear);
        return observed;
    }

    /** Invert the live axis-aligned orthographic matrix at logical pixel edges, before HDPI or PNG scaling. */
    private Area area(int left, int bottom, int right, int top) {
        if (right <= left || top <= bottom) {
            return null;
        }
        var m = camera.combined.val;
        double x = 1.0 + m[Matrix4.M03];
        double y = 1.0 + m[Matrix4.M13];
        double sx = 2.0 / viewport.getScreenWidth();
        double sy = 2.0 / viewport.getScreenHeight();
        var bounds = new Bounds(
                ((left - viewport.getScreenX()) * sx - x) / m[Matrix4.M00],
                ((bottom - viewport.getScreenY()) * sy - y) / m[Matrix4.M11],
                ((right - viewport.getScreenX()) * sx - x) / m[Matrix4.M00],
                ((top - viewport.getScreenY()) * sy - y) / m[Matrix4.M11]);
        if (!(bounds.maxX > bounds.minX && bounds.maxY > bounds.minY)) {
            return null;
        }
        return new Area(left, bottom, right - left, top - bottom, bounds);
    }

    public boolean valid(float x, float y, float zoom) {
        return zoom >= MIN_ZOOM && zoom <= MAX_ZOOM
                && resolvable(x, camera.viewportWidth * zoom, viewport.getScreenWidth())
                && resolvable(y, camera.viewportHeight * zoom, viewport.getScreenHeight());
    }

    // Reject float overflow and positions where adjacent logical pixels collapse in world space.
    private static boolean resolvable(float position, float extent, int pixels) {
        float edge = Math.abs(position) + extent * 0.5f;
        return pixels > 0 && Float.isFinite(edge) && Math.ulp(edge) <= extent / pixels;
    }

    public Snapshot move(Pose target) {
        var before = observed.camera;
        try {
            apply.accept(target);
            var result = read();
            if (result != null && matches(target)) {
                return result;
            }
            throw new IllegalStateException("Canvas projection unavailable after move");
        } catch (RuntimeException failure) {
            invalidate();
            apply.accept(before);
            throw failure;
        }
    }
}
