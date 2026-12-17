package games.pixscape.studio.history.commands;

import com.artemis.World;
import games.pixscape.runtime.component.SurfaceLightingComponent;
import games.pixscape.runtime.component.light.ConeLightComponent;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.render.GeometryDirty;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;

/**
 * One authored lighting property, with stable history identity and optional-component restoration.
 */
public final class EditLightingCommand implements Command, PreExecutionNoopCommand {
    public enum Property {
        HEIGHT, INTENSITY, INCLINATION, QUALITY, RESOLUTION, ALTITUDE, ANCHOR_U, ANCHOR_V,
        DIRECTION_X, DIRECTION_Y, RECEIVE, CAST, ALPHA_THRESHOLD
    }

    private final World world;
    private final HistoryIdRegistry ids;
    private final long historyId;
    private final Property property;
    private final float before, after;
    private final boolean hadSurface;
    private final int tag = EventFlow.tag(this);

    public EditLightingCommand(World world, HistoryIdRegistry ids, int entity, Property property, float after) {
        this.world = world;
        this.ids = ids;
        this.property = property;
        this.before = read(world, entity, property);
        this.after = after;
        hadSurface = world.getMapper(SurfaceLightingComponent.class).has(entity);
        if (!Float.isFinite(after)) {
            throw new IllegalArgumentException("Lighting values must be finite");
        }
        if (property == Property.INTENSITY && after < 0)
            throw new IllegalArgumentException("Light intensity must be nonnegative");
        if (property == Property.INCLINATION && (!world.getMapper(ConeLightComponent.class).has(entity)
                || after < ConeLightComponent.MIN_INCLINATION_DEG || after > ConeLightComponent.MAX_INCLINATION_DEG))
            throw new IllegalArgumentException("Cone inclination must be within -90..90 degrees");
        if (property == Property.QUALITY && (after != 0 && after != 1 && after != 2))
            throw new IllegalArgumentException("Unknown shadow quality");
        if (property == Property.RESOLUTION && after != 256 && after != 512 && after != 1024)
            throw new IllegalArgumentException("Unsupported shadow resolution");
        if ((property == Property.ANCHOR_U || property == Property.ANCHOR_V || property == Property.ALPHA_THRESHOLD) && (after < 0 || after > 1))
            throw new IllegalArgumentException("Anchor and alpha threshold must be in 0..1");
        if (property == Property.DIRECTION_X && Math.abs(after - read(world, entity, Property.DIRECTION_Y)) < .000001f
                || property == Property.DIRECTION_Y && Math.abs(read(world, entity, Property.DIRECTION_X) - after) < .000001f)
            throw new IllegalArgumentException("Sheet direction projects to zero width");
        requireAltitudeTarget(entity);
        this.historyId = isNoop() ? -1 : ids.ensureForEntity(entity);
    }

    private void requireAltitudeTarget(int entity) {
        if (property == Property.ALTITUDE && (!EditLightingSurfaceCommand.supportsSelection(world, entity)
                || SpatialActorAdmission.authoredOwner(world, entity) >= 0)) {
            throw new IllegalArgumentException("Lighting altitude requires a non-Spatial Sprite or Ground image or animation.");
        }
    }

    @Override
    public String label() {
        return "Edit lighting";
    }

    @Override
    public boolean isNoop() {
        return before == after;
    }

    @Override
    public void redo() {
        apply(after, false);
    }

    @Override
    public void undo() {
        apply(before, true);
    }

    private void apply(float value, boolean undo) {
        if (isNoop()) {
            return;
        }
        int e = ids.entityOfHistoryId(historyId);
        if (e < 0 || !world.getEntityManager().isActive(e)) {
            return;
        }
        requireAltitudeTarget(e);
        PointLightComponent p = world.getMapper(PointLightComponent.class).getSafe(e, null);
        ConeLightComponent c = world.getMapper(ConeLightComponent.class).getSafe(e, null);
        if (property == Property.HEIGHT) {
            if (p != null) p.height = value;
            if (c != null) c.height = value;
        } else if (property == Property.INTENSITY) {
            if (p != null) p.intensity = value;
            if (c != null) c.intensity = value;
        } else if (property == Property.INCLINATION) {
            if (c != null) c.inclinationDeg = value;
        } else if (property == Property.QUALITY) {
            if (p != null) p.shadowQuality = (int) value;
            if (c != null) c.shadowQuality = (int) value;
        } else if (property == Property.RESOLUTION) {
            if (p != null) p.shadowResolution = (int) value;
            if (c != null) c.shadowResolution = (int) value;
        } else if (undo && !hadSurface) {
            world.getMapper(SurfaceLightingComponent.class).remove(e);
        } else {
            var mapper = world.getMapper(SurfaceLightingComponent.class);
            var current = mapper.getSafe(e, null);
            SurfaceLightingComponent s = current == null ? new SurfaceLightingComponent() : current.copy();
            switch (property) {
                case ALTITUDE:
                    s.altitude = value;
                    break;
                case ANCHOR_U:
                    s.anchorU = value;
                    break;
                case ANCHOR_V:
                    s.anchorV = value;
                    break;
                case DIRECTION_X:
                    s.directionX = value;
                    break;
                case DIRECTION_Y:
                    s.directionY = value;
                    break;
                case RECEIVE:
                    s.receiveLight = value != 0;
                    break;
                case CAST:
                    s.shadowCaster = value != 0;
                    break;
                case ALPHA_THRESHOLD:
                    s.alphaThreshold = value;
                    break;
                default:
                    throw new IllegalStateException("Unsupported lighting property");
            }
            String error = s.incompatibility(SpatialActorAdmission.authoredOwner(world, e));
            if (error != null) {
                throw new IllegalArgumentException(error);
            }
            mapper.create(e).set(s);
        }
        changed(world, e, tag);
    }

    static void changed(World world, int e, int tag) {
        DirtyTrackerSystem dirty = world.getSystem(DirtyTrackerSystem.class);
        if (dirty != null) {
            dirty.geometry(e, GeometryDirty.ALL);
            dirty.material(e);
        }
        EventFlow.i().publish(new EventFlow.EntityChanged(e, TransformOp.SCALE, tag));
    }

    public static float read(World world, int e, Property property) {
        PointLightComponent p = world.getMapper(PointLightComponent.class).getSafe(e, null);
        ConeLightComponent c = world.getMapper(ConeLightComponent.class).getSafe(e, null);
        if (property == Property.HEIGHT) return p != null ? p.height : c != null ? c.height : 128;
        if (property == Property.INTENSITY) return p != null ? p.intensity : c != null ? c.intensity : 0;
        if (property == Property.INCLINATION) return c != null ? c.inclinationDeg : 0;
        if (property == Property.QUALITY) return p != null ? p.shadowQuality : c != null ? c.shadowQuality : 1;
        if (property == Property.RESOLUTION)
            return p != null ? p.shadowResolution : c != null ? c.shadowResolution : 512;
        SurfaceLightingComponent s = world.getMapper(SurfaceLightingComponent.class).getSafe(e, null);
        switch (property) {
            case ALTITUDE:
                return s == null ? 0 : s.altitude;
            case ANCHOR_U:
                return s == null ? .5f : s.anchorU;
            case ANCHOR_V:
                return s == null ? 0 : s.anchorV;
            case DIRECTION_X:
                return s == null ? 1 : s.directionX;
            case DIRECTION_Y:
                return s == null ? -1 : s.directionY;
            case RECEIVE:
                return s == null || s.receiveLight ? 1 : 0;
            case CAST:
                return s != null && s.shadowCaster ? 1 : 0;
            case ALPHA_THRESHOLD:
                return s == null ? .5f : s.alphaThreshold;
            default:
                throw new IllegalArgumentException("Unsupported lighting property");
        }
    }

    /**
     * Transient gizmo preview; completion restores the initial value before executing one command.
     */
    public static void previewLightValue(World world, int entity, Property property, float value) {
        if (!Float.isFinite(value) || property != Property.HEIGHT && property != Property.INTENSITY && property != Property.INCLINATION)
            throw new IllegalArgumentException("Expected a finite light gizmo value");
        if (property == Property.INTENSITY) value = Math.max(0f, value);
        if (read(world, entity, property) == value) return;
        PointLightComponent p = world.getMapper(PointLightComponent.class).getSafe(entity, null);
        ConeLightComponent c = world.getMapper(ConeLightComponent.class).getSafe(entity, null);
        if (property == Property.INCLINATION && (c == null || value < ConeLightComponent.MIN_INCLINATION_DEG || value > ConeLightComponent.MAX_INCLINATION_DEG))
            throw new IllegalArgumentException("Cone inclination must be within -90..90 degrees");
        if (property == Property.HEIGHT) {
            if (p != null) p.height = value;
            if (c != null) c.height = value;
        } else if (property == Property.INCLINATION) c.inclinationDeg = value;
        else {
            if (p != null) p.intensity = value;
            if (c != null) c.intensity = value;
        }
        DirtyTrackerSystem dirty = world.getSystem(DirtyTrackerSystem.class);
        if (dirty != null) {
            dirty.geometry(entity, GeometryDirty.ALL);
            dirty.color(entity);
            dirty.material(entity);
        }
        EventFlow.i().publish(new EventFlow.EntityChanged(entity, TransformOp.SCALE, EventFlow.tag(EditLightingCommand.class)));
    }
}
