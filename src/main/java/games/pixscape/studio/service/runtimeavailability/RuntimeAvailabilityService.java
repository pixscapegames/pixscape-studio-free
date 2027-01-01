package games.pixscape.studio.service.runtimeavailability;

import games.pixscape.runtime.gameobject.GameObjectAssetId;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.configuration.SceneRuntimeAvailabilityData;
import games.pixscape.studio.io.StudioFs;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class RuntimeAvailabilityService {

    public SceneRuntimeAvailabilityData data(SceneMeta scene) {
        if (scene == null) {
            return new SceneRuntimeAvailabilityData();
        }
        if (scene.runtimeAvailability == null) {
            scene.runtimeAvailability = new SceneRuntimeAvailabilityData();
        }
        ensureLists(scene.runtimeAvailability);
        return scene.runtimeAvailability;
    }

    public List<String> listGameObjectIds(SceneMeta scene) {
        return Collections.unmodifiableList(data(scene).gameObjectIds);
    }

    public List<Integer> listSpriteAssetIds(SceneMeta scene) {
        return Collections.unmodifiableList(data(scene).spriteAssetIds);
    }

    public List<Integer> listAnimationAssetIds(SceneMeta scene) {
        return Collections.unmodifiableList(data(scene).animationAssetIds);
    }

    public List<String> listParticleEffectPaths(SceneMeta scene) {
        return Collections.unmodifiableList(data(scene).particleEffectPaths);
    }

    public List<Integer> listTiledAnimationIds(SceneMeta scene) {
        return Collections.unmodifiableList(data(scene).tiledAnimationIds);
    }

    public List<Integer> listTiledTileAssetIds(SceneMeta scene) {
        return Collections.unmodifiableList(data(scene).tiledTileAssetIds);
    }

    public boolean addGameObject(SceneMeta scene, String gameObjectId) {
        String normalized = normalizeGameObjectId(gameObjectId);
        if (normalized == null) return false;

        ArrayList<String> list = data(scene).gameObjectIds;
        if (list.contains(normalized)) return false;
        list.add(normalized);
        list.sort(String::compareToIgnoreCase);
        return true;
    }

    public boolean addSprite(SceneMeta scene, int assetId) {
        return addInt(data(scene).spriteAssetIds, assetId);
    }

    public boolean removeSprite(SceneMeta scene, int assetId) {
        return removeInt(data(scene).spriteAssetIds, assetId);
    }

    public boolean addAnimation(SceneMeta scene, int assetId) {
        return addInt(data(scene).animationAssetIds, assetId);
    }

    public boolean removeAnimation(SceneMeta scene, int assetId) {
        return removeInt(data(scene).animationAssetIds, assetId);
    }

    public boolean addParticle(SceneMeta scene, String effectPath) {
        String normalized = normalizeParticleEffectPath(effectPath);
        if (normalized == null) return false;

        ArrayList<String> list = data(scene).particleEffectPaths;
        if (list.contains(normalized)) return false;
        list.add(normalized);
        list.sort(String::compareToIgnoreCase);
        return true;
    }

    public boolean removeParticle(SceneMeta scene, String effectPath) {
        String normalized = normalizeParticleEffectPath(effectPath);
        return normalized != null && data(scene).particleEffectPaths.remove(normalized);
    }

    public boolean removeGameObject(SceneMeta scene, String gameObjectId) {
        String normalized = normalizeGameObjectId(gameObjectId);
        return normalized != null && data(scene).gameObjectIds.remove(normalized);
    }

    public boolean addTiledAnimation(SceneMeta scene, int tileAnimationId) {
        return addInt(data(scene).tiledAnimationIds, tileAnimationId);
    }

    public boolean removeTiledAnimation(SceneMeta scene, int tileAnimationId) {
        return removeInt(data(scene).tiledAnimationIds, tileAnimationId);
    }

    public boolean addTiledTile(SceneMeta scene, int tileAssetId) {
        return addInt(data(scene).tiledTileAssetIds, tileAssetId);
    }

    public boolean removeTiledTile(SceneMeta scene, int tileAssetId) {
        return removeInt(data(scene).tiledTileAssetIds, tileAssetId);
    }

    public SceneMeta draft(SceneMeta scene) {
        var previous = scene.runtimeAvailability;
        if (previous == null) {
            return new SceneMeta(scene.getName(), scene.getFile());
        }
        var draft = new SceneMeta(scene.getName(), scene.getFile());
        var next = draft.runtimeAvailability;
        next.spriteAssetIds.addAll(previous.spriteAssetIds);
        next.animationAssetIds.addAll(previous.animationAssetIds);
        next.particleEffectPaths.addAll(previous.particleEffectPaths);
        next.gameObjectIds.addAll(previous.gameObjectIds);
        next.tiledTileAssetIds.addAll(previous.tiledTileAssetIds);
        next.tiledAnimationIds.addAll(previous.tiledAnimationIds);
        return draft;
    }

    public boolean removeDeletedAssets(SceneMeta scene, Iterable<AssetMeta> assets) {
        boolean changed = false;
        for (AssetMeta meta : assets) {
            changed |= switch (meta.type()) {
                case IMAGE -> removeSprite(scene, meta.id());
                case ANIMATION -> removeAnimation(scene, meta.id());
                case PARTICLE -> removeDeletedParticle(scene, meta.sourceRelPath());
                case TILE -> removeTiledTile(scene, meta.id()) | removeSprite(scene, meta.id());
                case TILESET, FONT, SKIN -> false;
            };
        }
        return changed;
    }

    public boolean removeDeletedTileset(SceneMeta scene, AssetMetaDatabase db, int tilesetId) {
        java.util.function.Predicate<Integer> inSet = id ->
                id != null && db.findById(id) instanceof TileAssetMeta tile && tile.tilesetId == tilesetId;
        var declarations = data(scene);
        boolean changed = declarations.tiledTileAssetIds.removeIf(inSet);
        return declarations.spriteAssetIds.removeIf(inSet) || changed;
    }

    private boolean removeDeletedParticle(SceneMeta scene, String sourceRelPath) {
        boolean changed = removeParticle(scene, sourceRelPath);
        changed |= removeParticle(scene, particleRuntimePath(sourceRelPath));
        return changed;
    }

    private static String particleRuntimePath(String sourceRelPath) {
        if (sourceRelPath == null) return null;

        String normalized = sourceRelPath.trim().replace('\\', '/');
        String prefix = StudioFs.DIR_ORIG_EFFECTS + "/";
        if (normalized.startsWith(prefix)) {
            return normalized.substring(prefix.length());
        }
        return normalized;
    }

    public boolean containsGameObject(SceneMeta scene, String gameObjectId) {
        String normalized = normalizeGameObjectId(gameObjectId);
        return normalized != null && data(scene).gameObjectIds.contains(normalized);
    }

    public boolean containsSprite(SceneMeta scene, int assetId) {
        return data(scene).spriteAssetIds.contains(assetId);
    }

    public boolean containsAnimation(SceneMeta scene, int assetId) {
        return data(scene).animationAssetIds.contains(assetId);
    }

    public boolean containsParticle(SceneMeta scene, String effectPath) {
        String normalized = normalizeParticleEffectPath(effectPath);
        return normalized != null && data(scene).particleEffectPaths.contains(normalized);
    }

    public boolean containsTiledAnimation(SceneMeta scene, int tileAnimationId) {
        return data(scene).tiledAnimationIds.contains(tileAnimationId);
    }

    private static boolean addInt(ArrayList<Integer> list, int value) {
        if (value <= 0 || list == null || list.contains(value)) return false;
        list.add(value);
        list.sort(Integer::compareTo);
        return true;
    }

    private static boolean removeInt(ArrayList<Integer> list, int value) {
        return value > 0 && list != null && list.remove(Integer.valueOf(value));
    }

    private static String normalizeGameObjectId(String gameObjectId) {
        if (gameObjectId == null) return null;
        if (gameObjectId.trim().isEmpty()) return null;
        return GameObjectAssetId.normalize(gameObjectId);
    }

    private static String normalizeParticleEffectPath(String effectPath) {
        if (effectPath == null) return null;
        String normalized = effectPath.trim().replace('\\', '/');
        return normalized.isEmpty() ? null : normalized;
    }

    private static void ensureLists(SceneRuntimeAvailabilityData data) {
        if (data.spriteAssetIds == null) data.spriteAssetIds = new ArrayList<>();
        if (data.animationAssetIds == null) data.animationAssetIds = new ArrayList<>();
        if (data.particleEffectPaths == null) data.particleEffectPaths = new ArrayList<>();
        if (data.gameObjectIds == null) data.gameObjectIds = new ArrayList<>();
        if (data.tiledTileAssetIds == null) data.tiledTileAssetIds = new ArrayList<>();
        if (data.tiledAnimationIds == null) data.tiledAnimationIds = new ArrayList<>();
    }
}
