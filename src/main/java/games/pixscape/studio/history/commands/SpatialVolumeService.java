package games.pixscape.studio.history.commands;

import com.artemis.World;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.studio.service.spatial.SpatialTileSelectionService;
import games.pixscape.studio.service.spatial.SpatialWallAttachments;
import games.pixscape.studio.service.spatial.SpatialWallEditSession;
import games.pixscape.studio.service.spatial.SpatialWallThicknessInheritance;

/** Cold, side-effect-free authoring shared by the Inspector and editor clients. */
public final class SpatialVolumeService {
    private SpatialVolumeService() {}

    public static final class Patch {
        public String name;
        public Float x, y, width, depth, altitude, height;
        public Boolean actorOccluder, lightOccluder, shadowCaster, shadeUnlitFaces, particleOccluder;
    }

    public static boolean hasCollision(World world, int layer, int id) {
        var shapes = world.getMapper(PhysicsShapesComponent.class).getSafe(layer, null);
        return SpatialBlockCommandSupport.indexOfLinkedPhysicsShape(shapes, id) >= 0;
    }

    public static SpatialVolumeChange prepareDelete(World world, int layer, int id, Float scale) {
        if (hasCollision(world, layer, id)) {
            throw new IllegalArgumentException("The selected volume owns a linked physics collision.");
        }
        var change = SpatialVolumeChange.delete(world, layer, id);
        change.validate(world, layer, scale);
        return change;
    }

    public static SpatialVolumeChange prepareCreate(World world, int layer,
                                                     SpatialTileSelectionService.NormalizedSelection range,
                                                     SpatialWallAttachments.Axis axis, Float scale) {
        if (!range.isValid()) {
            throw new IllegalArgumentException("Expected a filled rectangle of occupied cells.");
        }
        var tiles = world.getMapper(TiledLayerComponent.class).get(layer);
        var candidate = SpatialTileSelectionService.fromOccupiedRect(tiles.data, range.minGx, range.minGy,
                range.maxGxExclusive - 1, range.maxGyExclusive - 1, tiles.defaultTileAltitude, tiles.defaultTileHeight);
        var inherited = SpatialWallThicknessInheritance.apply(candidate, SpatialBlockCommandSupport.get(world, layer), axis);
        if (!inherited.valid) {
            throw new IllegalArgumentException(inherited.error);
        }
        var change = SpatialVolumeChange.add(world, layer, inherited.wall);
        change.validate(world, layer, scale);
        return change;
    }

    public static SpatialVolumeChange prepareUpdate(World world, int layer, int id, Patch patch, Float scale) {
        var current = SpatialBlockCommandSupport.get(world, layer);
        var wall = SpatialBlockCommandSupport.find(current, id);
        if (wall == null) {
            throw new IllegalArgumentException("Unknown volume.");
        }
        var candidate = wall.copy();
        if (patch.x != null || patch.y != null || patch.width != null || patch.depth != null) {
            float right = (patch.x == null ? wall.x : patch.x) + (patch.width == null ? wall.width : patch.width);
            float top = (patch.y == null ? wall.y : patch.y) + (patch.depth == null ? wall.depth : patch.depth);
            if (!Float.isFinite(right) || !Float.isFinite(top)) {
                throw new IllegalArgumentException("Invalid volume extents.");
            }
            var tiled = world.getMapper(TiledLayerComponent.class).getSafe(layer, null);
            var session = new SpatialWallEditSession();
            try {
                if (tiled == null || !session.begin(layer, id, current, tiled.data)
                        || !session.updateProperty(patch.x, patch.y, patch.width, patch.depth)) {
                    throw new IllegalArgumentException(session.rejectionReason() == null
                            ? "Invalid volume footprint." : session.rejectionReason());
                }
                candidate = session.candidate().copy();
            } finally {
                session.cancel();
            }
        }
        if (patch.name != null) {
            candidate.name = patch.name.isBlank() ? null : patch.name;
        }
        if (patch.altitude != null) {
            candidate.altitude = patch.altitude;
        }
        if (patch.height != null) {
            candidate.height = patch.height;
        }
        if (patch.actorOccluder != null) {
            candidate.actorOccluder = patch.actorOccluder;
        }
        if (patch.lightOccluder != null) {
            candidate.lightOccluder = patch.lightOccluder;
        }
        if (patch.shadowCaster != null) {
            candidate.shadowCaster = patch.shadowCaster;
        }
        if (patch.shadeUnlitFaces != null) {
            candidate.shadeUnlitFaces = patch.shadeUnlitFaces;
        }
        if (patch.particleOccluder != null) {
            candidate.particleOccluder = patch.particleOccluder;
        }
        if (!Float.isFinite(candidate.height + candidate.altitude)) {
            throw new IllegalArgumentException("Invalid vertical extent.");
        }
        var change = SpatialVolumeChange.edit(world, layer, id, candidate);
        change.validate(world, layer, scale);
        return change;
    }
}
