package games.pixscape.studio.service.spatial;

import com.artemis.World;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.AddSpatialBlockCommand;
import games.pixscape.studio.history.commands.SpatialVolumeService;

/**
 * Production selection-to-command path shared by pointer release and editor operations.
 */
public final class SpatialWallCreationService {
    private SpatialWallCreationService() {
    }

    public static boolean executeSelectedRectangle(World world,
                                                   HistoryManager history,
                                                   SpatialBlockSelectionService blockSelection,
                                                   SpatialTileSelectionService tileSelection) {
        if (world == null || history == null || tileSelection == null || !tileSelection.hasSelection()) return false;
        try {
            int layerEntityId = tileSelection.getMapEntityId();
            TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).getSafe(layerEntityId, null);
            if (tiled == null || tiled.data == null) return false;
            AddSpatialBlockCommand command;
            try {
                var plan = SpatialVolumeService.prepareCreate(world, layerEntityId, tileSelection.normalize(tiled.data),
                        tileSelection.gestureAxis(), null);
                command = new AddSpatialBlockCommand(world, history.historyIds(), blockSelection, layerEntityId, plan, null);
            } catch (IllegalArgumentException invalid) {
                return false;
            }
            history.execute(command);
            return history.undoHead() == command;
        } finally {
            tileSelection.clear();
        }
    }
}
