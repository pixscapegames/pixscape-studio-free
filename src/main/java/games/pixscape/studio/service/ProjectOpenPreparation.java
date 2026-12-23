package games.pixscape.studio.service;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.TileAnimationsMetaDatabase;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.io.TileAnimationsIO;
import games.pixscape.runtime.helper.RuntimeFs;

import java.util.concurrent.CancellationException;

/** Request-owned CPU data. Never touches the active World, UI or project singleton. */
final class ProjectOpenPreparation implements AutoCloseable {
    final SceneService.OpenProjectContext context;
    final AssetMetaDatabase assets;
    final TileAnimationsMetaDatabase animations;
    final FileHandle sceneFile;
    PreparedAtlasPublication atlas;
    PreparedAtlasPublication.Uploaded uploaded;

    private ProjectOpenPreparation(SceneService.OpenProjectContext context, AssetMetaDatabase assets,
                                   TileAnimationsMetaDatabase animations, FileHandle sceneFile) {
        this.context = context;
        this.assets = assets;
        this.animations = animations;
        this.sceneFile = sceneFile;
    }

    static ProjectOpenPreparation read(FileHandle file, long generation, SaveProgressRunner.ProgressHandle progress) {
        var context = SceneService.loadOpenContextOrThrow(file);
        String title = context.config().projectTitle + "\n";
        progress.update(.05f, title + "Loading asset registry...");
        AssetMetaDatabase assets;
        try (var timing = StartupDiagnostics.measure("read-assets")) {
            assets = AssetMetaDatabase.load(context.assetsMetaFile());
        }
        var animations = TileAnimationsIO.load(context.projectDir().child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON));
        progress.update(.1f, title + "Reading scene...");
        var meta = context.config().getCurrentSceneMeta();
        FileHandle source = context.projectDir().child(StudioFs.DIR_SCENES).child(meta.getFile());
        String serialized = source.readString("UTF-8");
        // The Runtime loader retains its validation/deserialization contract on the render thread.
        FileHandle scene = new FileHandle(source.file()) {
            @Override
            public String readString(String charset) {
                return serialized;
            }
        };
        var result = new ProjectOpenPreparation(context, assets, animations, scene);
        try {
            String tag = context.config().canonicalSceneTagCurrent();
            boolean normals = meta.lightingEnabled && meta.useNormalMaps;
            FileHandle atlas = context.projectDir().child(StudioFs.DIR_ATLASES).child(tag + ".atlas");
            if (atlas.exists()) {
                try (var timing = StartupDiagnostics.measure("prepare-atlas-worker")) {
                    result.atlas = PreparedAtlasPublication.prepare(tag, generation, atlas, normals, (done, total) -> {
                        if (Thread.currentThread().isInterrupted()) {
                            throw new CancellationException("Project opening cancelled");
                        }
                        progress.update(.15f + .45f * done / Math.max(1, total),
                                title + (normals ? "Preparing textures and normal maps (" : "Preparing textures (")
                                        + done + "/" + total + ")...");
                    });
                }
            }
            if (StartupDiagnostics.enabled() && result.atlas != null) {
                System.out.println("PROJECT prepared-native-bytes " + result.atlas.byteSize());
            }
            return result;
        } catch (RuntimeException | Error failure) {
            result.close();
            throw failure;
        }
    }

    @Override
    public void close() {
        if (atlas != null) {
            atlas.close();
            atlas = null;
        }
        if (uploaded != null) {
            uploaded.close();
            uploaded = null;
        }
    }
}
