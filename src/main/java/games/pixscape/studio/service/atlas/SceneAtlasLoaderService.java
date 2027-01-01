package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.helper.InternalAssets;
import games.pixscape.studio.helper.RenderRebindHelper;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.ui.main.WorldCanvas;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public final class SceneAtlasLoaderService {
    private static final ConcurrentMap<String, Object> SCENE_PACK_LOCKS = new ConcurrentHashMap<>();

    private SceneAtlasLoaderService() {
    }

    public static final class InputsChangedDuringPackException extends IllegalStateException {
        public InputsChangedDuringPackException(String sceneTag) {
            super("Scene atlas inputs changed during pack: " + sceneTag);
        }
    }

    /**
     * Packs the scene atlas.
     */
    public static void packSceneAtlas(ProjectConfig cfg,
                                      String canonicalTag,
                                      FileHandle projectDir,
                                      SceneAtlasInputService inputs) {
        FileHandle atlasesRoot = projectDir.child(StudioFs.DIR_ATLASES);
        atlasesRoot.mkdirs();

        AtlasStudioService.repackImportedScenes(cfg, projectDir, Set.of(canonicalTag), () -> {}, () -> {},
                inputs, ignored -> {});
    }

    public static void packSceneAtlas(ProjectConfig cfg, String tag, FileHandle project) {
        packSceneAtlas(cfg, tag, project, new SceneAtlasInputService());
    }

    public static SceneAtlasCoverage.Validation packSceneAtlasToDirectory(ProjectConfig cfg,
                                                                          String canonicalTag,
                                                                          FileHandle projectDir,
                                                                          FileHandle outputDir) {
        return packSceneAtlasToDirectory(cfg, canonicalTag, projectDir, outputDir, null);
    }

    static SceneAtlasCoverage.Validation packSceneAtlasToDirectory(ProjectConfig cfg, String canonicalTag,
            FileHandle projectDir, FileHandle outputDir, SceneAtlasInputService inputs) {
        // Publication supplies a canonical tag even if another scene uses it as a display name.
        if (inputs == null && cfg != null && canonicalTag != null && cfg.getSceneMeta(canonicalTag) != null) {
            String remapped = cfg.canonicalSceneTag(canonicalTag);
            if (remapped != null && !remapped.equals(canonicalTag)) {
                canonicalTag = remapped;
            }
        }

        String lockKey = projectDir.path() + "::" + canonicalTag;
        Object lock = SCENE_PACK_LOCKS.computeIfAbsent(lockKey, ignored -> new Object());

        synchronized (lock) {
            FileHandle atlasesRoot = projectDir.child(StudioFs.DIR_ATLASES);
            FileHandle inputDir = atlasesRoot.child(StudioFs.DIR_INPUT).child(canonicalTag);
            inputDir.mkdirs();
            outputDir.mkdirs();

            FileHandle internalDir = inputDir.child("__pixscape_internal__");
            FileHandle whitePixel = internalDir.child(InternalAssets.WHITE_PIXEL_FILE);
            if (!whitePixel.exists()) {
                InternalAssets.copyWhitePixelTo(whitePixel);
            }

            var request = inputs == null ? null : inputs.capture(projectDir, canonicalTag);
            var validation = pack(inputDir, canonicalTag, outputDir, null, request,
                    request == null ? Set.of() : request.changed());
            Gdx.app.log("SceneAtlasLoader", "Scene atlas packed: scene=" + canonicalTag);
            return validation;
        }
    }

    static SceneAtlasCoverage.Validation packWithInputSnapshot(FileHandle inputDir, FileHandle atlasFile,
            String sceneTag, java.util.function.Function<SceneAtlasCoverage.InputSnapshot, WorldAtlasPacker.Result> pack) {
        var before = SceneAtlasCoverage.snapshot(inputDir);
        var result = pack.apply(before);
        if (!before.sameFiles(SceneAtlasCoverage.snapshot(inputDir))) {
            throw new InputsChangedDuringPackException(sceneTag);
        }
        var checked = SceneAtlasCoverage.validate(before, atlasFile);
        return new SceneAtlasCoverage.Validation(before, checked.atlas(), checked.pages(), result);
    }

    /** Only the deferred frames overlay new pixels. Copying the other inputs is not an edit. */
    static SceneAtlasCoverage.Validation packPreparedInputs(SceneAtlasInputService.PreparedInputs inputs,
                                                            FileHandle output, AtlasPackProgress progress) {
        var changed = new HashSet<>(inputs.request.changed());
        for (var animation : inputs.sources) {
            for (var frame : animation.files()) {
                changed.add(Path.of(frame.relativePath()));
            }
        }
        return pack(inputs.candidate, inputs.request.tag(), output, progress, inputs.request, changed);
    }

    private static SceneAtlasCoverage.Validation pack(FileHandle input, String tag, FileHandle output,
            AtlasPackProgress progress, SceneAtlasInputService.InputRequest request, Set<Path> changed) {
        if (request != null && request.needsSync()) {
            throw new IllegalStateException("Save scene " + tag + " to synchronize interrupted WORLD inputs.");
        }
        var previous = request == null || request.accepted() == null ? null : request.accepted().plan();
        return packWithInputSnapshot(input, output.child(tag + ".atlas"), tag,
                snapshot -> AtlasPackingService.packScene(snapshot, output, tag, progress, previous, changed));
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

        // 0) Ensures the internal PNG is present in input/<scene>/__pixscape_internal__/
        // (even if not packed yet)
        FileHandle inputDir = atlasesDir.child(StudioFs.DIR_INPUT).child(canonicalTag);
        FileHandle internalDir = inputDir.child("__pixscape_internal__");
        FileHandle whitePixel = internalDir.child(InternalAssets.WHITE_PIXEL_FILE);
        if (!whitePixel.exists()) {
            InternalAssets.copyWhitePixelTo(whitePixel);
        }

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
