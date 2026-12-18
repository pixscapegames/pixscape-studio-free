package games.pixscape.studio.service;

import com.artemis.World;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.studio.component.LayerMetaComponent;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.ui.main.StudioApplicationAdapter;

/** Captured before opening the file chooser. A layer slot or a recycled ECS ID is insufficient. */
public record TmxDestination(ProjectConfig project, String directory, String file, SceneEditorDocument owner,
                             SceneMeta scene, String tag, long generation, int attachment, World world,
                             int layerEntity, int layerStableId, int layerIndex, long layerRevision, String layerName) {
    static TmxDestination capture(StudioApplicationAdapter app) {
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg.projectDirectoryPath == null || cfg.projectDirectoryPath.isBlank()
                || cfg.projectFileName == null || cfg.projectFileName.isBlank()
                || !(app.getEditorDocumentManager().activeDocument() instanceof SceneEditorDocument owner)
                || owner.isClosed() || owner.context() != app.getCanvas().getAttachedSceneContext()
                || !owner.context().isActive() || owner.context().sceneMeta() != cfg.getCurrentSceneMeta()
                || !app.getCanvas().getStudioEditingModeService().allowsWorldEditingActions()) {
            throw new IllegalStateException("Open a scene and select an editable layer to import a Tiled map.");
        }
        var context = owner.context();
        World world = context.world();
        int entity = context.selectionService().getActivelayerId();
        var layer = entity >= 0 && world.getEntityManager().isActive(entity)
                ? world.getMapper(LayerComponent.class).getSafe(entity, null) : null;
        if (layer == null || layer.layerIndex < 0 || context.layerService().getLayerEntity(layer.layerIndex) != entity
                || context.identityRegistry().getStableId(entity) <= 0) {
            throw new IllegalStateException("Select an existing scene layer to import a Tiled map.");
        }
        var meta = world.getMapper(LayerMetaComponent.class).getSafe(entity, null);
        if (meta != null && meta.locked) {
            throw new IllegalStateException("The selected layer is locked. Choose an unlocked layer.");
        }
        return new TmxDestination(cfg, cfg.projectDirectoryPath, cfg.projectFileName, owner, context.sceneMeta(),
                context.sceneIdentity(), context.generation(), context.attachCount(), world, entity,
                context.identityRegistry().getStableId(entity), layer.layerIndex,
                context.selectionService().activeLayerRevision(), context.layerService().getName(entity));
    }

    void validate(StudioApplicationAdapter app) {
        if (!equals(capture(app))) {
            throw new IllegalStateException("The import destination changed. Select the destination again.");
        }
    }
}
