package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.GdxRuntimeException;
import com.badlogic.gdx.utils.IntMap;
import com.badlogic.gdx.utils.IntSet;
import com.badlogic.gdx.utils.JsonValue;
import games.pixscape.studio.asset.*;
import games.pixscape.studio.configuration.SceneRuntimeAvailabilityData;
import games.pixscape.studio.io.TileAnimationsIO;
import games.pixscape.studio.io.TiledLayerTileIds;

import java.util.function.Consumer;

/** Internal scene collector. Only cell values can denote either a tile or an animation. */
public final class TiledSceneDependencies {
    private final String scene;
    private final IntMap<TileAnimationProjectDefData> definitions;
    private final AssetMetaDatabase catalog;
    private final IntSet tiles = new IntSet();
    private final IntSet animations = new IntSet();
    private final IntMap<String> origins = new IntMap<>();
    private boolean tileObjects;

    public TiledSceneDependencies(String scene, IntMap<TileAnimationProjectDefData> definitions,
                                  AssetMetaDatabase catalog) {
        this.scene = "Scene '" + scene + "'";
        this.definitions = definitions;
        this.catalog = catalog;
    }

    public static IntMap<TileAnimationProjectDefData> index(TileAnimationsMetaDatabase db) {
        IntMap<TileAnimationProjectDefData> result = new IntMap<>();
        if (db != null && db.animations != null) {
            for (var def : db.animations) {
                if (def != null && result.put(def.id, def) != null) {
                    throw new GdxRuntimeException("Duplicate tile animation ID " + def.id);
                }
            }
        }
        return result;
    }

    public IntSet tiles() {
        return tiles;
    }

    public IntSet animations() {
        return animations;
    }

    public boolean hasTileObjects() {
        return tileObjects;
    }

    public void validateRegions(FileHandle project, IntSet packed) {
        for (var it = tiles.iterator(); it.hasNext; ) {
            int id = it.next();
            TileAssetMeta tile = (TileAssetMeta) catalog.findById(id);
            String path = tile.sourceRelPath();
            FileHandle source = path == null ? null : project.child(path);
            if (source == null || !source.exists() || source.length() == 0) {
                throw new GdxRuntimeException(origins.get(id) + " missing source for tile ID " + id + " at " + path);
            }
            if (!packed.contains(id) && !SceneAtlasCoverage.isFullyTransparent(source)) {
                throw new GdxRuntimeException(origins.get(id) + " missing atlas region for tile ID " + id);
            }
        }
    }

    public void collect(JsonValue root, Consumer<JsonValue> visitComponents) {
        // Resolve entity references first to retain their context even when a cell shares the ID.
        JsonValue entities = root.get("entities");
        for (JsonValue node = entities == null ? null : entities.child; node != null; node = node.next) {
            JsonValue components = node.get("components");
            if (components == null) continue;
            String entity = node.name;
            JsonValue animation = components.get("TiledAnimationComponent");
            if (animation != null) {
                entityAnimation(animation.getInt("animationId", -1), entity);
            }
            JsonValue ref = components.get("AssetRefComponent");
            if (ref != null && catalog != null) {
                int id = ref.getInt("assetId", -1);
                AssetMeta asset = catalog.findById(id);
                if (asset instanceof TileAssetMeta) {
                    tileObjects = true;
                    tile(id, scene + " entity " + entity);
                } else if (animation != null || (id > 0 && asset == null)) {
                    throw new GdxRuntimeException(scene + " entity " + entity + " has invalid asset ID " + id);
                }
            }
            if (visitComponents != null) visitComponents.accept(components);
        }
        TiledLayerTileIds.forEach(root, this::cell);
    }

    void cell(int id) {
        if (id <= 0) return;
        if (definitions.containsKey(id)) {
            animation(id, scene);
        } else {
            tile(id, scene);
        }
    }

    void entityAnimation(int id, String entity) {
        tileObjects = true;
        animation(id, scene + " entity " + entity);
    }

    public void availability(SceneRuntimeAvailabilityData data) {
        if (data == null) return;
        if (data.tiledTileAssetIds != null) {
            for (Integer id : data.tiledTileAssetIds) {
                if (id != null && id > 0) tile(id, scene);
            }
        }
        if (data.tiledAnimationIds != null) {
            for (Integer id : data.tiledAnimationIds) {
                if (id != null && id > 0) animation(id, scene);
            }
        }
    }

    private void animation(int id, String source) {
        if (!animations.add(id)) return;
        TileAnimationProjectDefData def = definitions.get(id);
        String origin = source + " tile animation ID " + id;
        if (!TileAnimationsIO.isExportable(def)) {
            throw new GdxRuntimeException(origin + " has a missing or incomplete definition.");
        }
        // Older cell animations can have frames without a separate base.
        if (def.baseTileAssetId > 0) tile(def.baseTileAssetId, origin);
        for (int frame : def.frameAssetIds) {
            tile(frame, origin);
        }
    }

    private void tile(int id, String source) {
        if (!tiles.add(id) || catalog == null) return;
        AssetMeta asset = catalog.findById(id);
        if (!(asset instanceof TileAssetMeta tile)) {
            String reason = asset == null ? "which is missing from the asset catalog"
                    : "which has type " + asset.type() + " in the asset catalog";
            throw new GdxRuntimeException(source + " references tile ID " + id + ", " + reason + ".");
        }
        if (!(catalog.findById(tile.tilesetId) instanceof TilesetAssetMeta)) {
            throw new GdxRuntimeException(source + " references tile ID " + id
                    + " with invalid tileset ID " + tile.tilesetId);
        }
        origins.put(id, source);
    }
}
