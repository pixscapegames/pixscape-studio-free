package games.pixscape.studio.service.property;

import com.artemis.World;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.DimensionsComponent;
import games.pixscape.runtime.component.TextureRegionComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.spatial.ActorSpatialRectangleData;
import games.pixscape.runtime.spatial.ActorSpatialRectangles;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.component.LayerMetaComponent;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.commands.EditActorSpatialRectangleCommand;
import games.pixscape.studio.history.commands.EditSpatialFootprintCommand.Snapshot;
import games.pixscape.studio.history.commands.EditSpatialFootprintCommand;
import games.pixscape.studio.service.LayerService;
import games.pixscape.studio.service.SpatialActorShapeSupport;

/** The coordinate system and exact/fallback provenance of one occurrence, independent of its numbers. */
public record SpatialActorProperties(int ownerStable, int asset, String clip, float width, float height,
                                     boolean exact, int referenceAsset, String referenceClip) {
    public static final String FOOTPRINT = "spatial.footprint";
    public static final String VISUAL = "spatial.visual";
    public static final String ALTITUDE = FOOTPRINT + ".altitude";
    public static final String RADIUS = FOOTPRINT + ".radius";
    public static final String OFFSET_X = FOOTPRINT + ".offsetX";
    public static final String OFFSET_Y = FOOTPRINT + ".offsetY";
    public static final String WIDTH = VISUAL + ".width";
    public static final String HEIGHT = VISUAL + ".height";
    public static final String X = VISUAL + ".x";
    public static final String Y = VISUAL + ".y";
    public static final String PIVOT_X = VISUAL + ".pivotX";
    public static final String PIVOT_Y = VISUAL + ".pivotY";

    public static int owner(World world, int id) {
        int owner = SpatialActorShapeSupport.owner(world, id);
        return owner >= 0 && world.getMapper(TransformComponent.class).has(id)
                && TiledEntityRole.of(world, id) == TiledEntityRole.NONE
                && world.getEntityManager().isActive(owner)
                && world.getMapper(SpatialFootprintComponent.class).has(owner) ? owner : -1;
    }

    public static boolean writable(World world, LayerService layers, int id) {
        if (layers.documentType() == EditorDocumentType.GAME_OBJECT) {
            return true;
        }
        if (!layers.admitsSpatialActor(id)) {
            return false;
        }
        int layer = layers.getLayerEntity(layers.getPublishedEffectiveLayerIndex(id));
        var meta = layer < 0 ? null : world.getMapper(LayerMetaComponent.class).getSafe(layer, null);
        return meta == null || !meta.locked;
    }

    public static int asset(World world, int id) {
        var source = world.getMapper(AssetRefComponent.class).getSafe(id, null);
        return source == null ? 0 : source.assetId;
    }

    public static String clip(World world, int id) {
        var animation = world.getMapper(AnimationComponent.class).getSafe(id, null);
        return animation == null ? null : animation.currentClip;
    }

    private static ActorSpatialRectangles table(World world, int id) {
        var representation = world.getMapper(SpatialRepresentationComponent.class).getSafe(id, null);
        return representation == null ? null : representation.rectangles;
    }

    public static SpatialActorProperties capture(World world, IdentityRegistry identities, int id) {
        int parent = owner(world, id);
        int stable = parent < 0 ? -1 : identities.getStableId(parent);
        if (stable <= 0 || identities.findByStableId(stable) != parent) {
            return null;
        }
        var size = world.getMapper(DimensionsComponent.class).getSafe(id, null);
        var table = table(world, id);
        int asset = asset(world, id);
        String clip = clip(world, id);
        return new SpatialActorProperties(stable, asset, clip, size == null ? 0 : size.width, size == null ? 0 : size.height,
                table != null && table.get(asset, clip) != null, table == null ? 0 : table.referenceAssetId,
                table == null ? null : table.referenceClip);
    }

    /** Compare a bound Inspector to its source without creating a snapshot on every frame. */
    boolean sameRepresentation(World world, int id) {
        var size = world.getMapper(DimensionsComponent.class).getSafe(id, null);
        var table = table(world, id);
        return asset == asset(world, id) && java.util.Objects.equals(clip, clip(world, id))
                && Float.compare(width, size == null ? 0 : size.width) == 0
                && Float.compare(height, size == null ? 0 : size.height) == 0
                && exact == (table != null && table.get(asset, clip) != null)
                && referenceAsset == (table == null ? 0 : table.referenceAssetId)
                && java.util.Objects.equals(referenceClip, table == null ? null : table.referenceClip);
    }

    /** Borrowed effective data. A reference clip is never edited on behalf of another clip. */
    public static ActorSpatialRectangleData visual(World world, int id) {
        return visual(world, id, table(world, id));
    }

    public static ActorSpatialRectangleData visual(World world, int id, ActorSpatialRectangles table) {
        var size = world.getMapper(DimensionsComponent.class).getSafe(id, null);
        if (table == null || size == null || !(size.width > 0 && size.height > 0)
                || !Float.isFinite(size.width) || !Float.isFinite(size.height)
                || !world.getMapper(TextureRegionComponent.class).has(id)) {
            return null;
        }
        int asset = asset(world, id);
        String clip = clip(world, id);
        if (world.getMapper(AnimationComponent.class).has(id) && (asset <= 0 || clip == null || clip.isEmpty())) {
            return null;
        }
        return table.resolve(asset, clip);
    }

    public static boolean positive(String key) {
        return RADIUS.equals(key) || WIDTH.equals(key) || HEIGHT.equals(key);
    }

    public static float footprint(SpatialFootprintComponent value, String key) {
        return switch (key) {
            case ALTITUDE -> value.altitude;
            case RADIUS -> value.radiusPx;
            case OFFSET_X -> value.localOffsetXPx;
            case OFFSET_Y -> value.localOffsetYPx;
            default -> throw new IllegalArgumentException(key);
        };
    }

    static Snapshot change(Snapshot value, String key, float number) {
        return switch (key) {
            case ALTITUDE -> value.withAltitude(number);
            case RADIUS -> value.withRadius(number);
            case OFFSET_X -> value.withOffsetX(number);
            case OFFSET_Y -> value.withOffsetY(number);
            default -> throw new IllegalArgumentException(key);
        };
    }

    private static float unit(DimensionsComponent size, String key) {
        return switch (key) {
            case WIDTH, X -> size.width;
            case HEIGHT, Y -> size.height;
            default -> 1f;
        };
    }

    public static float pixels(ActorSpatialRectangleData rectangle, DimensionsComponent size, String key) {
        float nativeValue = switch (key) {
            case WIDTH -> rectangle.width;
            case HEIGHT -> rectangle.height;
            case X -> rectangle.x;
            case Y -> rectangle.y;
            case PIVOT_X -> rectangle.pivotX;
            case PIVOT_Y -> rectangle.pivotY;
            default -> throw new IllegalArgumentException(key);
        };
        float value = nativeValue * unit(size, key);
        return nativeValue != 0 && value == 0 ? Float.NaN : value;
    }

    static boolean change(ActorSpatialRectangleData next, DimensionsComponent size, String key, float pixels) {
        float value = pixels / unit(size, key);
        float roundTrip = value * unit(size, key);
        if (!Float.isFinite(value) || pixels != 0 && (value == 0 || roundTrip == 0) || !Float.isFinite(roundTrip)) {
            return false;
        }
        switch (key) {
            case WIDTH -> next.width = value;
            case HEIGHT -> next.height = value;
            case X -> next.x = value;
            case Y -> next.y = value;
            case PIVOT_X -> next.pivotX = value;
            case PIVOT_Y -> next.pivotY = value;
            default -> throw new IllegalArgumentException(key);
        }
        return true;
    }

    /** Both the Inspector and a completed gesture enter here with the original model restored. */
    static EditSpatialFootprintCommand footprintCommand(World world, HistoryIdRegistry ids, int id, Snapshot next) {
        var before = Snapshot.capture(world.getMapper(SpatialFootprintComponent.class).get(id));
        if (before.equals(next)) {
            return null;
        }
        if (!Float.isFinite(next.altitude()) || !Float.isFinite(next.offsetX()) || !Float.isFinite(next.offsetY())
                || !Float.isFinite(next.radius()) || next.radius() <= 0) {
            throw new IllegalArgumentException("Invalid footprint");
        }
        return new EditSpatialFootprintCommand(world, ids, id, before, next);
    }

    static EditActorSpatialRectangleCommand visualCommand(World world, HistoryIdRegistry ids, int id,
                                                          ActorSpatialRectangleData next) {
        next.validate();
        var current = visual(world, id);
        if (current == null) {
            throw new IllegalArgumentException("Missing spatial visual");
        }
        if (current.same(next)) {
            return null;
        }
        return new EditActorSpatialRectangleCommand(world, ids, id, asset(world, id), clip(world, id), next);
    }
}
