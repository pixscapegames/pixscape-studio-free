package games.pixscape.studio.history.commands;

import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.initializer.LayerInitializer;
import games.pixscape.studio.service.LayerService;

import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

public final class CreateLayerCommand implements Command {

    private final LayerService layerService;
    private final int insertionIndex;
    private final LayerInitializer initializer;
    private final HistoryIdRegistry historyIds;
    private long historyId = -1L;
    private final IntConsumer onLayerSelected;
    private final long undoSelectionHistoryId;
    private final IntSupplier activeLayer;

    private LayerService.LayerSnapshot snapshot;

    public CreateLayerCommand(LayerService layerService,
                              int insertionIndex,
                              String name,
                              IntConsumer onLayerSelected) {
        this(layerService, insertionIndex, name, -1, onLayerSelected);
    }

    public CreateLayerCommand(LayerService layerService,
                              int insertionIndex,
                              String name,
                              int undoSelectionLayerEntityId,
                              IntConsumer onLayerSelected) {
        this(layerService, insertionIndex, name, undoSelectionLayerEntityId, onLayerSelected, null);
    }

    public CreateLayerCommand(LayerService layerService, int insertionIndex, String name,
                              int undoSelectionLayerEntityId, IntConsumer onLayerSelected, IntSupplier activeLayer) {
        this.activeLayer = activeLayer;
        this.layerService = layerService;
        this.insertionIndex = insertionIndex;
        this.onLayerSelected = onLayerSelected;
        this.historyIds = layerService.historyIds();
        this.undoSelectionHistoryId =
                layerService.indexOfLayerEntity(undoSelectionLayerEntityId) >= 0
                        ? historyIds.ensureForEntity(undoSelectionLayerEntityId)
                        : -1L;
        String effectiveName = (name != null && !name.isBlank()) ? name : "New Layer";
        this.initializer = new LayerInitializer(layerService.getWorld())
                .configureNewLayer(effectiveName, insertionIndex);
    }

    @Override
    public String label() {
        return "Create Layer";
    }

    @Override
    public void redo() {
        int layerEntityId;
        if (snapshot != null) {
            layerEntityId = layerService.insertLayerSnapshot(snapshot.index(), snapshot);
            historyId = snapshot.layerHistoryId();
            snapshot = null;
        } else {
            layerEntityId = layerService.insertLayerAt(insertionIndex, initializer);
            if (historyId <= 0L) {
                historyId = historyIds.ensureForEntity(layerEntityId);
            } else {
                historyIds.bind(layerEntityId, historyId);
            }
        }

        if (onLayerSelected != null) {
            onLayerSelected.accept(layerEntityId);
        }
    }

    @Override
    public void undo() {
        int entityId = historyIds.entityOfHistoryId(historyId);
        if (entityId == -1) {
            return;
        }

        int index = layerService.indexOfLayerEntity(entityId);
        if (index == -1) {
            return;
        }

        snapshot = layerService.snapshotLayer(index);
        layerService.removeLayerSnapshot(snapshot);

        // An intervening activation is not a document edit. Preserve that choice on undo.
        if (onLayerSelected != null && (activeLayer == null || activeLayer.getAsInt() == entityId)) {
            int previousSelection = undoSelectionHistoryId > 0L
                    ? historyIds.entityOfHistoryId(undoSelectionHistoryId)
                    : -1;
            if (layerService.indexOfLayerEntity(previousSelection) >= 0) {
                onLayerSelected.accept(previousSelection);
            } else {
                int fallbackIndex = Math.min(index, layerService.count() - 1);
                int fallbackEntity = fallbackIndex >= 0
                        ? layerService.getLayerEntity(fallbackIndex)
                        : -1;
                onLayerSelected.accept(fallbackEntity);
            }
        }
    }

}
