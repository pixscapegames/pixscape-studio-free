package games.pixscape.studio.ui.main;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.GdxRuntimeException;
import com.badlogic.gdx.utils.Json;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.RuntimeDelivery;
import games.pixscape.studio.configuration.RuntimeExport;
import games.pixscape.studio.document.ContextEditorDocument;
import games.pixscape.studio.document.GameObjectEditorDocument;
import games.pixscape.studio.document.HudScreenEditorDocument;
import games.pixscape.studio.document.OpenEditorDocument;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.io.AtomicDirectoryPublication;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.SceneService;
import games.pixscape.studio.service.runtimeavailability.SceneHudScreenSnapshot;
import games.pixscape.studio.ui.preview.HtmlPreviewLauncher;
import games.pixscape.studio.ui.preview.PreviewLauncher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** Owned by one open project. Only detached documents cross the Studio thread boundary. */
final class PreviewWorkspace implements AutoCloseable {
    private FileHandle root;
    private RuntimeDelivery delivery;
    private CompletableFuture<RuntimeDelivery> pending;
    private volatile boolean closed;
    private boolean pixelsChanged;

    void importedPixelsChanged() {
        pixelsChanged = pending != null;
    }

    void prepare(StudioApplicationAdapter app, Consumer<ProjectConfig> launch, Consumer<Exception> fail)
        throws IOException {
        if (pending != null || PreviewLauncher.isOpen()) {
            throw new IOException("Wait for preparation or close Desktop Preview before starting another Preview.");
        }
        if (app.getSceneService().isTilesetImportInProgress()) {
            throw new IOException("Wait for the tileset import to finish before starting Preview.");
        }
        var manager = app.getEditorDocumentManager();
        var owner = ProjectConfig.getInstance();
        var active = manager.activeDocument();
        if (owner.getCurrentSceneMeta() == null || active instanceof SceneEditorDocument scene
            && scene.context().sceneMeta() != owner.getCurrentSceneMeta()) {
            throw new IOException("Select a start scene before Preview.");
        }
        var author = StudioFs.requireStudioProjectDir(owner);
        ProjectConfig config;
        try {
            app.requireDistinctTargets();
            config = app.getSceneService().snapshotProject();
        } catch (IllegalStateException conflict) {
            throw new IOException("Cannot resolve Preview documents. " + conflict.getMessage(), conflict);
        }
        var documents = manager.documents();
        var revisions = documents.stream().map(Version::of).toList();
        var assets = app.getSceneService().activeAssetMetaDatabase();
        var registry = author.child(StudioFs.FILE_ASSETS_JSON);
        byte[] content = Files.notExists(registry.file().toPath()) ? null : registry.readBytes();
        var catalog = app.getSceneService().tileAnimationHistory();
        long catalogRevision = catalog.getMutationRevision();
        String settings = new Json().toJson(owner);
        var scenes = new HashMap<String, String>();
        var models = new HashMap<String, String>();
        for (var document : documents) {
            if (document instanceof SceneEditorDocument scene) {
                scenes.put(scene.context().sceneMeta().getFile(), SceneService.captureScene(scene));
            } else if (document instanceof GameObjectEditorDocument model) {
                models.put(model.assetFile().name(), app.captureGameObject(model));
            }
        }
        var snapshot = new RuntimeExport.Documents(Map.copyOf(scenes), Map.copyOf(models),
            SceneHudScreenSnapshot.snapshotOpen(documents));
        HtmlPreviewLauncher.stop();
        if (root == null) {
            var temp = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
            var output = games.pixscape.studio.configuration.RuntimeExportPaths.userRootPath(owner);
            if (temp.startsWith(author.file().toPath().toRealPath())
                    || output != null && temp.startsWith(output.toAbsolutePath().normalize())) {
                throw new IOException("Preview requires a temporary folder outside the project.");
            }
            root = new FileHandle(Files.createTempDirectory(temp, "pixscape-").toFile());
        }
        config.exportRootPathDir = root.path();
        // Window and platform selection do not change game data.
        config.previewTarget = null;
        var application = Gdx.app;
        pixelsChanged = false;
        pending = CompletableFuture.supplyAsync(() -> {
            Path directory = root.file().toPath();
            for (var path : new Path[]{directory, directory.resolve(".tmp")}) {
                if (!Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        if (!Files.isDirectory(path) || !path.equals(path.toRealPath())) {
                            throw new IOException("Unexpected temporary path " + path);
                        }
                    } catch (IOException failure) {
                        throw new GdxRuntimeException("Cannot prepare Preview in " + path, failure);
                    }
                }
            }
            RuntimeDelivery.files(directory.resolve(".pixscape"));
            var state = RuntimeDelivery.inspect(config, author, root, snapshot);
            return state.publish(config, author, root, snapshot, delivery, () -> {
                if (closed) {
                    throw new java.util.concurrent.CancellationException();
                }
            });
        });
        pending.whenComplete((result, failure) -> application.postRunnable(() -> {
            pending = null;
            if (closed) {
                return;
            }
            if (failure != null) {
                Throwable cause = failure instanceof java.util.concurrent.CompletionException
                    ? failure.getCause() : failure;
                if (cause instanceof Error error) {
                    throw error;
                }
                fail.accept((Exception) cause);
                return;
            }
            // Keep ownership for cleanup and replacement. Only a validated result is reusable.
            delivery = new RuntimeDelivery(result.project(), result.target(), null, Map.of(), result.output());
            byte[] current;
            try {
                current = Files.notExists(registry.file().toPath()) ? null : registry.readBytes();
            } catch (GdxRuntimeException unreadable) {
                fail.accept(unreadable);
                return;
            }
            if (owner != ProjectConfig.getInstance() || manager.activeDocument() != active
                || pixelsChanged || app.getSceneService().isTilesetImportInProgress()
                || catalog.getMutationRevision() != catalogRevision
                || assets != app.getSceneService().activeAssetMetaDatabase() || !java.util.Arrays.equals(content, current)
                || !documents.equals(manager.documents()) || !settings.equals(new Json().toJson(owner))
                || !revisions.equals(documents.stream().map(Version::of).toList())) {
                fail.accept(new IOException("The project or its asset catalog changed while preparing Preview. Try again."));
                return;
            }
            delivery = result;
            config.previewTarget = owner.previewTarget;
            config.projectDirectoryPath = root.path();
            launch.accept(config);
        }));
    }

    private record Version(long generation, long revision) {
        static Version of(OpenEditorDocument document) {
            if (document instanceof HudScreenEditorDocument hud) {
                return new Version(0, hud.editSession().currentRevision());
            }
            var context = ((ContextEditorDocument) document).context();
            return new Version(context.generation(), context.historyManager().getMutationRevision());
        }
    }

    @Override
    public void close() {
        closed = true;
        HtmlPreviewLauncher.stop();
        if (root == null) {
            return;
        }
        if (pending != null) {
            pending.whenComplete((result, failure) -> cleanup(result));
        } else {
            PreviewLauncher.afterExit(() -> cleanup(delivery));
        }
    }

    private void cleanup(RuntimeDelivery result) {
        try {
            var files = RuntimeDelivery.files(root.file().toPath());
            for (var path : files.keySet()) {
                var name = path.toString().replace('\\', '/');
                if (name.equals(".pixscape/preview/html/assets/assets.txt")
                    || name.matches("\\.pixscape/preview/desktop/preview-[a-f0-9-]+-(parent|child)\\.log")) {
                    continue;
                }
                if (result == null || !path.startsWith(RuntimeExport.RUNTIME_DIR_NAME)
                    || path.getNameCount() == 1
                        || !files.get(path).equals(result.output().get(path.subpath(1, path.getNameCount())))) {
                    throw new IllegalStateException("Unrecognized Preview file " + path);
                }
            }
            AtomicDirectoryPublication.retire(root);
        } catch (IllegalStateException | IllegalArgumentException | GdxRuntimeException failure) {
            Gdx.app.error("Preview", "Preview cleanup incomplete. Check " + root, failure);
        }
    }
}
