package games.pixscape.studio.automation;

import com.artemis.Aspect;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.TiledMapComponent;
import games.pixscape.runtime.component.TiledMapLayerComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.service.SpatialScenePolicy;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.component.LayerMetaComponent;
import games.pixscape.studio.scene.SceneEditorContext;

/** Borrowed only for one Studio-thread read. Never rebuild a stale grid or hierarchy here. */
record TiledTarget(int entity, int map, int layer, TiledLayerComponent tiles, SpatialBlocksComponent blocks,
                   boolean locked, boolean visible) {
    static TiledTarget resolve(SceneEditorContext context, int id) {
        var world = context.world();
        var ids = context.identityRegistry();
        var kind = world.getMapper(TiledMapLayerComponent.class).getSafe(id, null);
        var tiles = world.getMapper(TiledLayerComponent.class).getSafe(id, null);
        var members = world.getMapper(GameObjectMemberComponent.class);
        var member = members.getSafe(id, null);
        int root = member == null ? -1 : ids.findByStableId(member.parentStableId);
        var map = root < 0 ? null : world.getMapper(TiledMapComponent.class).getSafe(root, null);
        if (kind == null || kind.kind != TiledMapLayerComponent.Kind.TILE || tiles == null
                || TiledEntityRole.of(world, id) != TiledEntityRole.TILE_LAYER || map == null
                || members.has(root) || world.getMapper(TiledMapLayerComponent.class).has(root)
                || !world.getEntityManager().isActive(root) || ids.getStableId(root) != member.parentStableId) {
            throw new IllegalArgumentException("Expected a tile layer of an attached Tiled map.");
        }
        map.validate();
        var transforms = world.getMapper(TransformComponent.class);
        var local = transforms.getSafe(id, null);
        var parent = transforms.getSafe(root, null);
        var index = world.getMapper(EntityIndexComponent.class).getSafe(root, null);
        var layers = context.layerService();
        int layer = index == null ? -1 : layers.getLayerEntity(index.layerIndex);
        var data = tiles.data;
        var hierarchy = world.getSystem(GameObjectHierarchySystem.class);
        if (layer < 0 || local == null || parent == null || hierarchy == null || data == null
                || data.isAtomicMutationOpen() || context.spatialBlockSelectionService().wallEditSession().isActive()
                || !world.getAspectSubscriptionManager().get(Aspect.all(TiledLayerComponent.class))
                .getActiveEntityIds().get(id)) {
            throw new IllegalStateException("Waiting for Tiled publication.");
        }
        var topology = hierarchy.topologyForRemoval();
        if (id >= topology.getEntityCapacity() || topology.parentEntityId[id] != root
                || layers.getPublishedEffectiveLayerIndex(id) != index.layerIndex
                || !hierarchy.worldTransforms().isResolved(id)
                || !Float.isFinite(data.originX) || !Float.isFinite(data.originY)
                || local.x != tiles.originX || local.y != tiles.originY
                || parent.x + local.x != data.originX || parent.y + local.y != data.originY
                || data.originX != hierarchy.worldTransforms().x[id] || data.originY != hierarchy.worldTransforms().y[id]
                || map.projection != tiles.projection || map.projection != data.projection
                || map.tileWidth != tiles.tileWidth || map.tileHeight != tiles.tileHeight
                || data.tileWidth != map.tileWidth || data.tileHeight != map.tileHeight
                || tiles.mapWidthCells != data.mapWidth || tiles.mapHeightCells != data.mapHeight
                || data.mapWidth <= 0 || data.mapHeight <= 0 || data.chunkSize <= 0 || tiles.chunkSize != data.chunkSize
                || tiles.spatialEnabled != data.spatialEnabled || !Float.isFinite(data.defaultTileAltitude)
                || !Float.isFinite(data.defaultTileHeight) || tiles.defaultTileAltitude != data.defaultTileAltitude
                || tiles.defaultTileHeight != data.defaultTileHeight) {
            throw new IllegalStateException("Waiting for a consistent tile layer.");
        }
        TiledEntityRole.requireTransform(world, root, parent);
        TiledEntityRole.requireTransform(world, id, local);
        var meta = world.getMapper(LayerMetaComponent.class).getSafe(layer, null);
        return new TiledTarget(id, root, layer, tiles, world.getMapper(SpatialBlocksComponent.class).getSafe(id, null),
                meta != null && meta.locked, layers.isPublishedContentVisible(id) && layers.isTiledEditorVisible(id));
    }

    /** Cold scene-wide admission diagnostic, only when the Runtime denies activation. */
    int conflictingMap(SceneEditorContext context) {
        var world = context.world();
        var all = world.getAspectSubscriptionManager().get(Aspect.all(TiledLayerComponent.class)).getEntities();
        var members = world.getMapper(GameObjectMemberComponent.class);
        for (int i = 0; i < all.size(); i++) {
            int id = all.get(i);
            if (SpatialScenePolicy.enabled(world.getMapper(TiledLayerComponent.class).getSafe(id, null))) {
                var member = members.getSafe(id, null);
                int parent = member == null ? -1 : context.identityRegistry().findByStableId(member.parentStableId);
                if (parent >= 0 && parent != map && world.getMapper(TiledMapComponent.class).has(parent)) {
                    return parent;
                }
            }
        }
        return -1;
    }
}
