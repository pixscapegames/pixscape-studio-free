package games.pixscape.studio.history.commands;

import com.artemis.World;
import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.tiled.TileChunk;
import games.pixscape.runtime.tiled.animation.TileAnimationLookup;
import games.pixscape.runtime.tiled.animation.TileAnimationStateSupport;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.helper.TiledSparseStorageHelper;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.service.SceneService;
import games.pixscape.studio.service.tiled.TileCatalogEditRejectedException;
import games.pixscape.studio.service.tiled.TiledMutationPlan;
import games.pixscape.studio.service.tiled.TiledMutationRejectedException;
import games.pixscape.studio.service.tiled.TiledSpatialMutationPlanner;

/**
 * One complete canonical tiled gesture; neither redo nor undo assumes prior map mutation.
 */
public final class TiledBrushCommand implements Command, OutcomeAwareCommand {
    private final World world;
    private final HistoryIdRegistry historyIds;
    private final SceneService sceneService;
    private final long layerHistoryId;
    private final TiledMutationPlan plan;
    private final TiledSpatialMutationPlanner planner;

    public TiledBrushCommand(World world, SceneService sceneService, HistoryIdRegistry historyIds,
                             long layerHistoryId, TiledMutationPlan plan,
                             TiledSpatialMutationPlanner planner) {
        this.world = world;
        this.sceneService = sceneService;
        this.historyIds = historyIds;
        this.layerHistoryId = layerHistoryId;
        this.plan = plan;
        this.planner = planner;
    }

    @Override
    public String label() {
        return "Brush Tiles";
    }

    @Override
    public CommandOutcome executeOutcome() {
        apply(true, false);
        return CommandOutcome.APPLIED;
    }

    @Override
    public CommandOutcome redoOutcome() {
        redo();
        return CommandOutcome.APPLIED;
    }

    @Override
    public CommandOutcome undoOutcome() {
        undo();
        return CommandOutcome.APPLIED;
    }

    @Override
    public void redo() {
        apply(true, true);
    }

    @Override
    public void undo() {
        apply(false, true);
    }

    private void apply(boolean after, boolean replay) {
        int entityId = historyIds.entityOfHistoryId(layerHistoryId);
        if (entityId == -1) throw new IllegalStateException("Tiled brush layer no longer exists.");
        TiledLayerComponent comp = world.getMapper(TiledLayerComponent.class).getSafe(entityId, null);
        if (comp == null || comp.data == null) {
            throw new IllegalStateException("Tiled brush layer has no map data.");
        }
        ProjectConfig cfg = ProjectConfig.getInstance();
        String sceneTag = cfg != null ? cfg.canonicalSceneTagCurrent() : null;
        IntSet uniqueAssetIds = null;
        if (sceneTag != null && sceneService != null) {
            uniqueAssetIds = collectTileIds(after, replay);
        }
        SpatialBlocksComponent blocks = world.getMapper(SpatialBlocksComponent.class).getSafe(entityId, null);
        TiledSpatialMutationPlanner.Result result =
                planner.validateAndCommit(entityId, comp.data, blocks, plan, after, comp.lightingDescriptions,
                        () -> EditTileLightingDescriptionsCommand.validate(world, comp, blocks, comp.lightingDescriptions));
        if (!result.accepted()) throw new TiledMutationRejectedException(result.rejection());

        TileAnimationLookup lookup = sceneService != null ? sceneService.getTileAnimationRegistry() : null;
        for (int i = 0; i < plan.size(); i++) {
            int gx = plan.gx(i);
            int gy = plan.gy(i);
            int assetId = plan.assetId(i, after);
            byte flags = plan.flags(i, after);
            TiledSparseStorageHelper.setTile(comp, gx, gy, assetId, flags);
            if (lookup != null) {
                int cx = gx / comp.data.chunkSize;
                int cy = gy / comp.data.chunkSize;
                TileChunk chunk = comp.data.getChunk(cx, cy);
                if (chunk != null) {
                    int lx = gx - cx * comp.data.chunkSize;
                    int ly = gy - cy * comp.data.chunkSize;
                    TileAnimationStateSupport.syncWorldCell(chunk, lx, ly, lookup);
                }
            }
        }
        if (sceneService != null) {
            sceneService.requestTiledFallbackValidation();
        }
        if (uniqueAssetIds != null) {
            boolean atlasInputChanged = false;
            IntSet.IntSetIterator it = uniqueAssetIds.iterator();
            while (it.hasNext) {
                if (sceneService.ensureSceneAtlasInputHasAsset(sceneTag, it.next())) atlasInputChanged = true;
            }
            if (atlasInputChanged) sceneService.requestAsyncPack(sceneTag);
        }
    }

    // A separate catalog history may have removed a tile since the gesture was recorded.
    // Validate the atlas input IDs before the planner writes any cell.
    private IntSet collectTileIds(boolean after, boolean replay) {
        var ids = new IntSet();
        var catalog = sceneService.activeAssetMetaDatabase();
        for (int i = 0; i < plan.size(); i++) {
            int id = plan.assetId(i, after);
            if (id > 0 && ids.add(id) && replay
                    && !(catalog != null && catalog.findById(id) instanceof TileAssetMeta)
                    && sceneService.findTileAnimationProjectDef(id) == null) {
                throw new TileCatalogEditRejectedException("Cannot restore tile " + id
                        + ". Restore the missing tile or animation and try again.");
            }
        }
        return ids;
    }
}
