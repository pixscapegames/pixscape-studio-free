package games.pixscape.studio.history.commands;

import games.pixscape.runtime.tiled.TiledEntityRole;

import com.artemis.ComponentMapper;
import com.artemis.World;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.hierarchy.GameObjectTransformMath;
import games.pixscape.runtime.render.GeometryDirty;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.HistoryManager;

import java.util.Objects;

public final class EditTransformCommand implements Command, HistoryManager.SupportsNoop {

    public static final class Snapshot {
        private final float x;
        private final float y;
        private final float rotationRad;
        private final float scaleX;
        private final float scaleY;
        private final float originX;
        private final float originY;

        public Snapshot(float x,
                        float y,
                        float rotationRad,
                        float scaleX,
                        float scaleY,
                        float originX,
                        float originY) {
            this.x = x;
            this.y = y;
            this.rotationRad = rotationRad;
            this.scaleX = scaleX;
            this.scaleY = scaleY;
            this.originX = originX;
            this.originY = originY;
        }

        public static Snapshot capture(TransformComponent transform) {
            if (transform == null) return null;
            return new Snapshot(
                    transform.x,
                    transform.y,
                    transform.rotationRad,
                    transform.scaleX,
                    transform.scaleY,
                    transform.originX,
                    transform.originY
            );
        }

        public float x() {
            return x;
        }

        public float y() {
            return y;
        }

        public float originX() {
            return originX;
        }

        public float originY() {
            return originY;
        }

        public float rotationRad() {
            return rotationRad;
        }

        public float scaleX() {
            return scaleX;
        }

        public float scaleY() {
            return scaleY;
        }

        public Snapshot withX(float value) {
            return new Snapshot(value, y, rotationRad, scaleX, scaleY, originX, originY);
        }

        public Snapshot withY(float value) {
            return new Snapshot(x, value, rotationRad, scaleX, scaleY, originX, originY);
        }

        public Snapshot withRotationRad(float value) {
            return new Snapshot(x, y, value, scaleX, scaleY, originX, originY);
        }

        public Snapshot withScaleX(float value) {
            return new Snapshot(x, y, rotationRad, value, scaleY, originX, originY);
        }

        public Snapshot withScaleY(float value) {
            return new Snapshot(x, y, rotationRad, scaleX, value, originX, originY);
        }

        public Snapshot withUniformScale(float value) {
            return new Snapshot(x, y, rotationRad, value, value, originX, originY);
        }

        public Snapshot withOriginX(float value) {
            return new Snapshot(x, y, rotationRad, scaleX, scaleY, value, originY);
        }

        public Snapshot withOriginY(float value) {
            return new Snapshot(x, y, rotationRad, scaleX, scaleY, originX, value);
        }

        public void apply(TransformComponent transform) {
            transform.x = x;
            transform.y = y;
            transform.rotationRad = rotationRad;
            transform.scaleX = scaleX;
            transform.scaleY = scaleY;
            transform.originX = originX;
            transform.originY = originY;
        }

        public boolean sameAs(Snapshot other) {
            if (other == null) return false;
            return Float.compare(x, other.x) == 0
                    && Float.compare(y, other.y) == 0
                    && Float.compare(rotationRad, other.rotationRad) == 0
                    && Float.compare(scaleX, other.scaleX) == 0
                    && Float.compare(scaleY, other.scaleY) == 0
                    && Float.compare(originX, other.originX) == 0
                    && Float.compare(originY, other.originY) == 0;
        }
    }

    private final World world;
    private final HistoryIdRegistry historyIds;
    private final long entityHistoryId;
    private final TransformOp op;
    private final Snapshot before;
    private final Snapshot after;
    private final EditRenderRepeatCommand.Snapshot beforeRepeat;
    private final EditRenderRepeatCommand.Snapshot afterRepeat;
    private final boolean noop;

    public EditTransformCommand(World world,
                                HistoryIdRegistry historyIds,
                                int entityId,
                                TransformOp op,
                                Snapshot before,
                                Snapshot after) {
        this.world = world;
        this.historyIds = historyIds;
        this.op = Objects.requireNonNull(op, "op");
        this.before = before;
        this.after = after;
        if (after != null) {
            TransformComponent candidate = new TransformComponent();
            after.apply(candidate);
            TiledEntityRole.requireTransform(world, entityId, candidate);
        }
        boolean rejectedScale = false;
        if (world != null && world.getMapper(GameObjectComponent.class).has(entityId)) {
            if (op == TransformOp.SCALE && after != null) {
                rejectedScale = !isValidGameObjectScale(after)
                        || !GameObjectHierarchyCommandSupport.canApplyScale(
                        world, entityId, after.scaleX, after.scaleY);
            } else {
                requireValidGameObjectTransform(after);
            }
        }
        this.beforeRepeat = op == TransformOp.ROTATE
                ? RepeatRotationConstraint.captureRepeat(world, entityId)
                : null;
        this.afterRepeat = op == TransformOp.ROTATE && after != null
                ? RepeatRotationConstraint.repeatAfterRotation(beforeRepeat, after.rotationRad())
                : beforeRepeat;

        this.entityHistoryId = !rejectedScale && world != null && historyIds != null
                && before != null && after != null
                && (!before.sameAs(after) || !repeatSnapshotsSame(beforeRepeat, afterRepeat))
                ? historyIds.ensureForEntity(entityId) : -1L;
        this.noop = world == null
                || historyIds == null
                || entityHistoryId <= 0L
                || before == null
                || after == null
                || rejectedScale
                || (before.sameAs(after) && repeatSnapshotsSame(beforeRepeat, afterRepeat));
    }

    public static boolean disablesRepeat(World world, int entity, float rotationRad) {
        var before = RepeatRotationConstraint.captureRepeat(world, entity);
        return before.enabled() && !RepeatRotationConstraint.repeatAfterRotation(before, rotationRad).enabled();
    }

    public boolean repeatMatches(boolean applied) {
        if (op != TransformOp.ROTATE) {
            return true;
        }
        int entity = resolveEntityId();
        return entity >= 0 && RepeatRotationConstraint.captureRepeat(world, entity)
                .sameAs(applied ? afterRepeat : beforeRepeat);
    }

    private static boolean isValidGameObjectScale(Snapshot snapshot) {
        if (snapshot == null) return false;
        try {
            requireValidGameObjectTransform(snapshot);
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static void requireValidGameObjectTransform(Snapshot snapshot) {
        if (snapshot == null) return;
        TransformComponent candidate = new TransformComponent();
        snapshot.apply(candidate);
        GameObjectTransformMath.requirePositiveUniformParentScale(candidate);
    }

    @Override
    public String label() {
        return switch (op) {
            case MOVE -> "Edit Transform Position";
            case ROTATE -> "Edit Transform Rotation";
            case SCALE -> "Edit Transform Scale";
            case ORIGIN -> "Edit Transform Origin";
        };
    }

    @Override
    public boolean isNoop() {
        return noop;
    }

    @Override
    public void redo() {
        apply(after, afterRepeat);
    }

    @Override
    public void undo() {
        apply(before, beforeRepeat);
    }

    private void apply(Snapshot snapshot, EditRenderRepeatCommand.Snapshot repeatSnapshot) {
        if (noop || snapshot == null) return;

        int entityId = resolveEntityId();
        if (entityId < 0) return;

        ComponentMapper<TransformComponent> mTransform = world.getMapper(TransformComponent.class);
        TransformComponent transform = mTransform.getSafe(entityId, null);
        if (transform == null) return;

        TransformComponent candidate = new TransformComponent();
        snapshot.apply(candidate);
        TiledEntityRole.requireTransform(world, entityId, candidate);
        snapshot.apply(transform);

        DirtyTrackerSystem dirty = world.getSystem(DirtyTrackerSystem.class);
        if (dirty != null) {
            dirty.geometry(entityId, GeometryDirty.ALL);
        }

        RepeatRotationConstraint.applyRepeat(world, entityId, repeatSnapshot, EventFlow.tag(this));
        if ((op == TransformOp.ROTATE || op == TransformOp.SCALE)
                && (before.x != after.x || before.y != after.y)) {
            EventFlow.i().publish(new EventFlow.EntityChanged(entityId, TransformOp.MOVE, EventFlow.tag(this)));
        }
        EventFlow.i().publish(new EventFlow.EntityChanged(entityId, op, EventFlow.tag(this)));
    }

    private int resolveEntityId() {
        int entityId = historyIds.entityOfHistoryId(entityHistoryId);
        if (entityId < 0 || !world.getEntityManager().isActive(entityId)) {
            return -1;
        }
        return entityId;
    }

    private static boolean repeatSnapshotsSame(EditRenderRepeatCommand.Snapshot a,
                                               EditRenderRepeatCommand.Snapshot b) {
        if (a == null) return b == null;
        return a.sameAs(b);
    }
}
