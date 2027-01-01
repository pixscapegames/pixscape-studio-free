package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.helper.RenderRebindHelper;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.ui.main.WorldCanvas;

import java.util.Set;

public final class SceneAtlasLoaderService {
    private SceneAtlasLoaderService() {
    }

    public static void packSceneAtlas(ProjectConfig cfg,
                                      String canonicalTag,
                                      FileHandle projectDir,
                                      SceneAtlasInputService inputs) {
        FileHandle atlasesRoot = projectDir.child(StudioFs.DIR_ATLASES);
        atlasesRoot.mkdirs();

        AtlasStudioService.repackImportedScenes(cfg, projectDir, Set.of(canonicalTag), () -> {},
                inputs, ignored -> {}, Runnable::run);
    }

    static WorldAtlasPacker.Result pack(SceneAtlasInputService.InputRequest request,
                                              FileHandle output, AtlasPackProgress progress) {
        var previous = request.accepted() == null ? null : request.accepted().plan();
        var result = AtlasPackingService.packScene(request.project(), request.sources(), output,
                request.tag(), progress, previous, request.changed());
        return SceneAtlasCoverage.validate(request, result);
    }

    /**
     * Loads the scene atlas into AtlasService (load-only + rebind).
     * <p>
     * This method does not pack and does not clear the global registry.
     */
    public static void loadSceneAtlas(ProjectConfig cfg,
                                      String canonicalTag,
                                      FileHandle projectDir,
                                      WorldCanvas canvas) {
        long diagnosticStarted = games.pixscape.studio.service.StartupDiagnostics.start();

        FileHandle atlasesDir = projectDir.child(StudioFs.DIR_ATLASES);
        FileHandle atlasFile = atlasesDir.child(StudioFs.withExt(canonicalTag, StudioFs.EXT_ATLAS));

        AtlasStudioService atlasRuntimeService = canvas.getAtlasService();

        // 1) Atlas file must be already packed by caller.
        if (!atlasFile.exists()) {
            String msg = "loadSceneAtlas: atlas missing for tag '" + canonicalTag
                    + "' at " + atlasFile.path() + ", skip load.";
            Gdx.app.log("SceneAtlasLoader", msg);
            EventFlow.i().publish(new EventFlow.LogMessage(msg));
            return;
        }

        // 2) Load
        atlasRuntimeService.load(canonicalTag, atlasFile);

        // 3) Rebind after atlas is ready
        RenderRebindHelper.rebindAfterAtlasChange(
                canvas,
                canonicalTag,
                canvas.getAssetVisualResolver(),
                "scene-atlas-loaded"
        );
        games.pixscape.studio.service.StartupDiagnostics.record("load-atlas", diagnosticStarted);

    }

}
