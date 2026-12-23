package games.pixscape.studio.service.asset;

import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.TileAnimationProjectDefData;
import games.pixscape.studio.asset.TileAnimationsMetaDatabase;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class TiledAnimationImportSupport {

    private TiledAnimationImportSupport() {
    }

    public static Map<Integer, Integer> importTileAnimations(AssetMetaDatabase assetDb,
                                                             TileAnimationsMetaDatabase tileAnimationsDb,
                                                             String tilesetName,
                                                             List<TsxTilesetDescriptor.TileAnimation> animations,
                                                             Map<Integer, Integer> tileAssetIdsByLocalTileId) {
        return importTileAnimations(assetDb, tileAnimationsDb, tilesetName, animations, tileAssetIdsByLocalTileId, false);
    }

    /** Map insertion never updates project definitions, including definitions edited in Studio. */
    public static Map<Integer, Integer> importTileAnimations(AssetMetaDatabase assetDb,
            TileAnimationsMetaDatabase tileAnimationsDb, String tilesetName,
            List<TsxTilesetDescriptor.TileAnimation> animations,
            Map<Integer, Integer> tileAssetIdsByLocalTileId, boolean preserveExisting) {
        Map<Integer, Integer> animationIdsByBaseLocalTileId = new LinkedHashMap<>();
        if (assetDb == null || tileAnimationsDb == null || animations == null || animations.isEmpty()) {
            return animationIdsByBaseLocalTileId;
        }
        if (tileAnimationsDb.animations == null) {
            tileAnimationsDb.animations = new com.badlogic.gdx.utils.Array<>();
        }

        var byBase = new HashMap<Integer, TileAnimationProjectDefData>();
        var ambiguous = new HashSet<Integer>();
        var names = new HashSet<String>();
        for (var existing : tileAnimationsDb.animations) {
            if (existing != null) {
                if (existing.name != null) {
                    names.add(existing.name.toLowerCase(Locale.ROOT));
                }
                if (byBase.putIfAbsent(existing.baseTileAssetId, existing) != null) {
                    ambiguous.add(existing.baseTileAssetId);
                }
            }
        }
        for (TsxTilesetDescriptor.TileAnimation animation : animations) {
            if (animation == null || animation.frames() == null || animation.frames().isEmpty()) {
                continue;
            }

            Integer baseTileAssetId = tileAssetIdsByLocalTileId != null
                    ? tileAssetIdsByLocalTileId.get(animation.baseLocalTileId())
                    : null;
            if (baseTileAssetId == null || baseTileAssetId <= 0) {
                throw new IllegalStateException(
                        "Missing imported tile asset for animated base tile " + animation.baseLocalTileId()
                );
            }

            int[] frameAssetIds = new int[animation.frames().size()];
            int[] frameDurationsMs = new int[animation.frames().size()];
            for (int i = 0; i < animation.frames().size(); i++) {
                TsxTilesetDescriptor.Frame frame = animation.frames().get(i);
                Integer frameAssetId = tileAssetIdsByLocalTileId != null
                        ? tileAssetIdsByLocalTileId.get(frame.localTileId())
                        : null;
                if (frameAssetId == null || frameAssetId <= 0) {
                    throw new IllegalStateException(
                            "Missing imported tile asset for animation frame tile " + frame.localTileId()
                    );
                }
                if (frame.durationMs() <= 0) {
                    throw new IllegalStateException("Tile animation frame duration must be > 0 ms.");
                }
                frameAssetIds[i] = frameAssetId;
                frameDurationsMs[i] = frame.durationMs();
            }

            String desiredName = animationName(tilesetName, animation.baseLocalTileId());
            TileAnimationProjectDefData def = byBase.get(baseTileAssetId);
            if (preserveExisting && def != null) {
                if (ambiguous.contains(baseTileAssetId) || !Arrays.equals(def.frameAssetIds, frameAssetIds)
                        || !Arrays.equals(def.frameDurationsMs, frameDurationsMs)) {
                    throw new IllegalArgumentException("Incompatible Tiled animation for " + desiredName);
                }
                animationIdsByBaseLocalTileId.put(animation.baseLocalTileId(), def.id);
                continue;
            }
            if (!preserveExisting) {
                def = findByName(tileAnimationsDb, desiredName);
            }
            if (def == null) {
                def = new TileAnimationProjectDefData();
                def.id = assetDb.allocateNextId();
                tileAnimationsDb.animations.add(def);
            }
            if (preserveExisting) {
                byBase.put(baseTileAssetId, def);
                String name = desiredName;
                for (int suffix = 2; !names.add(name.toLowerCase(Locale.ROOT)); suffix++) {
                    name = desiredName + " " + suffix;
                }
                def.name = name;
            } else {
                def.name = uniqueName(tileAnimationsDb, desiredName, def);
            }
            def.frameAssetIds = frameAssetIds;
            def.baseTileAssetId = tileAssetIdsByLocalTileId.get(animation.baseLocalTileId());
            def.frameDurationsMs = frameDurationsMs;

            animationIdsByBaseLocalTileId.put(animation.baseLocalTileId(), def.id);
        }

        return animationIdsByBaseLocalTileId;
    }

    private static TileAnimationProjectDefData findByName(TileAnimationsMetaDatabase db, String name) {
        if (db == null || db.animations == null || name == null || name.isBlank()) {
            return null;
        }
        for (TileAnimationProjectDefData def : db.animations) {
            if (def != null && def.name != null && name.equalsIgnoreCase(def.name)) {
                return def;
            }
        }
        return null;
    }

    private static String animationName(String tilesetName, int baseLocalTileId) {
        String base = tilesetName != null && !tilesetName.isBlank()
                ? tilesetName.trim()
                : "tileset";
        return base + "_anim_" + baseLocalTileId;
    }

    private static String uniqueName(TileAnimationsMetaDatabase db,
                                     String desired,
                                     TileAnimationProjectDefData self) {
        String base = desired != null && !desired.isBlank() ? desired.trim() : "tiled_animation";
        String candidate = base;
        int suffix = 2;
        while (containsName(db, candidate, self)) {
            candidate = base + " " + suffix++;
        }
        return candidate;
    }

    private static boolean containsName(TileAnimationsMetaDatabase db,
                                        String name,
                                        TileAnimationProjectDefData self) {
        if (db == null || db.animations == null || name == null) {
            return false;
        }
        for (TileAnimationProjectDefData def : db.animations) {
            if (def == null || def == self || def.name == null) continue;
            if (name.equalsIgnoreCase(def.name)) {
                return true;
            }
        }
        return false;
    }
}
