package games.pixscape.studio.history.commands;

import com.badlogic.gdx.utils.IntArray;
import games.pixscape.studio.configuration.SceneRuntimeAvailabilityData;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.SelectionService.SelectionSource;
import games.pixscape.studio.service.atlas.AtlasStudioService;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService.PreparedCreation;
import games.pixscape.studio.service.runtimeavailability.RuntimeAvailabilityService;

import java.util.HashSet;
import java.util.List;

/** Only the scene insertion is undoable. Imported catalog assets remain project resources. */
public final class ImportTmxMapCommand implements Command {
    private final SceneEditorContext owner;
    private final PreparedCreation graph;
    private final AtlasStudioService atlas;
    private final long[] selection;
    private final SceneRuntimeAvailabilityData requested;
    private final SceneRuntimeAvailabilityData added = new SceneRuntimeAvailabilityData();

    public ImportTmxMapCommand(SceneEditorContext owner, PreparedCreation graph,
                               SceneRuntimeAvailabilityData requested, AtlasStudioService atlas) {
        this.owner = owner;
        this.graph = graph;
        this.requested = requested;
        this.atlas = atlas;
        var selected = owner.selectionService().getSelectionSnapshot();
        selection = new long[selected.size];
        for (int i = 0; i < selected.size; i++) {
            selection[i] = owner.historyManager().historyIds().ensureForEntity(selected.get(i));
        }
    }

    @Override
    public String label() {
        return graph.command().label();
    }

    @Override
    public void redo() {
        var data = new RuntimeAvailabilityService().data(owner.sceneMeta());
        graph.command().redo();
        try {
            merge(data.spriteAssetIds, requested.spriteAssetIds, added.spriteAssetIds);
            merge(data.tiledTileAssetIds, requested.tiledTileAssetIds, added.tiledTileAssetIds);
            merge(data.tiledAnimationIds, requested.tiledAnimationIds, added.tiledAnimationIds);
            owner.selectionService().selectOnly(graph.result().createdRootIds().first(), SelectionSource.TREE);
            owner.queueGraphVisuals().addAll(graph.result().createdIds());
        } catch (RuntimeException | Error failure) {
            graph.command().undo();
            restore(data);
            throw failure;
        }
    }

    private static void merge(List<Integer> target, List<Integer> requested, List<Integer> added) {
        added.clear();
        var existing = new HashSet<>(target);
        for (int id : requested) {
            if (existing.add(id)) {
                target.add(id);
                added.add(id);
            }
        }
        if (!added.isEmpty()) {
            target.sort(Integer::compareTo);
        }
    }

    @Override
    public void undo() {
        graph.command().undo();
        restore(owner.sceneMeta().runtimeAvailability);
        // A published atlas remains usable across Undo/Redo. Save and Preview reconcile
        // removals. Only an unpublished generation can still resurrect stale inputs.
        if ((!added.spriteAssetIds.isEmpty() || !added.tiledTileAssetIds.isEmpty()
                || !added.tiledAnimationIds.isEmpty()) && atlas.cancelPendingPack(owner)) {
            owner.queueGraphVisuals();
        }
    }

    private void restore(SceneRuntimeAvailabilityData data) {
        data.spriteAssetIds.removeAll(new HashSet<>(added.spriteAssetIds));
        data.tiledTileAssetIds.removeAll(new HashSet<>(added.tiledTileAssetIds));
        data.tiledAnimationIds.removeAll(new HashSet<>(added.tiledAnimationIds));
        var previous = new IntArray(selection.length);
        for (long id : selection) {
            int entity = owner.historyManager().historyIds().entityOfHistoryId(id);
            if (entity >= 0) {
                previous.add(entity);
            }
        }
        owner.selectionService().replaceSelection(previous, SelectionSource.TREE);
    }
}
