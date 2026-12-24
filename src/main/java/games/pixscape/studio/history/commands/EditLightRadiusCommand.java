package games.pixscape.studio.history.commands;

import com.artemis.World;
import games.pixscape.runtime.component.DimensionsComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.HistoryManager;

public final class EditLightRadiusCommand implements Command, HistoryManager.SupportsNoop {
    public static final float MIN_RADIUS = 1f;

    /** A pre-existing quad need not have been constructed from the current radius. */
    public record Geometry(float width, float height, float originX, float originY) {
        public static Geometry capture(World world, int id) {
            var dim = world.getMapper(DimensionsComponent.class).getSafe(id, null);
            var transform = world.getMapper(TransformComponent.class).getSafe(id, null);
            return new Geometry(dim == null ? 0 : dim.width, dim == null ? 0 : dim.height,
                    transform == null ? 0 : transform.originX, transform == null ? 0 : transform.originY);
        }

        public void restore(World world, int id) {
            var dim = world.getMapper(DimensionsComponent.class).getSafe(id, null);
            if (dim != null) {
                dim.width = width;
                dim.height = height;
            }
            var transform = world.getMapper(TransformComponent.class).getSafe(id, null);
            if (transform != null) {
                transform.originX = originX;
                transform.originY = originY;
            }
        }
    }

    private final Geometry beforeGeometry;
    private final World world;
    private final HistoryIdRegistry historyIds;
    private final long historyId;
    private final float beforeRadius;
    private final float afterRadius;
    private final float beforeRotationRad;
    private final float afterRotationRad;
    private final boolean editRotation;
    private final DirtyTrackerSystem dirty;
    private final int sourceTag = EventFlow.tag(this);

    public EditLightRadiusCommand(World world, HistoryIdRegistry historyIds, int entityId, float beforeRadius, float afterRadius) {
        this(world, historyIds, entityId, beforeRadius, afterRadius, 0f, 0f, false);
    }

    public EditLightRadiusCommand(World world, HistoryIdRegistry historyIds, int entityId, float beforeRadius,
                                  float afterRadius, float beforeRotationRad, float afterRotationRad) {
        this(world, historyIds, entityId, beforeRadius, afterRadius, beforeRotationRad, afterRotationRad, true);
    }

    private EditLightRadiusCommand(World world, HistoryIdRegistry historyIds, int entityId, float beforeRadius,
                                   float afterRadius, float beforeRotationRad, float afterRotationRad, boolean rotate) {
        this.world = world;
        this.historyIds = historyIds;
        this.beforeGeometry = Geometry.capture(world, entityId);
        this.beforeRadius = beforeRadius;
        this.afterRadius = beforeRadius == afterRadius ? beforeRadius : clamp(afterRadius);
        this.beforeRotationRad = beforeRotationRad;
        this.afterRotationRad = afterRotationRad;
        this.editRotation = rotate;
        this.historyId = isNoop() ? -1 : historyIds.ensureForEntity(entityId);
        this.dirty = world.getSystem(DirtyTrackerSystem.class);
    }

    @Override
    public String label() {
        return "Edit Light Radius";
    }

    @Override
    public boolean isNoop() {
        if (Float.compare(beforeRadius, afterRadius) != 0) return false;
        return !editRotation || Float.compare(beforeRotationRad, afterRotationRad) == 0;
    }

    @Override
    public void undo() {
        apply(beforeRadius, beforeRotationRad);
    }

    @Override
    public void redo() {
        apply(afterRadius, afterRotationRad);
    }

    private void apply(float radius, float rotationRad) {
        int entityId = historyIds.entityOfHistoryId(historyId);
        if (entityId < 0 || !world.getEntityManager().isActive(entityId)) return;

        boolean editedConeRotation = applyLightOverlayValues(
                world,
                entityId,
                radius,
                rotationRad,
                editRotation,
                dirty
        );
        if (radius == beforeRadius) {
            beforeGeometry.restore(world, entityId);
        }
        if (editedConeRotation) {
            EventFlow.i().publish(new EventFlow.EntityChanged(entityId, TransformOp.ROTATE, sourceTag));
        }
        EventFlow.i().publish(new EventFlow.EntityChanged(entityId, TransformOp.SCALE, sourceTag));
    }

    public static float clamp(float radius) {
        return Math.max(MIN_RADIUS, radius);
    }

    public static boolean applyLightOverlayValues(World world,
                                                  int entityId,
                                                  float radius,
                                                  float rotationRad,
                                                  boolean editRotation,
                                                  DirtyTrackerSystem dirty) {
        return LightMutationSupport.applyRadiusAndOptionalRotation(
                world,
                entityId,
                radius,
                rotationRad,
                editRotation,
                dirty
        );
    }
}
