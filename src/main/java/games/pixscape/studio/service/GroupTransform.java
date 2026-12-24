package games.pixscape.studio.service;

import games.pixscape.studio.history.commands.EditTransformCommand.Snapshot;
import games.pixscape.studio.service.EntityPlacementService.Bounds;
import games.pixscape.studio.service.EntityPlacementService.Invalid;
import games.pixscape.studio.service.EntityPlacementService.Move;
import games.pixscape.studio.service.EntityPlacementService.Placement;
import games.pixscape.studio.service.EntityPlacementService.Plan;

import java.util.ArrayList;
import java.util.List;

/** A relative editor operation. World coordinates never include Inspector display offsets. */
public final class GroupTransform {
    public enum Mode { TRANSLATE, ROTATE, SCALE }
    public enum Pivot { BOUNDS_CENTER, WORLD_POINT, INDIVIDUAL }

    public record Point(double x, double y) {
        public Point {
            check(x);
            check(y);
        }
    }

    public record Change(int index, Point from, Point to, Snapshot before, Snapshot after, boolean repeatDisabled) {}
    public record Result(Point center, List<Change> targets) {}

    private final Mode mode;
    private final Pivot pivot;
    private final Point point;
    private final double value;

    private GroupTransform(Mode mode, Pivot pivot, Point point, double value) {
        this.mode = mode;
        this.pivot = pivot;
        this.point = point;
        this.value = value;
    }

    public static GroupTransform translate(double dx, double dy) {
        return new GroupTransform(Mode.TRANSLATE, null, new Point(dx, dy), 0);
    }

    public static GroupTransform around(Mode mode, double value, Pivot pivot, Point point) {
        if (mode == null || mode == Mode.TRANSLATE || pivot == null || (pivot == Pivot.WORLD_POINT) != (point != null)) {
            throw new Invalid("INVALID_PIVOT");
        }
        check(value);
        if (mode == Mode.SCALE && value <= 0) {
            throw new Invalid("INVALID_FACTOR");
        }
        return new GroupTransform(mode, pivot, point, mode == Mode.ROTATE ? value % 360 : value);
    }

    public Mode mode() {
        return mode;
    }

    public Pivot pivot() {
        return pivot;
    }

    private static void check(double value) {
        if (!Float.isFinite((float) value) || value != 0 && (float) value == 0) {
            throw new Invalid("INVALID_COORDINATES");
        }
    }

    private Point center(Placement placement) {
        if (pivot != Pivot.BOUNDS_CENTER) {
            return pivot == Pivot.WORLD_POINT ? point : null;
        }
        Bounds union = placement.targets().getFirst().bounds();
        for (int i = 1; i < placement.targets().size(); i++) {
            union = union.union(placement.targets().get(i).bounds());
        }
        return new Point(((double) union.left() + union.right()) / 2, ((double) union.bottom() + union.top()) / 2);
    }

    Plan plan(Placement placement) {
        Point center = center(placement);
        var geometry = placement.geometry();
        var verification = geometry.verification();
        var targets = placement.targets();
        var moves = new ArrayList<Move>();
        var changes = new ArrayList<Change>();
        // Inspector degrees increase clockwise, while the world is Y-up.
        double radians = mode == Mode.ROTATE ? Math.toRadians(-value) : 0;
        double cos = Math.abs(value % 180) == 90 && mode == Mode.ROTATE ? 0 : Math.cos(radians);
        double sin = value % 180 == 0 ? 0 : Math.sin(radians);
        double factor = mode == Mode.SCALE ? value : 1;
        boolean neutral = mode == Mode.TRANSLATE ? point.x == 0 && point.y == 0 : radians == 0 && factor == 1;
        for (var target : targets) {
            geometry.checkGroupTarget(target.entity(), mode, neutral);
            var before = target.pose();
            Point from = geometry.pivot(target.entity(), before);
            double dx = 0;
            double dy = 0;
            if (mode == Mode.TRANSLATE) {
                dx = point.x;
                dy = point.y;
            } else if (center != null && !neutral) {
                double rx = from.x - center.x;
                double ry = from.y - center.y;
                // Compute the displacement directly, including for a distant world pivot.
                dx = (factor * cos - 1) * rx - factor * sin * ry;
                dy = factor * sin * rx + (factor * cos - 1) * ry;
            }
            check(dx);
            check(dy);
            var after = before;
            if (dx != 0 || dy != 0) {
                var inv = target.inverseParent();
                float x = (float) (before.x() + inv.m00 * dx + inv.m01 * dy);
                float y = (float) (before.y() + inv.m10 * dx + inv.m11 * dy);
                check(x);
                check(y);
                after = before.withX(x).withY(y);
            }
            if (!neutral && mode == Mode.ROTATE) {
                double turn = Math.PI * 2;
                double angle = (before.rotationRad() + radians) % turn;
                float rotation = (float) (angle < 0 ? angle + turn : angle);
                if (rotation == before.rotationRad()) {
                    throw new Invalid("UNREPRESENTABLE_TRANSFORM");
                }
                after = after.withRotationRad(rotation);
            } else if (!neutral && mode == Mode.SCALE) {
                float sx = (float) (before.scaleX() * factor);
                float sy = (float) (before.scaleY() * factor);
                if (!Float.isFinite(sx) || !Float.isFinite(sy) || sx == 0 || sy == 0
                        || sx == before.scaleX() || sy == before.scaleY()) {
                    throw new Invalid("INVALID_SCALE");
                }
                after = after.withScaleX(sx).withScaleY(sy);
            }
            Point to = geometry.pivot(target.entity(), after);
            if (mode == Mode.TRANSLATE && !neutral && from.equals(to)
                    || !close(from.x + dx, to.x) || !close(from.y + dy, to.y)) {
                throw new Invalid("UNREPRESENTABLE_TRANSFORM");
            }
            boolean disableRepeat = false;
            if (!before.sameAs(after)) {
                verification.movedBounds(target, after, placement.projected());
                disableRepeat = mode == Mode.ROTATE && geometry.disablesRepeat(target.entity(), after);
                moves.add(new Move(target.index(), (float) dx, (float) dy, before, after));
            }
            changes.add(new Change(target.index(), from, to, before, after, disableRepeat));
        }
        return new Plan(-1, targets.size(), List.copyOf(moves), null, new Result(center, List.copyOf(changes)));
    }

    private static boolean close(double expected, double actual) {
        return Math.abs(expected - actual) <= Math.max(0.0001, 2 * Math.ulp((float) expected));
    }
}
