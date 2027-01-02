package games.pixscape.studio.service;

import com.artemis.Aspect;
import com.artemis.ComponentMapper;
import com.artemis.World;
import com.artemis.io.JsonArtemisSerializer;
import com.artemis.io.SaveFileFormat;
import com.artemis.managers.WorldSerializationManager;
import com.artemis.utils.IntBag;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import com.badlogic.gdx.scenes.scene2d.Stage;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.GdxRuntimeException;
import com.badlogic.gdx.utils.SerializationException;
import com.badlogic.gdx.utils.IntSet;
import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;
import com.badlogic.gdx.utils.ObjectMap;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.TiledMapLayerComponent;
import games.pixscape.runtime.component.VisibilityComponent;
import games.pixscape.runtime.component.physics.PhysicsCompiledFixturesComponent;
import games.pixscape.runtime.configuration.PlatformTarget;
import games.pixscape.runtime.helper.RuntimeFs;
import games.pixscape.runtime.hud.HudScreenAsset;
import games.pixscape.runtime.particle.ParticleEffect;
import games.pixscape.runtime.particle.ParticleEmitter;
import games.pixscape.runtime.physics.CompiledFixtureData;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.service.ShaderRegistry;
import games.pixscape.runtime.service.TileAnimationRegistry;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.system.RenderParticleSyncSystem;
import games.pixscape.runtime.tiled.TileChunk;
import games.pixscape.runtime.tiled.TileTransformFlags;
import games.pixscape.runtime.tiled.animation.TileAnimationDefData;
import games.pixscape.runtime.tiled.animation.TileAnimationLookup;
import games.pixscape.runtime.tiled.animation.TileAnimationStateSupport;
import games.pixscape.studio.asset.*;
import games.pixscape.studio.configuration.*;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.document.HudScreenEditorDocument;
import games.pixscape.studio.document.OpenEditorDocument;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.importer.tmx.TmxSceneImportRequest;
import games.pixscape.studio.importer.tmx.TmxSceneImportResult;
import games.pixscape.studio.importer.tmx.TmxSceneImportService;
import games.pixscape.studio.importer.tmx.TmxImportPlan;
import games.pixscape.studio.importer.tmx.TmxProjectAssets;
import games.pixscape.studio.history.commands.ImportTmxMapCommand;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.io.AtomicDirectoryPublication.DirectoryIOException;
import games.pixscape.studio.io.StudioIO;
import games.pixscape.studio.io.TileAnimationsIO;
import games.pixscape.studio.io.TileCatalogWriteException;
import games.pixscape.studio.service.tiled.TileCatalogEditRejectedException;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.asset.*;
import games.pixscape.studio.service.asset.TilesetAssetImportService.TilesetAtlasImportRequest;
import games.pixscape.studio.service.asset.TilesetAssetImportService.TilesetDirectoryImportRequest;
import games.pixscape.studio.service.asset.TilesetAssetImportService.TilesetImportResult;
import games.pixscape.studio.service.asset.TilesetAssetImportService.TilesetProfileImportSettings;
import games.pixscape.studio.service.atlas.*;
import games.pixscape.studio.service.runtimeavailability.RuntimeAvailabilityService;
import games.pixscape.studio.service.runtimeavailability.SceneHudRoots;
import games.pixscape.studio.service.runtimeavailability.SceneHudRuntimeExport;
import games.pixscape.studio.service.runtimeavailability.SceneHudRuntimePreparationService;
import games.pixscape.studio.ui.asset.AssetsPanel;
import games.pixscape.studio.ui.asset.ImportDialog;
import games.pixscape.studio.ui.docking.DockablePanel;
import games.pixscape.studio.ui.log.StudioLog;
import games.pixscape.studio.ui.main.StudioApplicationAdapter;
import games.pixscape.studio.ui.main.WorldCanvas;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CancellationException;

import static games.pixscape.studio.PixscapeStudioApplication.STUDIO_TITLE;

public final class SceneService {

    private final StudioApplicationAdapter app;
    private final WorldCanvas canvas;
    private final AtlasStudioService atlasStudioService;
    private final SceneAtlasInputService sceneAtlasInputService;
    private final RuntimeAvailabilityService runtimeAvailabilityService;
    private final ProjectConfigSceneMetaBridge sceneMetaBridge;
    private final RecentProjectsService recentProjectsService;
    private AssetMetaDatabase assetMetaDatabase;
    private TileAnimationsMetaDatabase tileAnimationsMetaDatabase;
    private final com.badlogic.gdx.utils.IntMap<TileAnimationProjectDefData> tileAnimationsById = new com.badlogic.gdx.utils.IntMap<>();
    private final games.pixscape.studio.history.HistoryManager tileAnimationHistory = new games.pixscape.studio.history.HistoryManager(128);
    private ProjectConfig tileAnimationHistoryProject;

    /**
     * Like shared tile properties, these commands belong to the project catalog, not an ECS document.
     */
    public games.pixscape.studio.history.HistoryManager tileAnimationHistory() {
        if (tileAnimationHistoryProject != ProjectConfig.getInstance()) {
            tileAnimationHistory.clear();
            tileAnimationHistoryProject = ProjectConfig.getInstance();
        }
        return tileAnimationHistory;
    }

    /**
     * Single panel for the global library (orig/images).
     */
    private AssetsPanel assetsPanel;
    private final int MY_TAG = EventFlow.tag(this);

    private static final int DEFAULT_TILE_ANIMATION_FRAME_DURATION_MS = 300;

    // ---------------------------------------------------------------------
    // CONSTRUCTION / ACCESSORS
    // ---------------------------------------------------------------------

    public SceneService(StudioApplicationAdapter app, WorldCanvas canvas) {
        this.app = app;
        this.canvas = canvas;
        this.atlasStudioService = canvas.getAtlasService();
        this.sceneAtlasInputService = atlasStudioService.inputService();
        this.runtimeAvailabilityService = new RuntimeAvailabilityService();
        this.sceneMetaBridge = new ProjectConfigSceneMetaBridge();
        this.recentProjectsService = new RecentProjectsService();

    }

    private SceneEditorContext sceneContext() {
        SceneEditorContext context = canvas.getAttachedSceneContext();
        if (context == null) context = app.getMostRecentSceneEditorContext();
        if (context == null || context.isDisposed()) {
            throw new IllegalStateException("No live Scene editor context is available.");
        }
        return context;
    }

    public void pushActiveSceneMetaToUi() {
        sceneMetaBridge.pushCurrentSceneMetaToUI();
        EventFlow.i().publish(new EventFlow.LayerOrderChanged(MY_TAG));
        SceneEditorContext context = canvas.getAttachedSceneContext();
        if (context != null) {
            context.selectionService().publishCurrentSelection();
        }
    }

    public void saveSceneDocumentWithProgress(SceneEditorDocument document,
                                              Runnable onSuccess,
                                              java.util.function.Consumer<Throwable> onError) {
        saveSceneDocumentsWithProgress(app.getUiStage(), List.of(document), onSuccess, onError);
    }

    public void saveSceneDocument(SceneEditorDocument document) {
        saveSceneDocument(document, null, null, null);
    }

    private void saveSceneDocument(SceneEditorDocument document, SaveProgressRunner.ProgressHandle progress,
                                   Runnable next, java.util.function.Consumer<Throwable> fail) {
        Objects.requireNonNull(document, "document");
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) throw new IllegalStateException("No project is loaded.");
        String sceneName = sceneNameFor(document, cfg);
        if (sceneName == null) {
            throw new IllegalStateException("Scene document no longer belongs to this project.");
        }

        SceneEditorContext previous = canvas.getAttachedSceneContext();
        String previousSceneName = cfg.getCurrentSceneName();
        boolean hudActive = app.getEditorDocumentManager().isActive(EditorDocumentType.HUD_SCREEN);
        Runnable restore = () -> {
            if (ProjectConfig.getInstance() != cfg || !canvas.isAttached(document.context())) {
                return;
            }
            if (previousSceneName != null && cfg.getSceneMeta(previousSceneName) != null) {
                cfg.setCurrentSceneByName(previousSceneName);
            }
            if (previous != null && previous != document.context() && !previous.isDisposed()) {
                canvas.attach(previous);
            } else if (hudActive) {
                canvas.detach();
            }
        };
        try {
            if (!canvas.isAttached(document.context())) {
                canvas.attach(document.context());
            }
            cfg.setCurrentSceneByName(sceneName);
            if (progress == null) {
                saveCurrentSceneOnly(cfg);
                saveProjectFile(cfg);
                document.context().markSaved();
                restore.run();
                return;
            }
            // Tab close and exit own the same scene pack, but persist only this document.
            SaveExecutionPlan plan = prepareSaveExecutionPlan(false);
            maybeRepackAtlasAsync(plan, progress, () -> {
                persistSceneDocument(plan);
                saveProjectFile(cfg);
                document.context().markSaved();
                restore.run();
                next.run();
            }, failure -> {
                restore.run();
                fail.accept(failure);
            });
        } catch (RuntimeException | Error failure) {
            restore.run();
            throw failure;
        }
    }

    private static String sceneNameFor(SceneEditorDocument document, ProjectConfig cfg) {
        for (String name : cfg.getSceneNames()) {
            if (document.key().domainId().equals(cfg.canonicalSceneTag(name))) return name;
        }
        return null;
    }

    public TileAnimationRegistry getTileAnimationRegistry() {
        return canvas.getTileAnimationRegistry();
    }

    public void requestTiledFallbackValidation() {
        canvas.requestTiledFallbackValidation();
    }

    public void setAssetsPanel(AssetsPanel panel) {
        this.assetsPanel = panel;
    }

    public RuntimeAvailabilityService getRuntimeAvailabilityService() {
        return runtimeAvailabilityService;
    }

    public AnimationAssetMeta findAnimationAssetMetaBySourceRelPath(String sourceRelPath) {
        AssetMeta meta = findAssetMetaBySourceRelPath(sourceRelPath, AssetType.ANIMATION);
        return meta instanceof AnimationAssetMeta animation ? animation : null;
    }

    public AssetMeta findAssetMetaBySourceRelPath(String sourceRelPath, AssetType type) {
        if (sourceRelPath == null || sourceRelPath.isBlank() || type == null) return null;
        ensureAssetMetaDatabaseLoaded();
        return assetMetaDatabase != null
                ? assetMetaDatabase.findUniqueBySourceRelPath(sourceRelPath, type)
                : null;
    }

    public void saveAnimationAssetClips(String sourceRelPath,
                                        AnimationAssetMeta edited,
                                        int frameCount) {
        if (sourceRelPath == null || sourceRelPath.isBlank()) {
            throw new IllegalArgumentException("Animation source path is empty.");
        }
        if (edited == null) {
            throw new IllegalArgumentException("Animation metadata is null.");
        }

        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) {
            throw new IllegalStateException("No project is loaded.");
        }

        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle assetsFile = projectDir.child(StudioFs.FILE_ASSETS_JSON);
        AssetMetaDatabase reloadedDatabase = AssetMetaDatabase.load(assetsFile);

        AssetMeta meta = reloadedDatabase.findUniqueBySourceRelPath(
                sourceRelPath,
                AssetType.ANIMATION
        );
        if (!(meta instanceof AnimationAssetMeta animation)) {
            throw new IllegalStateException("Animation asset not found: " + sourceRelPath);
        }

        animation.frameCount = Math.max(animation.frameCount, Math.max(0, frameCount));
        animation.fps = edited.fps;
        animation.currentClip = edited.currentClip;
        animation.clips.clear();

        if (edited.clips != null) {
            for (ObjectMap.Entry<String, AnimationClipMeta> entry : edited.clips) {
                if (entry == null
                        || entry.key == null
                        || entry.key.isBlank()
                        || entry.value == null) {
                    throw new IllegalArgumentException(
                            "Animation asset contains an invalid authored clip.");
                }
                animation.clips.put(entry.key, entry.value.copy());
            }
        }

        StudioAnimationAssets.validate(animation);
        invalidateRuntimeExport();
        reloadedDatabase.save(assetsFile);
        EventFlow.i().publish(new EventFlow.AssetVisualsChanged(java.util.Set.of(animation.id())));
        assetMetaDatabase = reloadedDatabase;
        canvas.publishAssetMetaDatabase(assetMetaDatabase);
        AnimationAssetEntityReconciler.reconcile(
                sceneContext().world(),
                animation.id(),
                edited,
                canvas.getAnimationPreviewRefresher()::refreshSelectedFrame,
                entityId -> EventFlow.i().publish(
                        new EventFlow.AnimationChanged(entityId, MY_TAG))
        );
        markCurrentSceneSaveRequired();
        refreshAssetsPanel();
    }

    private void ensureAssetMetaDatabaseLoaded() {
        if (assetMetaDatabase != null) return;

        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) return;

        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        assetMetaDatabase = AssetMetaDatabase.load(projectDir.child(StudioFs.FILE_ASSETS_JSON));
    }

    // ---------------------------------------------------------------------
    // PREVIEW
    // ---------------------------------------------------------------------

    public void markCurrentSceneSaveRequired() {
        sceneContext().markExplicitSaveRequired();
    }

    public boolean requiresSaveBeforeLeavingCurrentScene() {
        return sceneContext().isDirty();
    }

    public boolean requiresSaveBeforeLeavingAnyScene() {
        return app.getEditorDocumentManager().documents().stream()
                .filter(SceneEditorDocument.class::isInstance)
                .map(SceneEditorDocument.class::cast)
                .anyMatch(SceneEditorDocument::isDirty);
    }

    public void saveAllDirtyScenesWithProgress(Stage uiStage,
                                               Runnable onSuccess,
                                               java.util.function.Consumer<Throwable> onError) {
        try {
            List<SceneEditorDocument> dirty = app.getEditorDocumentManager().documents().stream()
                    .filter(SceneEditorDocument.class::isInstance)
                    .map(SceneEditorDocument.class::cast)
                    .filter(SceneEditorDocument::isDirty)
                    .toList();
            saveSceneDocumentsWithProgress(uiStage, dirty, onSuccess, onError);
        } catch (Throwable failure) {
            if (onError != null) onError.accept(failure);
        }
    }

    private void saveSceneDocumentsWithProgress(Stage uiStage, List<SceneEditorDocument> documents,
                                                Runnable onSuccess, java.util.function.Consumer<Throwable> onError) {
        Array<SaveProgressRunner.Step> steps = new Array<>();
        for (int i = 0; i < documents.size(); i++) {
            SceneEditorDocument document = documents.get(i);
            int index = i;
            steps.add(SaveProgressRunner.Step.async((float) index / documents.size(),
                    "Saving scene " + (index + 1) + "/" + documents.size() + ": " + document.title(),
                    (progress, next, fail) -> saveSceneDocument(document,
                            (value, label) -> progress.update((index + value) / documents.size(), label), next, fail)));
        }
        steps.add(SaveProgressRunner.Step.sync(.99f, "Finalizing...", () -> {
        }));
        runSaveSteps(uiStage, steps, () -> {
            for (SceneEditorDocument document : documents) saveSceneDocument(document);
        }, onSuccess, onError);
    }

    /**
     * One progress/error/continuation boundary for menu Save, tab close and application exit.
     */
    static void runSaveSteps(Stage uiStage, Array<SaveProgressRunner.Step> steps, Runnable withoutUi,
                             Runnable onSuccess, java.util.function.Consumer<Throwable> onError) {
        if (uiStage != null) {
            new SaveProgressRunner(uiStage).run(steps, onSuccess, onError);
            return;
        }
        try {
            withoutUi.run();
            if (onSuccess != null) onSuccess.run();
        } catch (Throwable failure) {
            if (onError != null) onError.accept(failure);
        }
    }

    public enum PreviewAction { SAVE, EXPORT, LAUNCH }

    /** Only the immediate handoff can use an already checked project. */
    public record PreviewDecision(PreviewAction action, JsonValue project) {
    }

    private record DeliveryTarget(ProjectConfig owner, Path source, Path root, String scene) {
        static DeliveryTarget current() {
            var cfg = ProjectConfig.getInstance();
            try {
                Path root = RuntimeExportPaths.runtimeRootPath(cfg);
                if (root == null) {
                    throw new CancellationException("Choose a Runtime export directory before Preview.");
                }
                return new DeliveryTarget(cfg, StudioFs.requireStudioProjectFile(cfg).file().toPath().toAbsolutePath(),
                        root.toAbsolutePath(), cfg.getCurrentSceneName());
            } catch (InvalidPathException invalid) {
                throw new CancellationException("Invalid Runtime export directory: " + cfg.exportRootPathDir);
            }
        }
    }

    private DeliveryTarget published;
    private DeliveryTarget previewRequest;

    public void invalidateRuntimeExport() {
        published = null;
    }

    public PreviewDecision previewDecision() {
        var target = DeliveryTarget.current();
        if (target.scene() == null || target.scene().isBlank()) {
            throw new CancellationException("Select a scene before Preview.");
        }
        if (atlasStudioService.isImporting()) {
            throw new CancellationException("Tileset import in progress. Try Preview again after it completes.");
        }
        if (!target.equals(published)) {
            invalidateRuntimeExport();
        }
        if (requiresSaveBeforeLeavingCurrentScene()) {
            // Save writes this file. Never replace an unsupported authoring version.
            authoredTileAnimations(StudioFs.requireStudioProjectDir(target.owner()));
            return new PreviewDecision(PreviewAction.SAVE, null);
        }
        if (published != null) {
            var dirtyHud = dirtyHudScreens();
            if (!dirtyHud.isEmpty()) {
                SceneHudRuntimeExport.requireSavedDocuments(StudioFs.requireStudioProjectDir(target.owner()), target.owner(), dirtyHud);
            }
            var project = checkedPreviewProject(target.owner());
            if (project != null) {
                return new PreviewDecision(PreviewAction.LAUNCH, project);
            }
            invalidateRuntimeExport();
        }
        return new PreviewDecision(PreviewAction.EXPORT, null);
    }

    /** Shared Desktop and HTML handoff. The modal steps run on the Studio thread. */
    public void preparePreviewWithProgress(Stage stage, java.util.function.Consumer<JsonValue> launch,
                                           java.util.function.Consumer<Throwable> fail) {
        previewRequest = null;
        var decision = previewDecision();
        if (decision.action() == PreviewAction.LAUNCH) {
            launch.accept(decision.project());
            return;
        }
        var request = DeliveryTarget.current();
        previewRequest = request;
        var player = request.owner().previewTarget;
        var context = sceneContext();
        long attachment = context.attachCount();
        Runnable requireCurrent = () -> {
            if (previewRequest != request || !request.equals(DeliveryTarget.current())
                    || request.owner().previewTarget != player || context.isDisposed()
                    || sceneContext() != context || context.attachCount() != attachment || context.isDirty()) {
                throw new CancellationException("Preview cancelled. The project, scene or destination changed.");
            }
        };
        java.util.function.Consumer<Throwable> refused = failure -> {
            if (previewRequest == request) {
                previewRequest = null;
            }
            fail.accept(failure);
        };
        Runnable ready = () -> {
            try {
                requireCurrent.run();
                if (!request.equals(published)) {
                    throw new CancellationException("Runtime delivery changed. Request Preview again.");
                }
            } catch (CancellationException changed) {
                refused.accept(changed);
                return;
            }
            previewRequest = null;
            launch.accept(null);
        };
        if (decision.action() == PreviewAction.SAVE) {
            saveProjectAndCurrentSceneWithProgress(stage, ready, refused);
            return;
        }

        Runnable export = () -> {
            requireCurrent.run();
            runDelivery(PreviewAction.EXPORT, this::exportSavedProject);
        };
        var steps = Array.with(SaveProgressRunner.Step.sync(.5f, "Exporting runtime...", export));
        runSaveSteps(stage, steps, export, ready, refused);
    }

    /** Check reader inputs only. Matching metadata cannot prove the identity of the pixels. */
    static JsonValue checkedPreviewProject(ProjectConfig cfg) {
        try {
            var runtimeRoot = RuntimeExportPaths.runtimeRootPath(cfg);
            if (runtimeRoot == null || cfg.getCurrentSceneName() == null || cfg.getCurrentSceneName().isBlank()) {
                return null;
            }
            var root = new JsonReader().parse(Files.readString(runtimeRoot.resolve(RuntimeExport.PROJECT_JSON)));
            if (RuntimeExportPaths.matchesPreviewExport(cfg, runtimeRoot, root)
                    && !currentSceneHudExportIsStale(cfg, runtimeRoot)
                    && !sceneExportIsStale(cfg, new FileHandle(runtimeRoot.toFile()), root)) {
                return root;
            }
        } catch (IOException | GdxRuntimeException | SerializationException | IllegalArgumentException ex) {
            // The export step diagnoses unavailable inputs and checks replacement authority.
        }
        return null;
    }

    private static TileAnimationsMetaDatabase authoredTileAnimations(FileHandle project) {
        try {
            return TileAnimationsIO.load(project.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON));
        } catch (IllegalArgumentException invalid) {
            var refusal = new CancellationException("Preview stopped. " + invalid.getMessage());
            refusal.initCause(invalid);
            throw refusal;
        }
    }

    private static boolean currentSceneHudExportIsStale(ProjectConfig cfg,
                                                        Path runtimeRoot) throws IOException {
        SceneMeta scene = cfg.getCurrentSceneMeta();
        List<String> screenIds = SceneHudRoots.collect(scene);
        if (screenIds.isEmpty()) return false;

        if (cfg.projectDirectoryPath == null || cfg.projectDirectoryPath.isBlank()) return true;
        Path studioRoot = Path.of(cfg.projectDirectoryPath).toAbsolutePath().normalize();
        Path exportedRoot = runtimeRoot.toAbsolutePath().normalize();
        for (String screenId : screenIds) {
            String assetPath = screenId + HudScreenAsset.EXTENSION;
            Path authoredAsset = resolveInside(studioRoot, assetPath);
            Path exportedAsset = resolveInside(exportedRoot, assetPath);
            if (!sameFile(authoredAsset, exportedAsset)) return true;

            JsonValue asset = new JsonReader().parse(Files.readString(authoredAsset));
            String documentId = asset.getString("documentId", null);
            if (documentId == null || documentId.isBlank()) continue;
            if (!sameFile(resolveInside(studioRoot, documentId),
                    resolveInside(exportedRoot, documentId))) return true;
        }
        return false;
    }

    private static Path resolveInside(Path root, String relative) {
        Path resolved = root.resolve(relative).normalize();
        if (Path.of(relative).isAbsolute() || !resolved.startsWith(root)) {
            throw new IllegalArgumentException("HUD preview path escapes its project: " + relative);
        }
        return resolved;
    }

    private static boolean sameFile(Path authored, Path exported) throws IOException {
        return Files.isRegularFile(authored) && Files.isRegularFile(exported)
                && Files.mismatch(authored, exported) == -1L;
    }

    private static boolean sceneExportIsStale(ProjectConfig cfg, FileHandle runtime, JsonValue root) {
        var scenes = root.get("scenes");
        if (scenes == null || !scenes.isObject() || !scenes.has(cfg.getCurrentSceneName())) {
            return true;
        }
        String scenesDir = root.getString("scenesDir", RuntimeFs.DIR_SCENES);
        if (scenesDir == null || scenesDir.isBlank()) {
            scenesDir = RuntimeFs.DIR_SCENES;
        }
        FileHandle project = cfg.projectDirectoryPath == null ? null : new FileHandle(cfg.projectDirectoryPath);
        var exported = TiledSceneDependencies.index(TileAnimationsIO.load(runtime.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON)));
        // A standalone export can still be checked for cell coverage without an authoring directory.
        boolean authored = project != null && project.child(StudioFs.FILE_ASSETS_JSON).exists();
        AssetMetaDatabase assets = authored ? AssetMetaDatabase.load(project.child(StudioFs.FILE_ASSETS_JSON)) : null;
        var definitions = exported;
        if (authored) {
            definitions = TiledSceneDependencies.index(authoredTileAnimations(project));
        }
        IntSet required = new IntSet();
        for (ObjectMap.Entry<String, SceneMeta> entry : cfg.getScenesMap()) {
            JsonValue scene = scenes.get(entry.key);
            String tag = cfg.canonicalSceneTag(entry.key);
            // A private WORLD pack can be delivered while Studio still owes its own repack.
            if (!RuntimeExport.matchesSceneMeta(entry.key, entry.value, scene)) {
                return true;
            }
            String name = RuntimeFs.filenameOnly(entry.value.getFile());
            FileHandle file = runtime.child(scenesDir).child(name);
            // Authoring writes already revoked reuse. Validate the graph handed to the reader.
            var graph = new JsonReader().parse(file);
            if (graph == null) {
                return true;
            }
            var dependencies = new TiledSceneDependencies(entry.key, definitions, assets);
            dependencies.collect(graph, null);
            dependencies.availability(entry.value.runtimeAvailability);
            var descriptor = runtime.child(RuntimeFs.DIR_ATLASES).child(tag + ".atlas");
            if (authored && !SceneAtlasCoverage.covers(descriptor, dependencies.sources(project, false))) {
                return true;
            }
            required.addAll(dependencies.tiles());
            for (var it = dependencies.animations().iterator(); it.hasNext; ) {
                int id = it.next();
                var expected = definitions.get(id);
                var actual = exported.get(id);
                if (actual == null || !Objects.equals(actual.name, expected.name)
                        || actual.baseTileAssetId != expected.baseTileAssetId
                        || !Arrays.equals(actual.frameAssetIds, expected.frameAssetIds)
                        || !Arrays.equals(actual.frameDurationsMs, expected.frameDurationsMs)) {
                    return true;
                }
            }
        }
        if (required.isEmpty()) return false;
        if (!authored) {
            var profiles = new JsonReader().parse(runtime.child(RuntimeFs.FILE_TILESET_PROFILES_JSON));
            for (JsonValue profile : profiles.get("tilesets")) {
                for (JsonValue id : profile.get("tileAssetIds")) required.remove(id.asInt());
            }
            return !required.isEmpty();
        }
        var profiles = games.pixscape.runtime.loading.RuntimeProjectIO.loadTilesetProfiles(runtime);
        for (var it = required.iterator(); it.hasNext; ) {
            int id = it.next();
            var tile = (TileAssetMeta) assets.findById(id);
            var profile = profiles.profileForTileAsset(id);
            if (profile == null || profile.tilesetId != tile.tilesetId) return true;
            if (tile.sheetIndex >= 0) {
                var definition = profiles.tile(tile.tilesetId, tile.sheetIndex);
                if (definition == null || definition.assetId() != id) return true;
            }
        }
        return false;
    }

    private void clearCurrentSceneSaveRequired() {
        SceneEditorContext context = canvas.getAttachedSceneContext();
        if (context == null) context = app.getMostRecentSceneEditorContext();
        if (context != null && !context.isDisposed()) context.markSaved();
    }

    // ---------------------------------------------------------------------
    // STUDIO PATHS
    // ---------------------------------------------------------------------

    private FileHandle studioProjectFile(ProjectConfig cfg) {
        FileHandle dir = StudioFs.requireStudioProjectDir(cfg);
        if (!dir.exists()) dir.mkdirs();
        String base = (cfg != null && cfg.projectFileName != null && !cfg.projectFileName.isBlank()) ? cfg.projectFileName : "Untitled";
        return dir.child(StudioFs.withExt(base, StudioFs.EXT_JSON));
    }

    public FileHandle getStudioProjectFile() {
        ProjectConfig cfg = ProjectConfig.getInstance();
        return (cfg != null) ? studioProjectFile(cfg) : null;
    }

    // ---------------------------------------------------------------------
    // ASSET METADATA ACCESS
    // ---------------------------------------------------------------------

    public int resolveAssetIdBySourceRelPath(String sourceRelPath, AssetType type) {
        if (assetMetaDatabase == null || sourceRelPath == null || sourceRelPath.isBlank()) return -1;
        AssetMeta meta = assetMetaDatabase.findUniqueBySourceRelPath(sourceRelPath, type);
        return (meta != null) ? meta.id() : -1;
    }

    public AssetMeta getAssetMeta(int assetId) {
        if (assetId <= 0) return null;
        ensureAssetMetaDatabaseLoaded();
        return assetMetaDatabase != null ? assetMetaDatabase.findById(assetId) : null;
    }

    /** The published registry, or null while unavailable. Never loads project files. */
    public AssetMetaDatabase activeAssetMetaDatabase() {
        return assetMetaDatabase;
    }

    public AssetMetaDatabase getAssetMetaDatabase() {
        ensureAssetMetaDatabaseLoaded();
        if (assetMetaDatabase == null) {
            throw new IllegalStateException("Asset metadata is unavailable.");
        }
        return assetMetaDatabase;
    }

    public void prepareGameObjectNormals(World world, SceneMeta editingMeta) {
        prepareGameObjectNormals(world, editingMeta, editingMeta.lightingEnabled);
    }

    public void prepareGameObjectNormals(World world, SceneMeta editingMeta, boolean lightingEnabled) {
        if (!lightingEnabled || !editingMeta.useNormalMaps) {
            world.getSystem(games.pixscape.runtime.system.LightingGeometrySystem.class).publishAuthoringNormals(null);
            return;
        }
        ProjectConfig cfg = ProjectConfig.getInstance();
        java.util.Set<String> required = new SceneAtlasInputService().collectRequiredAtlasInputPathsForScene(
                cfg, world, editingMeta, assetMetaDatabase, tileAnimationsMetaDatabase);
        canvas.getAtlasService().prepareAuthoringNormals(StudioFs.requireStudioProjectDir(cfg), world, required, assetMetaDatabase);
    }

    // ---------------------------------------------------------------------
    // NEW PROJECT
    // ---------------------------------------------------------------------

    public void newProject(String projectTitle,
                           String projectFileName,
                           String projectDirectoryPath,
                           String exportDir,
                           PlatformTarget platformTarget,
                           int glSamples) {
        FileHandle projectDir = null;
        boolean projectDirExistedBeforeAttempt = false;
        ProjectConfig cfg = new ProjectConfig();
        try {
            releaseProjectResources();

            cfg.projectTitle = projectTitle;
            cfg.projectFileName = projectFileName;
            cfg.projectDirectoryPath = (projectDirectoryPath == null || projectDirectoryPath.isBlank())
                    ? StudioFs.defaultProjectDirectoryPath(projectFileName)
                    : projectDirectoryPath;
            cfg.exportRootPathDir = exportDir;
            requireValidExportRootOrThrow(cfg, "newProject");

            cfg.glSamples = glSamples;

            cfg.createSceneMeta("MainScene");
            SceneMeta meta = cfg.getCurrentSceneMeta();

            ProjectConfig.setInstance(cfg);
            String canonicalTag = cfg.canonicalSceneTagCurrent();
            SceneEditorContext context = canvas.createSceneContext(canonicalTag, meta);
            canvas.attach(context);
            context.bindSceneIdentity(canonicalTag);
            bindSceneIdentityAuthorities(meta);

            projectDir = StudioFs.requireStudioProjectDir(cfg);
            projectDirExistedBeforeAttempt = projectDir.exists();
            projectDir.mkdirs();
            app.bindHudRuntimeProject(projectDir);

            projectDir.child(StudioFs.DIR_SCENES).mkdirs();
            projectDir.child(StudioFs.DIR_ORIG_IMAGES).mkdirs();
            projectDir.child(StudioFs.DIR_ORIG_TILES).mkdirs();
            projectDir.child(StudioFs.DIR_ORIG_ANIMATIONS).mkdirs();
            projectDir.child(StudioFs.DIR_ORIG_EFFECTS).mkdirs();
            projectDir.child(StudioFs.DIR_ORIG_SHADERS).mkdirs();
            projectDir.child(StudioFs.DIR_ORIG_AUDIO).mkdirs();
            projectDir.child(StudioFs.DIR_ATLASES).mkdirs();

            applyProjectFixedSettings(cfg);
            canvas.refreshProjectBoundServices();

            refreshParticleEffectsRoot(cfg);

            assetMetaDatabase = new AssetMetaDatabase();
            assetMetaDatabase.save(projectDir.child(StudioFs.FILE_ASSETS_JSON));

            tileAnimationsMetaDatabase = TileAnimationsIO.createEmpty();
            tileAnimationHistory().clear();
            reloadTileAnimationRegistryFromProjectData();
            TileAnimationsIO.save(
                    tileAnimationsMetaDatabase,
                    projectDir.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON)
            );

            int indexL = sceneContext().layerService().addLayerTop("Main layer");
            int layerEntityId = sceneContext().layerService().getLayerEntity(indexL);
            sceneContext().selectionService().setActivelayerId(layerEntityId);
            EventFlow.i().publish(new EventFlow.LayerOrderChanged(MY_TAG));

            saveProjectAndCurrentScene();

            app.getEditorDocumentManager().openScene(canonicalTag, meta.getName(), context);
            if (sceneAtlasInputService.publishedPlan(projectDir, canonicalTag) == null) {
                SceneAtlasLoaderService.packSceneAtlas(cfg, canonicalTag, projectDir, sceneAtlasInputService);
            }
            refreshAssetsPanel();
            app.getBottomBar().refreshSelectBox();

            FileHandle projectFile = studioProjectFile(cfg);
            if (!projectFile.exists()) {
                throw new IllegalStateException("Project file was not created: " + projectFile.path());
            }

            FileHandle assetsFile = projectDir.child(StudioFs.FILE_ASSETS_JSON);
            if (!assetsFile.exists()) {
                throw new IllegalStateException("Assets registry file was not created: " + assetsFile.path());
            }

            EditorSettings.get().lastProjectPath = projectFile.path();
            recentProjectsService.addRecentProject(projectFile.path());

            Gdx.graphics.setTitle("Pixscape 2D Game Studio (" + projectTitle + ")");
            StudioLog.info("Project created: " + projectTitle);
        } catch (RuntimeException ex) {
            cleanupFailedNewProjectDir(projectDir, projectDirExistedBeforeAttempt);
            unloadProjectToEmptyEditor();
            throw new IllegalStateException("Project creation failed and the editor was reset to an empty state.", ex);
        }
    }

    // ---------------------------------------------------------------------
    // OPEN PROJECT (studio)
    // ---------------------------------------------------------------------

    private java.util.concurrent.ExecutorService projectOpenExecutor;
    private long projectOpenGeneration;
    private ProjectOpening opening;
    private ProjectOpenPreparation activatingProject;

    public boolean isOpeningProject() {
        return opening != null;
    }

    public boolean isProjectSceneReadyForRendering() {
        return opening == null || opening.sceneReady;
    }

    public void openProjectWithProgress(FileHandle file, String flowLabel, Runnable onSuccess,
                                        java.util.function.Consumer<ProjectOpenFailure> onError) {
        if (opening != null) {
            return;
        }
        StartupDiagnostics.beginProject();
        ProjectOpening request = new ProjectOpening(++projectOpenGeneration);
        opening = request;
        request.runner = new SaveProgressRunner(app.getUiStage(), "Loading project",
                file.nameWithoutExtension() + "\nReading project configuration...", app::afterPresentedFrame);
        String projectLabel = file.nameWithoutExtension() + "\n";
        Array<SaveProgressRunner.Step> steps = new Array<>();
        steps.add(SaveProgressRunner.Step.async(.02f, file.nameWithoutExtension() + "\nReading project configuration...",
                (progress, next, fail) -> {
                    // Release old document owners before preparation. Late DnD artifacts cannot publish to them.
                    unloadProjectToEmptyEditor();
                    if (projectOpenExecutor == null) {
                        projectOpenExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(action -> {
                            Thread worker = new Thread(action, "studio-project-loader");
                            worker.setDaemon(true);
                            return worker;
                        });
                    }
                    request.worker = projectOpenExecutor.submit(() -> {
                        try {
                            ProjectOpenPreparation prepared = ProjectOpenPreparation.read(file, request.generation, progress);
                            synchronized (request) {
                                if (request.cancelled) {
                                    prepared.close();
                                    return;
                                }
                                request.prepared = prepared;
                            }
                            Gdx.app.postRunnable(() -> {
                                if (opening == request) {
                                    next.run();
                                }
                            });
                        } catch (Throwable failure) {
                            Gdx.app.postRunnable(() -> {
                                if (opening == request) {
                                    fail.accept(failure);
                                }
                            });
                        }
                    });
                }));
        steps.add(SaveProgressRunner.Step.async(.60f, projectLabel + "Uploading textures...", (progress, next, fail) -> {
            ProjectOpenPreparation prepared = request.prepared;
            if (prepared.atlas == null) {
                next.run();
                return;
            }
            String tag = prepared.atlas.sceneTag();
            canvas.getGpuSnapshotManager().acceptPreparedPublication(prepared.atlas, request.generation);
            prepared.atlas = null;
            request.upload = canvas.getGpuSnapshotManager().beginPreparedUpload(tag, request.generation,
                    prepared.context.projectDir().child(StudioFs.DIR_ATLASES),
                    prepared.context.config().sceneFilters());
            advanceProjectUpload(request, progress, next, fail);
        }));
        steps.add(SaveProgressRunner.Step.sync(.91f, projectLabel + "Initializing project...", () -> {
            request.projectBound = true;
            bindOpenedProject(request.prepared.context, request.prepared);
        }));
        steps.add(SaveProgressRunner.Step.sync(.92f, projectLabel + "Creating scene context...", () -> {
            var context = request.prepared.context;
            request.activation = new SceneActivation(context.config(), context.sceneName(),
                    context.projectDir(), request.prepared);
            request.activation.initialize();
        }));
        steps.add(SaveProgressRunner.Step.sync(.93f, projectLabel + "Loading scene...",
                () -> request.activation.load()));
        steps.add(SaveProgressRunner.Step.sync(.94f, projectLabel + "Initializing scene rendering...",
                () -> request.activation.compile()));
        steps.add(SaveProgressRunner.Step.sync(.95f, projectLabel + "Preparing scene selection and history...",
                () -> request.activation.reconcile()));
        steps.add(SaveProgressRunner.Step.sync(.96f, projectLabel + "Binding scene panels...",
                () -> request.activation.publishDocument()));
        steps.add(SaveProgressRunner.Step.sync(.97f, projectLabel + "Refreshing assets...",
                () -> request.activation.refreshPanels()));
        steps.add(SaveProgressRunner.Step.sync(.98f, projectLabel + "Preparing first scene frame...", () -> {
            finishOpenedProject(file, request.prepared.context);
            request.sceneReady = true;
        }));
        steps.add(SaveProgressRunner.Step.async(.99f, projectLabel + "Finalizing project...", (progress, next, fail) ->
                app.afterPresentedSceneFrame(() -> {
                    if (opening != request) {
                        return;
                    }
                    progress.update(1f, request.prepared.context.config().projectTitle + "\nProject ready");
                    next.run();
                })));
        request.renderFailure = failure -> {
            finishProjectOpening(request);
            unloadProjectToEmptyEditor();
            onError.accept(new ProjectOpenFailure(flowLabel, file, failure));
        };
        request.runner.run(steps, () -> {
            finishProjectOpening(request);
            onSuccess.run();
        }, request.renderFailure);
        StartupDiagnostics.mark("loading-dialog-shown");
        if (StartupDiagnostics.enabled()) {
            app.afterPresentedFrame(() -> StartupDiagnostics.mark("loading-dialog-presented"));
        }
    }

    private void advanceProjectUpload(ProjectOpening request, SaveProgressRunner.ProgressHandle progress,
                                      Runnable next, java.util.function.Consumer<Throwable> fail) {
        if (opening != request) {
            return;
        }
        try (var timing = StartupDiagnostics.measure("incremental-GPU-upload")) {
            boolean done = request.upload.advance(4_000_000L);
            progress.update(.60f + .30f * request.upload.completed() / Math.max(1, request.upload.total()),
                    request.prepared.context.config().projectTitle + "\nUploading texture resources ("
                            + request.upload.completed() + "/" + request.upload.total() + ")...");
            if (done) {
                request.prepared.uploaded = request.upload.finish();
                request.upload = null;
                next.run();
            } else {
                app.afterPresentedFrame(() -> advanceProjectUpload(request, progress, next, fail));
            }
        } catch (Throwable failure) {
            fail.accept(failure);
        }
    }

    private void finishProjectOpening(ProjectOpening request) {
        if (opening == request) {
            opening = null;
            app.afterPresentedSceneFrame(null);
        }
        request.close();
    }

    public void failProjectRendering(Throwable failure) {
        if (opening != null) {
            opening.renderFailure.accept(failure);
        }
    }

    public void cancelProjectOpening() {
        if (opening != null) {
            boolean projectBound = opening.projectBound;
            finishProjectOpening(opening);
            if (projectBound) {
                unloadProjectToEmptyEditor();
            }
        }
    }

    public void disposeProjectOpening() {
        cancelProjectOpening();
        if (projectOpenExecutor != null) {
            projectOpenExecutor.shutdownNow();
        }
    }

    private static final class ProjectOpening implements AutoCloseable {
        private final long generation;
        private volatile boolean cancelled;
        private volatile ProjectOpenPreparation prepared;
        private java.util.concurrent.Future<?> worker;
        private SaveProgressRunner runner;
        private java.util.function.Consumer<Throwable> renderFailure;
        private PreparedAtlasPublication.UploadWork upload;
        private SceneActivation activation;
        private boolean projectBound;
        private boolean sceneReady;

        private ProjectOpening(long generation) {
            this.generation = generation;
        }

        @Override
        public synchronized void close() {
            cancelled = true;
            if (worker != null) {
                worker.cancel(true);
            }
            if (runner != null) {
                runner.cancel();
            }
            if (upload != null) {
                upload.close();
                upload = null;
            }
            if (activation != null) {
                activation.close();
                activation = null;
            }
            if (prepared != null) {
                prepared.close();
                prepared = null;
            }
        }
    }

    public Optional<ProjectOpenFailure> tryOpenProject(FileHandle projectFile, String flowLabel) {
        cancelProjectOpening();
        StartupDiagnostics.beginProject();
        try {
            openProjectStrict(projectFile);
            return Optional.empty();
        } catch (Exception ex) {
            unloadProjectToEmptyEditor();
            return Optional.of(new ProjectOpenFailure(flowLabel, projectFile, ex));
        }
    }

    private void openProjectStrict(FileHandle projectFile) {
        long diagnosticStarted = StartupDiagnostics.start();
        OpenProjectContext context = loadOpenContextOrThrow(projectFile);
        releaseProjectResources();
        bindOpenedProject(context, null);
        try {
            loadScene(context.config(), context.sceneName(), context.projectDir());
        } catch (Exception ex) {
            throw new IllegalStateException("Cannot load current scene '" + context.sceneName() + "'.", ex);
        }
        finishOpenedProject(projectFile, context);
        StartupDiagnostics.record("open-project", diagnosticStarted);
    }

    private void bindOpenedProject(OpenProjectContext context, ProjectOpenPreparation prepared) {
        long diagnosticStarted = StartupDiagnostics.start();
        ProjectConfig cfg = context.config();
        FileHandle projectDir = context.projectDir();

        canvas.resetSceneClipboard();
        ProjectConfig.setInstance(cfg);
        assetMetaDatabase = prepared != null
                ? prepared.assets : AssetMetaDatabase.load(context.assetsMetaFile());
        app.bindHudRuntimeProject(projectDir);

        if (prepared != null) {
            tileAnimationHistory();
            tileAnimationsMetaDatabase = prepared.animations;
            reloadTileAnimationRegistryFromProjectData();
        } else {
            reloadTileAnimationsFromProject(projectDir);
        }

        applyProjectFixedSettings(cfg);
        StartupDiagnostics.record("project-bind", diagnosticStarted);
    }

    private void finishOpenedProject(FileHandle projectFile, OpenProjectContext context) {
        sceneMetaBridge.pushCurrentSceneMetaToUI();
        EditorSettings.get().lastProjectPath = projectFile.path();
        recentProjectsService.addRecentProject(projectFile.path());

        Gdx.graphics.setTitle(STUDIO_TITLE + " (" + context.config().projectTitle + ")");
        StudioLog.info("Project opened: " + context.config().projectTitle);
    }

    static OpenProjectContext loadOpenContextOrThrow(FileHandle projectFile) {
        long diagnosticStarted = games.pixscape.studio.service.StartupDiagnostics.start();
        if (projectFile == null) {
            throw new IllegalStateException("Project file is null.");
        }
        if (!projectFile.exists() || projectFile.isDirectory()) {
            throw new IllegalStateException("Project file is missing or invalid: " + projectFile.path());
        }

        rejectRuntimeExportProjectOrInvalidStudioKind(projectFile);

        ProjectConfig cfg = ProjectConfig.ProjectIO.loadProject(projectFile);
        FileHandle projectDir = projectFile.parent();
        validateProjectPathSafetyOrThrow(projectFile, projectDir, cfg);

        String sceneName = cfg.getCurrentSceneName();
        SceneMeta meta = cfg.getSceneMeta(sceneName);
        if (meta == null || meta.getFile() == null || meta.getFile().isBlank()) {
            throw new IllegalStateException("Current scene metadata is missing for scene: " + sceneName);
        }

        FileHandle sceneFile = projectDir.child(StudioFs.DIR_SCENES).child(meta.getFile());
        if (!sceneFile.exists()) {
            throw new IllegalStateException("Scene file is missing: " + sceneFile.path());
        }

        FileHandle metaFile = projectDir.child(StudioFs.FILE_ASSETS_JSON);
        if (!metaFile.exists()) {
            throw new IllegalStateException("Assets registry file is missing: " + metaFile.path());
        }

        games.pixscape.studio.service.StartupDiagnostics.record("read-project-config", diagnosticStarted);
        return new OpenProjectContext(cfg, projectDir, sceneName, metaFile);

    }

    /** Release document owners before their textures. Scene tags are local to a project. */
    private void releaseProjectResources() {
        previewRequest = null;
        invalidateRuntimeExport();
        canvas.resetSceneClipboard();
        app.onHudRuntimeProjectChanging();
        app.getEditorDocumentManager().clear();
        app.clearProjectInspection();
        atlasStudioService.unloadAll();
        StandaloneTextureCache.clear(true);
    }

    public void unloadProjectToEmptyEditor() {
        SceneEditorContext previous = canvas.getAttachedSceneContext();
        releaseProjectResources();
        resetProjectConfigToEmptyState();
        assetMetaDatabase = null;
        tileAnimationsMetaDatabase = TileAnimationsIO.createEmpty();
        tileAnimationHistory().clear();
        tileAnimationsById.clear();
        SceneEditorContext empty = canvas.createSceneContext(null, null);
        canvas.attach(empty);
        if (previous != null && !previous.isDisposed()) {
            canvas.releaseSceneContext(previous);
            previous.dispose();
        }
        bindSceneIdentityAuthorities(null);
        refreshAssetsPanel();
        sceneMetaBridge.pushCurrentSceneMetaToUI();
        app.getBottomBar().refreshSelectBox();
        clearCurrentSceneSaveRequired();
        canvas.refreshProjectBoundServices();
        Gdx.graphics.setTitle(STUDIO_TITLE);
    }

    // ---------------------------------------------------------------------
    // LOAD SCENE
    // ---------------------------------------------------------------------

    void loadScene(ProjectConfig cfg, String sceneName, FileHandle projectDir) {
        long diagnosticStarted = StartupDiagnostics.start();
        try (SceneActivation activation = new SceneActivation(cfg, sceneName, projectDir, null)) {
            var key = new games.pixscape.studio.document.EditorDocumentKey(
                    games.pixscape.studio.document.EditorDocumentType.SCENE, activation.canonicalTag);
            if (app.getEditorDocumentManager().find(key) instanceof games.pixscape.studio.document.SceneEditorDocument) {
                app.getEditorDocumentManager().activate(key);
                activation.completed = true;
                return;
            }
            activation.initialize();
            activation.load();
            activation.compile();
            activation.reconcile();
            activation.publishDocument();
            activation.refreshPanels();
        }
        StartupDiagnostics.record("activate-scene", diagnosticStarted);
    }

    /** Same activation operations for synchronous scene switches and frame-paced project opening.
     * The candidate is not a document until validation, GPU publication and reconciliation succeed.
     */
    private final class SceneActivation implements AutoCloseable {
        private final ProjectConfig cfg;
        private final String sceneName;
        private final FileHandle projectDir;
        private final ProjectOpenPreparation prepared;
        private final SceneMeta meta;
        private final String canonicalTag;
        private final String previousSceneName;
        private final SceneEditorContext previousContext;
        private final FileHandle sceneFile;
        private SceneEditorContext candidate;
        private boolean completed;
        private ResolvedSceneActivationPipeline pipeline;
        private ResolvedSceneActivationPipeline.ResolvedSceneTarget target;

        private SceneActivation(ProjectConfig cfg, String sceneName, FileHandle projectDir,
                                 ProjectOpenPreparation prepared) {
            this.cfg = cfg;
            this.sceneName = sceneName;
            this.projectDir = projectDir;
            this.prepared = prepared;
            meta = cfg.getSceneMeta(sceneName);
            if (meta == null) {
                throw new IllegalStateException("Missing scene metadata for scene '" + sceneName + "'.");
            }
            canonicalTag = cfg.canonicalSceneTagFor(meta);
            if (canonicalTag == null || canonicalTag.isBlank()) {
                throw new IllegalStateException("Missing canonical scene tag for scene '" + sceneName + "'.");
            }
            previousSceneName = cfg.getCurrentSceneName();
            previousContext = canvas.getAttachedSceneContext();
            sceneFile = prepared != null ? prepared.sceneFile
                    : projectDir.child(StudioFs.DIR_SCENES).child(meta.getFile());
        }

        private void initialize() {
            if (!sceneFile.exists()) {
                throw new IllegalStateException("Scene file is missing: " + sceneFile.path());
            }
            try (var initialization = StartupDiagnostics.measure("project-WorldCanvas/ECS")) {
                candidate = canvas.createSceneContext(canonicalTag, meta);
            }
            long attachmentStarted = StartupDiagnostics.start();
            EventFlow.i().flush();
            canvas.attach(candidate);
            cfg.setCurrentSceneByName(sceneName);
            candidate.bindSceneIdentity(canonicalTag);
            bindSceneIdentityAuthorities(meta);
            canvas.getPhysicsSelectionReconciler().bindSceneContext(canonicalTag);
            StartupDiagnostics.record("scene-attach", attachmentStarted);
            pipeline = new ResolvedSceneActivationPipeline(
                    candidate.world(),
                    canvas.getTileAnimationRegistry(),
                    canvas.getTiledAllocatorService(),
                    candidate.historyManager(),
                    SceneService.this::rebuildRenderRuntimeForScene);
            target = new ResolvedSceneActivationPipeline.ResolvedSceneTarget(
                    cfg, meta, sceneFile, projectDir, cfg.projectTitle, sceneName, canonicalTag);
        }

        private void load() {
            pipeline.deserialize(target);
        }

        private void compile() {
            activatingProject = prepared;
            try {
                pipeline.compile(target);
            } finally {
                activatingProject = null;
            }
        }

        private void reconcile() {
            long reconciliationStarted = StartupDiagnostics.start();
            ensureAssetMetaDatabaseLoaded();
            int reconciledAnimations = AnimationAssetEntityReconciler.reconcileAll(
                    candidate.world(),
                    assetMetaDatabase::findById,
                    canvas.getAnimationPreviewRefresher()::refreshSelectedFrame,
                    entityId -> EventFlow.i().publish(
                            new EventFlow.AnimationChanged(entityId, MY_TAG)));
            if (reconciledAnimations > 0) {
                candidate.markExplicitSaveRequired();
            }
            canvas.requestTiledFallbackValidation();
            candidate.identityRegistry().rebuild();

            int firstLayerEntityId = candidate.layerService().getFirstLayerEntity();
            if (firstLayerEntityId != -1) {
                candidate.selectionService().setActivelayerId(firstLayerEntityId);
            }
            candidate.selectionService().clearSelection();
            candidate.historyManager().markSaved();
            StartupDiagnostics.record("scene-reconcile", reconciliationStarted);
        }

        private void publishDocument() {
            long documentStarted = StartupDiagnostics.start();
            app.getEditorDocumentManager().openScene(canonicalTag, sceneName, candidate);
            if (previousContext != null && !isDocumentOwned(previousContext)) {
                canvas.releaseSceneContext(previousContext);
                previousContext.dispose();
            }
            StartupDiagnostics.record("scene-document-publication", documentStarted);
            EventFlow.i().publish(new EventFlow.LayerOrderChanged(MY_TAG));
        }

        private void refreshPanels() {
            refreshAssetsPanel();
            app.getBottomBar().refreshSelectBox();
            completed = true;
        }

        @Override
        public void close() {
            if (completed || candidate == null) {
                return;
            }
            EventFlow.i().discardPending();
            // Publication transferred ownership. A later UI failure must not destroy an open document.
            // Project opening's error/cancellation boundary then unloads the whole project.
            if (isDocumentOwned(candidate)) {
                return;
            }
            if (candidate != null && !candidate.isDisposed()) {
                canvas.releaseSceneContext(candidate);
                candidate.dispose();
            }
            if (previousSceneName != null && cfg.getSceneMeta(previousSceneName) != null) {
                cfg.setCurrentSceneByName(previousSceneName);
            }
            if (previousContext != null && !previousContext.isDisposed()) {
                canvas.attach(previousContext);
            }
        }
    }

    private boolean isDocumentOwned(SceneEditorContext context) {
        return app.getEditorDocumentManager().ownsContext(context);
    }

    // ---------------------------------------------------------------------
    // SAVE PROJECT + CURRENT SCENE (studio)
    // ---------------------------------------------------------------------

    public void saveProjectAndCurrentScene() {
        final SaveExecutionPlan plan = prepareSaveExecutionPlan();
        requireSavePlanCurrent(plan);
        saveProjectFile(plan.cfg());
        if (!plan.hasSceneToSave()) {
            finishSaveWithoutScene();
            return;
        }

        maybeRepackAtlas(plan);
        rebuildPlannedScene(plan);
        savePlannedScene(plan);
        finishAuthoringSave(plan);
        exportRuntimeBestEffort(plan.cfg(), plan.studioDir());
        finishSaveWithScene(plan);
    }

    public void saveProjectAndCurrentSceneWithProgress(Stage uiStage,
                                                       Runnable onSuccess,
                                                       java.util.function.Consumer<Throwable> onError) {
        final SaveExecutionPlan plan;
        try {
            plan = prepareSaveExecutionPlan();
        } catch (Throwable t) {
            if (onError != null) onError.accept(t);
            return;
        }

        // The worker can finish while the dialog is showing the preceding save steps.
        long initialGeneration = plan.hasSceneToSave() && atlasStudioService != null
                && atlasStudioService.ownsPendingPack(plan.source(), atlasStudioService.currentPackGeneration())
                ? atlasStudioService.currentPackGeneration() : 0L;
        if (uiStage == null && initialGeneration != 0 && EditorSettings.get().autoRepackAtlases) {
            try {
                saveProjectFile(plan.cfg());
                maybeRepackAtlasAsync(plan, (value, label) -> { }, () -> {
                    persistAndExport(plan);
                    completePlannedSave(plan, onSuccess, onError);
                }, onError);
            } catch (Throwable failure) {
                if (onError != null) {
                    onError.accept(failure);
                }
            }
            return;
        }

        Array<SaveProgressRunner.Step> steps = new Array<>();

        steps.add(saveStep(plan, 0.10f, "Preparing save...", () -> {
        }));
        steps.add(saveStep(plan, 0.20f, "Saving project file...", () -> saveProjectFile(plan.cfg())));

        if (!plan.hasSceneToSave()) {
            steps.add(saveStep(plan, 0.99f, "Finalizing...", this::finishSaveWithoutScene));
        } else {
            steps.add(SaveProgressRunner.Step.async(0.25f, "Preparing WORLD atlas...",
                    (progress, next, fail) -> {
                        var completion = atlasStudioService.lastPackCompletion();
                        if (initialGeneration != 0 && initialGeneration == atlasStudioService.currentPackGeneration()
                                && completion != null && completion.generation() == initialGeneration
                                && completion.failure() != null && EditorSettings.get().autoRepackAtlases) {
                            throw new IllegalStateException("Atlas packing failed before save", completion.failure());
                        }
                        maybeRepackAtlasAsync(plan, progress, next, fail);
                    }));
            steps.add(saveStep(plan, 0.65f, "Rebuilding tiled sparse data...", () -> rebuildPlannedScene(plan)));
            steps.add(saveStep(plan, 0.75f, "Saving scene...", () -> savePlannedScene(plan)));
            steps.add(saveStep(plan, 0.82f, "Saving tiled animations...", () -> finishAuthoringSave(plan)));
            steps.add(saveStep(plan, 0.90f, "Exporting runtime...", () ->
                    runDelivery(PreviewAction.SAVE, () -> exportRuntime(plan.cfg(), plan.studioDir()))));
            steps.add(saveStep(plan, 0.99f, "Finalizing...", () -> finishSaveWithScene(plan)));
        }

        runSaveSteps(uiStage, steps, () -> executePreparedSavePlan(plan),
                () -> completePlannedSave(plan, onSuccess, onError), onError);
    }

    public void saveProjectAs(FileHandle selectedProjectFile) {
        if (selectedProjectFile == null) {
            throw new IllegalArgumentException("selectedProjectFile is null");
        }

        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) {
            throw new IllegalStateException("No project is loaded.");
        }

        FileHandle currentProjectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle targetProjectDir = selectedProjectFile.isDirectory()
                ? selectedProjectFile
                : selectedProjectFile.parent();
        String targetProjectFileName = selectedProjectFile.isDirectory()
                ? cfg.projectFileName
                : StudioFs.baseName(selectedProjectFile.name());

        if (targetProjectDir == null || targetProjectFileName == null || targetProjectFileName.isBlank()) {
            throw new IllegalStateException("Save As target must include a project file name.");
        }

        requireValidExportRootOrThrow(cfg, "saveProjectAs");

        saveProjectAndCurrentScene();

        invalidateRuntimeExport();
        boolean copiedToNewDirectory = !targetProjectDir.path().equals(currentProjectDir.path());
        if (copiedToNewDirectory) {
            app.onHudRuntimeProjectChanging();
            try {
                ProjectRenameService.copyProjectDirectory(currentProjectDir, targetProjectDir);
                for (String name : cfg.getSceneNames()) {
                    String tag = cfg.canonicalSceneTag(name);
                    if (AtlasStudioService.isRepackRequired(currentProjectDir, tag)) {
                        atlasStudioService.markRepackRequired(targetProjectDir, tag);
                    }
                }
                cfg.projectDirectoryPath = targetProjectDir.path();
            } finally {
                app.bindHudRuntimeProject(StudioFs.requireStudioProjectDir(cfg));
            }
        }

        if (!targetProjectFileName.equals(cfg.projectFileName)) {
            ProjectRenameService.renameProjectFile(targetProjectDir, cfg, targetProjectFileName);
        }

        saveProjectAndCurrentScene();
    }

    private SaveExecutionPlan prepareSaveExecutionPlan() {
        return prepareSaveExecutionPlan(true);
    }

    private SaveExecutionPlan prepareSaveExecutionPlan(boolean requireExportRoot) {
        if (atlasStudioService.isImporting()) {
            throw new CancellationException("Tileset import in progress. Save again after it completes.");
        }
        final ProjectConfig cfg = ProjectConfig.getInstance();

        if (cfg == null) throw new IllegalStateException("No project is loaded.");
        if (cfg.projectFileName == null || cfg.projectFileName.isBlank()) {
            throw new IllegalStateException("saveProjectAndCurrentScene: projectName is empty, abort.");
        }
        if (requireExportRoot) requireValidExportRootOrThrow(cfg, "saveProjectAndCurrentScene");

        final FileHandle studioDir = StudioFs.requireStudioProjectDir(cfg);
        if (studioDir == null) {
            throw new IllegalStateException("saveProjectAndCurrentScene: studioDir is null, abort.");
        }

        final SceneMeta meta = cfg.getCurrentSceneMeta();
        if (meta == null || meta.getName() == null || meta.getName().isEmpty()) {
            return new SaveExecutionPlan(cfg, studioDir, null, null, null, false,
                    null, null, null, 0, 0, cfg.exportRootPathDir);
        }

        final String sceneName = meta.getName();
        final String sceneFileName = meta.getFile();
        if (sceneFileName == null || sceneFileName.isBlank()) {
            throw new IllegalStateException(
                    "saveProjectAndCurrentScene: SceneMeta.file is null or empty for '" + sceneName + "', abort.");
        }

        final FileHandle scenesDir = studioDir.child(StudioFs.DIR_SCENES);
        final FileHandle sceneFile = scenesDir.child(sceneFileName);
        final String canonicalTag = cfg.canonicalSceneTag(sceneName);
        SceneEditorContext source = sceneContext();
        if (canonicalTag == null || !canonicalTag.equals(source.sceneIdentity())
                || source.sceneMeta() != meta) {
            throw new CancellationException("Select the Scene document before saving or launching Preview; "
                    + "an asset editor cannot be saved as the project Scene.");
        }
        SaveExecutionPlan plan = new SaveExecutionPlan(cfg, studioDir, sceneName, sceneFile,
                canonicalTag, true, source, source.world(), meta, source.generation(),
                source.attachCount(), cfg.exportRootPathDir);
        requireSavePlanCurrent(plan);
        games.pixscape.studio.service.spatial.SpatialActorAdmission.requireCurrentLighting(source.world());
        source.world().process();
        return plan;
    }

    /**
     * Validate before any save-side mutation, including delayed atlas callbacks.
     */
    private void requireSavePlanCurrent(SaveExecutionPlan plan) {
        if (ProjectConfig.getInstance() != plan.cfg()
                || !plan.studioDir().equals(StudioFs.requireStudioProjectDir(plan.cfg()))
                || !Objects.equals(plan.exportRoot(), plan.cfg().exportRootPathDir)) {
            throw new CancellationException("Save cancelled: the project or its destination changed.");
        }
        if (!plan.hasSceneToSave()) {
            if (plan.cfg().getCurrentSceneMeta() != null)
                throw new CancellationException("Save cancelled: the current Scene changed.");
            return;
        }
        SceneEditorContext source = plan.source();
        if (source.isDisposed() || source.generation() != plan.sourceGeneration()
                || source.attachCount() != plan.sourceAttachCount()
                || sceneContext() != source || source.world() != plan.sourceWorld()
                || source.sceneMeta() != plan.sourceMeta()
                || !Objects.equals(source.sceneIdentity(), plan.canonicalTag())
                || plan.cfg().getCurrentSceneMeta() != plan.sourceMeta()
                || !Objects.equals(plan.cfg().getCurrentSceneName(), plan.sceneName())
                || !plan.sceneFile().equals(plan.studioDir().child(StudioFs.DIR_SCENES)
                .child(plan.sourceMeta().getFile()))) {
            throw new CancellationException("Save cancelled: the Scene document changed or was closed. "
                    + "Save again from the intended Scene document.");
        }
    }

    private SaveProgressRunner.Step saveStep(SaveExecutionPlan plan, float progress,
                                             String message, Runnable action) {
        return SaveProgressRunner.Step.sync(progress, message, () -> {
            requireSavePlanCurrent(plan);
            action.run();
        });
    }

    private void completePlannedSave(SaveExecutionPlan plan, Runnable onSuccess,
                                     java.util.function.Consumer<Throwable> onError) {
        try {
            requireSavePlanCurrent(plan);
            if (onSuccess != null) onSuccess.run();
        } catch (Throwable failure) {
            if (onError != null) onError.accept(failure);
        }
    }

    private void rebuildPlannedScene(SaveExecutionPlan plan) {
        requireSavePlanCurrent(plan);
        rebuildSparseFromDense(plan.sourceWorld());
    }

    private void savePlannedScene(SaveExecutionPlan plan) {
        invalidateRuntimeExport();
        requireSavePlanCurrent(plan);
        saveScene(plan.sourceWorld(), plan.sceneFile(), false);
    }

    private void executePreparedSavePlan(SaveExecutionPlan plan) {
        requireSavePlanCurrent(plan);
        saveProjectFile(plan.cfg());

        if (!plan.hasSceneToSave()) {
            finishSaveWithoutScene();
            return;
        }

        maybeRepackAtlas(plan);
        persistAndExport(plan);
    }

    public static final class DeliveryFailure extends RuntimeException {
        public final PreviewAction action;
        public final boolean replacementFailed;

        private DeliveryFailure(PreviewAction action, RuntimeException cause, boolean replacementFailed) {
            super(cause.getMessage(), cause);
            this.action = action;
            this.replacementFailed = replacementFailed;
        }
    }

    private static void runDelivery(PreviewAction action, Runnable export) {
        try {
            export.run();
        } catch (RuntimeException failure) {
            boolean replacement = failure instanceof IllegalStateException
                    && failure.getCause() instanceof DirectoryIOException;
            if (replacement || failure instanceof DirectoryIOException
                    || failure instanceof CancellationException || failure instanceof GdxRuntimeException
                    || failure instanceof SerializationException || failure instanceof IllegalArgumentException) {
                throw new DeliveryFailure(action, failure, replacement);
            }
            throw failure;
        }
    }

    private void persistAndExport(SaveExecutionPlan plan) {
        rebuildPlannedScene(plan);
        savePlannedScene(plan);
        finishAuthoringSave(plan);
        exportRuntime(plan.cfg(), plan.studioDir());
        finishSaveWithScene(plan);
    }

    private void finishAuthoringSave(SaveExecutionPlan plan) {
        saveTileAnimations(plan);
        plan.source().markSaved();
    }

    private void saveTileAnimations(SaveExecutionPlan plan) {
        requireSavePlanCurrent(plan);
        TileAnimationsIO.save(
                tileAnimationsMetaDatabase,
                plan.studioDir().child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON)
        );
    }

    private void exportRuntimeBestEffort(ProjectConfig cfg, FileHandle studioDir) {
        try {
            exportRuntime(cfg, studioDir);
        } catch (Exception ex) {
            Gdx.app.error("SceneManager", "Runtime export failed", ex);
            StudioLog.warn("Runtime export failed");
        }
    }

    /**
     * A HUD document Save also refreshes the game's derived assets.
     */
    public void exportRuntimeAfterHudSave() {
        ProjectConfig cfg = ProjectConfig.getInstance();
        exportRuntime(cfg, StudioFs.requireStudioProjectDir(cfg));
    }

    /** Read metadata from the saved project without binding it, saving a tab or advancing its World. */
    private void exportSavedProject() {
        invalidateRuntimeExport();
        var current = ProjectConfig.getInstance();
        var file = StudioFs.requireStudioProjectFile(current);
        ProjectConfig saved;
        try {
            saved = ProjectConfig.ProjectIO.loadProject(file);
        } catch (RuntimeException invalid) {
            throw new GdxRuntimeException("Cannot read the saved project: " + invalid.getMessage(), invalid);
        }
        if (!Objects.equals(saved.projectFileName, current.projectFileName)
                || saved.getSceneMeta(current.getCurrentSceneName()) == null) {
            throw new CancellationException("Save the current project and scene before exporting runtime.");
        }
        saved.setCurrentSceneByName(current.getCurrentSceneName());
        saved.exportRootPathDir = current.exportRootPathDir;
        exportRuntime(saved, file.parent());
    }

    private List<String> dirtyHudScreens() {
        return app.getEditorDocumentManager().documents().stream()
                .filter(document -> document instanceof HudScreenEditorDocument)
                .filter(OpenEditorDocument::isDirty)
                .map(document -> ((HudScreenEditorDocument) document).screenId())
                .toList();
    }

    private void exportRuntime(ProjectConfig cfg, FileHandle studioDir) {
        invalidateRuntimeExport();
        var target = DeliveryTarget.current();
        SceneHudRuntimeExport.requireSavedDocuments(studioDir, cfg, dirtyHudScreens());
        var delivered = RuntimeExport.exportRuntime(cfg, studioDir, RuntimeExportPaths.userRootFileHandle(cfg),
                sceneAtlasInputService, app.getSceneHudRuntimePreparationService(), target.equals(previewRequest));
        if (!target.equals(DeliveryTarget.current()) || !target.root().equals(Path.of(delivered.runtimeRootDir).toAbsolutePath())
                || !Objects.equals(delivered.currentSceneName, target.scene())) {
            throw new CancellationException("The project or destination changed during Runtime export.");
        }
        published = target;
    }

    private void finishSaveWithoutScene() {
        String log = "saveProjectAndCurrentScene: no current scene, skipping scene save.";
        Gdx.app.log("SceneManager", log);
        EventFlow.i().publish(new EventFlow.LogMessage(log));
    }

    private void finishSaveWithScene(SaveExecutionPlan plan) {
        requireSavePlanCurrent(plan);
        Gdx.graphics.setTitle(STUDIO_TITLE + " (" + plan.cfg().projectTitle + ")");
        StudioLog.info("Project saved successfully");
    }

    private void saveCurrentSceneOnly(ProjectConfig cfg) {
        SaveExecutionPlan plan = prepareSaveExecutionPlan(false);
        requireSavePlanCurrent(plan);
        String sceneName = cfg.getCurrentSceneName();
        if (sceneName == null || sceneName.isEmpty()) {
            Gdx.app.log("SceneManager", "saveCurrentSceneOnly: no current scene, skipping.");
            return;
        }


        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        SceneMeta meta = cfg.getCurrentSceneMeta();
        if (meta == null) return;

        FileHandle scenesDir = projectDir.child(StudioFs.DIR_SCENES);
        scenesDir.mkdirs();

        String fileName = meta.getFile();
        if (fileName == null || fileName.isEmpty()) {
            Gdx.app.error("SceneManager",
                    "saveCurrentSceneOnly: SceneMeta.file is null or empty for '" + sceneName + "', skipping save.");
            return;
        }


        if (EditorSettings.get().autoRepackAtlases) {
            repackSceneAtlas(cfg, sceneName, projectDir);
        }
        persistSceneDocument(plan);
    }

    private void persistSceneDocument(SaveExecutionPlan plan) {
        rebuildPlannedScene(plan);
        savePlannedScene(plan);
        if (tileAnimationsMetaDatabase != null) {
            saveTileAnimations(plan);
        }
        Gdx.app.log("SceneManager", "Saved scene '" + plan.sceneName() + "'.");
    }

    /**
     * Saves a scene to the given file.
     *
     * @param world       ECS world
     * @param outFile     output file (for example, scenes/scene1.json)
     * @param contentOnly if true, saves only "scene" content (entities with EntityIndexComponent)
     */
    public static void saveScene(World world, FileHandle outFile, boolean contentOnly) {
        if (world == null) throw new IllegalArgumentException("world is null");
        if (outFile == null) throw new IllegalArgumentException("outFile is null");

        WorldSerializationManager wsm = world.getSystem(WorldSerializationManager.class);
        if (!(wsm.getSerializer() instanceof JsonArtemisSerializer)) {
            JsonArtemisSerializer ser = new JsonArtemisSerializer(world);
            ser.setUsePrototypes(true); // compact
            wsm.setSerializer(ser);
        }

        IntBag entitiesToSave = contentOnly
                ? world.getAspectSubscriptionManager().get(Aspect.all(EntityIndexComponent.class)).getEntities()
                : world.getAspectSubscriptionManager().get(Aspect.all()).getEntities();

        games.pixscape.runtime.loading.ContentLayerValidator.validateWorld(
                world, "Scene '" + outFile.path() + "'");
        games.pixscape.studio.service.spatial.SpatialActorAdmission.requireSceneLighting(world, entitiesToSave);
        PhysicsService.requireJointBodies(world, entitiesToSave, "Scene '" + outFile.path() + "'");

        SaveFileFormat format = new SaveFileFormat(entitiesToSave);
        SceneVolatileStateSnapshot volatileState = clearVolatileSceneStateForSave(world, entitiesToSave);
        Array<TiledGridRuntimeSnapshot> tiledGrids = new Array<>();
        for (int i = 0; i < entitiesToSave.size(); i++) {
            int entity = entitiesToSave.get(i);
            TiledLayerComponent tiles = world.getMapper(TiledLayerComponent.class).getSafe(entity, null);
            if (tiles != null && world.getMapper(TiledMapLayerComponent.class).has(entity)) {
                tiledGrids.add(new TiledGridRuntimeSnapshot(tiles, tiles.projection, tiles.tileWidth, tiles.tileHeight,
                        tiles.originX, tiles.originY));
                tiles.projection = null;
                tiles.tileWidth = 0;
                tiles.tileHeight = 0;
                tiles.originX = 0;
                tiles.originY = 0;
            }
        }
        try {
            StudioIO.writeAtomic(outFile, out -> wsm.save(out, format));
        } finally {
            for (TiledGridRuntimeSnapshot grid : tiledGrids) {
                grid.tiles.projection = grid.projection;
                grid.tiles.tileWidth = grid.width;
                grid.tiles.tileHeight = grid.height;
                grid.tiles.originX = grid.originX;
                grid.tiles.originY = grid.originY;
            }
            volatileState.restore(world);
        }
    }

    private record TiledGridRuntimeSnapshot(TiledLayerComponent tiles,
                                            games.pixscape.runtime.tiled.TiledProjection projection,
                                            int width, int height, float originX, float originY) {
    }

    private static SceneVolatileStateSnapshot clearVolatileSceneStateForSave(World world, IntBag entitiesToSave) {
        ComponentMapper<VisibilityComponent> mVisibility = world.getMapper(VisibilityComponent.class);
        ComponentMapper<PhysicsCompiledFixturesComponent> mCompiled =
                world.getMapper(PhysicsCompiledFixturesComponent.class);

        Array<VisibilityRuntimeSnapshot> visibilityStates = new Array<>();
        Array<CompiledPhysicsSnapshot> compiledStates = new Array<>();

        int[] data = entitiesToSave.getData();
        for (int i = 0, n = entitiesToSave.size(); i < n; i++) {
            int entityId = data[i];

            VisibilityComponent visibility = mVisibility.getSafe(entityId, null);
            if (visibility != null && (!visibility.culledByFrustum || visibility.inView)) {
                visibilityStates.add(new VisibilityRuntimeSnapshot(
                        entityId,
                        visibility.culledByFrustum,
                        visibility.inView
                ));
                visibility.culledByFrustum = true;
                visibility.inView = false;
            }

            PhysicsCompiledFixturesComponent compiled =
                    mCompiled.getSafe(entityId, null);
            if (compiled != null) {
                Array<CompiledFixtureData> fixtures =
                        new Array<>(true, compiled.fixtures.size, CompiledFixtureData.class);
                for (int fixtureIndex = 0;
                     fixtureIndex < compiled.fixtures.size;
                     fixtureIndex++) {
                    fixtures.add(compiled.fixtures.get(fixtureIndex).copy());
                }
                compiledStates.add(new CompiledPhysicsSnapshot(
                        entityId, fixtures, compiled.generation, compiled.valid));
                mCompiled.remove(entityId);
            }

        }

        return new SceneVolatileStateSnapshot(
                visibilityStates, compiledStates);
    }

    private record SceneVolatileStateSnapshot(
            Array<VisibilityRuntimeSnapshot> visibilityStates,
            Array<CompiledPhysicsSnapshot> compiledStates) {
        void restore(World world) {
            ComponentMapper<VisibilityComponent> mVisibility = world.getMapper(VisibilityComponent.class);
            ComponentMapper<PhysicsCompiledFixturesComponent> mCompiled =
                    world.getMapper(PhysicsCompiledFixturesComponent.class);

            for (VisibilityRuntimeSnapshot snapshot : visibilityStates) {
                VisibilityComponent visibility = mVisibility.getSafe(snapshot.entityId(), null);
                if (visibility == null) continue;
                visibility.culledByFrustum = snapshot.culledByFrustum();
                visibility.inView = snapshot.inView();
            }

            for (CompiledPhysicsSnapshot snapshot : compiledStates) {
                PhysicsCompiledFixturesComponent compiled =
                        mCompiled.create(snapshot.entityId());
                compiled.fixtures.clear();
                for (int i = 0; i < snapshot.fixtures().size; i++) {
                    compiled.fixtures.add(snapshot.fixtures().get(i).copy());
                }
                compiled.generation = snapshot.generation();
                compiled.valid = snapshot.valid();
            }

        }
    }

    private record CompiledPhysicsSnapshot(
            int entityId,
            Array<CompiledFixtureData> fixtures,
            int generation,
            boolean valid) {
    }


    private record VisibilityRuntimeSnapshot(int entityId, boolean culledByFrustum, boolean inView) {
    }

    /**
     * Saves only the Studio project file (<projectName>.json).
     */
    private void saveProjectFile(ProjectConfig cfg) {
        invalidateRuntimeExport();
        if (cfg == null) return;

        String projectName = cfg.projectFileName;
        if (projectName == null || projectName.isEmpty()) {
            Gdx.app.error("SceneManager", "saveProjectFile: invalid projectName, skipping.");
            return;
        }
        try {
            requireValidExportRootOrThrow(cfg, "saveProjectFile");
        } catch (IllegalStateException ex) {
            Gdx.app.error("SceneManager", ex.getMessage());
            EventFlow.i().publish(new EventFlow.LogMessage(ex.getMessage()));
            StudioLog.warn(ex.getMessage());
            return;
        }

        FileHandle projectFile = studioProjectFile(cfg);

        ProjectConfig.ProjectIO.saveProject(cfg, projectFile);
        recentProjectsService.addRecentProject(projectFile.path());

        String log = "saveProjectFile: project '" + projectName + "' saved.";
        Gdx.app.log("SceneManager", log);
        EventFlow.i().publish(new EventFlow.LogMessage(log));
    }

    // ---------------------------------------------------------------------
    // ATLAS INPUT / ATLAS REPACK
    // ---------------------------------------------------------------------

    public void requestAsyncPack(String sceneTag) {
        atlasStudioService.requestAsyncPack(sceneTag);
    }

    public Map<String, Set<String>> validateClipboardAssets(String tag,
                                                           games.pixscape.studio.service.entitygraph.EntityGraph graph) {
        try {
            return sceneAtlasInputService.validateClipboard(graph, StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()),
                    tag, assetMetaDatabase, tileAnimationsMetaDatabase);
        } catch (com.badlogic.gdx.utils.GdxRuntimeException invalid) {
            throw new IllegalArgumentException(invalid.getMessage(), invalid);
        }
    }

    /** Cold image replacement/undo boundary; atlas membership follows the complete authored Scene. */
    public void refreshSceneTextureAtlas(World world, SceneMeta scene, String sceneTag) {
        refreshSceneTextureAtlas(world, scene, sceneTag, true);
    }

    public void refreshSceneTextureAtlas(World world, SceneMeta scene, String sceneTag, boolean force) {
        if (sceneTag == null || sceneTag.isBlank()) {
            return; // Standalone Game Object documents borrow project images without owning a Scene atlas.
        }
        ProjectConfig cfg = ProjectConfig.getInstance();
        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        try {
            boolean changed = sceneAtlasInputService.selectScene(cfg, world, scene, assetMetaDatabase, tileAnimationsMetaDatabase);
            if (!force && !changed && (atlasStudioService.hasAsyncPackQueuedOrRunningFor(sceneTag)
                    || hasUsableSceneAtlas(projectDir, sceneTag, atlasStudioService))) {
                return;
            }
            atlasStudioService.requestAsyncPack(sceneTag);
        } catch (RuntimeException failure) {
            // Pixels are already resolved and the complete authored change is usable. A derived packing
            // failure must not turn that committed change into an untracked HistoryManager failure.
            Gdx.app.error("SceneManager", "Texture changed, but atlas preparation failed for " + sceneTag, failure);
            EventFlow.i().publish(new EventFlow.LogMessage("Texture changed, but atlas preparation failed: "
                    + failure.getMessage()));
        }
    }

    /** An installed binding can outlive its removal from the pending pack. Ask the projection. */
    public boolean includeAtlasAsset(String tag, int id) {
        if (tag == null || id <= 0) {
            return false;
        }
        var asset = assetMetaDatabase.findById(id);
        if (asset instanceof TileAssetMeta || tileAnimationsById.containsKey(id)) {
            return includeAtlasTiles(tag, IntSet.with(id));
        }
        Set<String> paths = new HashSet<>();
        if (asset instanceof AnimationAssetMeta animation) {
            paths = canvas.getAssetVisualResolver().placementFrames(animation);
            if (paths.isEmpty()) {
                throw new IllegalArgumentException("Missing frames for " + animation.sourceRelPath());
            }
        } else {
            SceneAtlasInputService.addSource(StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()), asset, paths, id);
        }
        return includeAtlasPaths(tag, paths);
    }

    public boolean includeAtlasTiles(String tag, IntSet ids) {
        var dependencies = new TiledSceneDependencies(tag, tileAnimationsById, assetMetaDatabase);
        for (var it = ids.iterator(); it.hasNext; ) {
            dependencies.cell(it.next());
        }
        return includeAtlasSources(tag, WorldAtlasPacker.sources(Set.of(), assetMetaDatabase, dependencies.tiles()));
    }

    public boolean includeAtlasPaths(String tag, Set<String> paths) {
        return includeAtlasSources(tag, WorldAtlasPacker.sources(paths, assetMetaDatabase));
    }

    private boolean includeAtlasSources(String tag, List<WorldAtlasPacker.Source> sources) {
        var cfg = ProjectConfig.getInstance();
        var project = StudioFs.requireStudioProjectDir(cfg);
        if (!sceneAtlasInputService.hasProjection(project, tag)) {
            var owner = canvas.findAtlasOwner(tag);
            sceneAtlasInputService.selectScene(cfg, owner.world(), owner.sceneMeta(), assetMetaDatabase, tileAnimationsMetaDatabase);
        }
        return sceneAtlasInputService.include(project, tag, sources)
                || (!atlasStudioService.hasAsyncPackQueuedOrRunningFor(tag)
                && sceneAtlasInputService.publishedPlan(project, tag) == null);
    }

    public boolean addRuntimeAvailableGameObject(String gameObjectId) {
        return changeRuntimeAvailability(meta -> runtimeAvailabilityService.addGameObject(meta, gameObjectId));
    }

    public boolean addRuntimeAvailableSprite(int assetId) {
        return changeRuntimeAvailability(meta -> runtimeAvailabilityService.addSprite(meta, assetId));
    }

    public boolean removeRuntimeAvailableSprite(int assetId) {
        return changeRuntimeAvailability(meta -> runtimeAvailabilityService.removeSprite(meta, assetId));
    }

    public boolean addRuntimeAvailableAnimation(int assetId) {
        return changeRuntimeAvailability(meta -> runtimeAvailabilityService.addAnimation(meta, assetId));
    }

    public boolean removeRuntimeAvailableAnimation(int assetId) {
        return changeRuntimeAvailability(meta -> runtimeAvailabilityService.removeAnimation(meta, assetId));
    }

    public boolean addRuntimeAvailableParticle(String effectPath) {
        return changeRuntimeAvailability(meta -> runtimeAvailabilityService.addParticle(meta, effectPath));
    }

    public boolean removeRuntimeAvailableParticle(String effectPath) {
        return changeRuntimeAvailability(meta -> runtimeAvailabilityService.removeParticle(meta, effectPath));
    }

    public boolean removeRuntimeAvailableGameObject(String gameObjectId) {
        return changeRuntimeAvailability(meta -> runtimeAvailabilityService.removeGameObject(meta, gameObjectId));
    }

    public boolean addRuntimeAvailableTiledAnimation(int tileAnimationId) {
        return changeRuntimeAvailability(meta -> runtimeAvailabilityService.addTiledAnimation(meta, tileAnimationId));
    }

    public boolean removeRuntimeAvailableTiledAnimation(int tileAnimationId) {
        return changeRuntimeAvailability(meta -> runtimeAvailabilityService.removeTiledAnimation(meta, tileAnimationId));
    }

    public boolean addRuntimeAvailableTiledTile(int tileAssetId) {
        return changeRuntimeAvailability(meta -> runtimeAvailabilityService.addTiledTile(meta, tileAssetId));
    }

    public boolean removeRuntimeAvailableTiledTile(int tileAssetId) {
        return changeRuntimeAvailability(meta -> runtimeAvailabilityService.removeTiledTile(meta, tileAssetId));
    }

    public void deleteProjectAssets(Array<Integer> assetIds) {
        if (assetIds == null || assetIds.size == 0) {
            return;
        }

        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) {
            throw new IllegalStateException("No project is loaded.");
        }

        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle assetsFile = projectDir.child(StudioFs.FILE_ASSETS_JSON);
        var catalog = AssetMetaDatabase.load(assetsFile);
        Array<AssetMeta> metasToDelete = resolveAssetsForDeletion(assetIds, catalog);
        if (metasToDelete.size == 0) {
            return;
        }
        invalidateRuntimeExport();

        var selected = new IntSet();
        for (AssetMeta meta : metasToDelete) {
            if (meta.type() != AssetType.FONT && meta.type() != AssetType.SKIN) {
                selected.add(meta.id());
            }
        }
        AssetUsageScanner usageScanner = new AssetUsageScanner(
                selected.isEmpty() ? null : sceneContext().world(),
                cfg,
                catalog,
                app.getEditorDocumentManager().documents().stream()
                        .filter(HudScreenEditorDocument.class::isInstance)
                        .map(HudScreenEditorDocument.class::cast).toList()
        );
        var usages = usageScanner.scanAssets(metasToDelete, openSceneContexts().values());
        for (AssetMeta meta : metasToDelete) {
            var usage = usages.get(meta);
            if (usage.used()) {
                throw new AssetUsageScanner.AssetDeletionRejectedException(buildAssetInUseMessage(meta, usage));
            }
        }
        if (!selected.isEmpty()) {
            AssetUsageScanner.requireUnusedByModels(cfg, catalog, selected);
        }

        var removals = prepareAvailabilityRemoval(cfg, scene ->
                runtimeAvailabilityService.removeDeletedAssets(scene, metasToDelete));
        assetMetaDatabase = catalog;
        for (AssetMeta meta : metasToDelete) {
            deleteAssetSource(projectDir, meta);
            assetMetaDatabase.removeById(meta.id());
        }

        assetMetaDatabase.save(assetsFile);
        if (canvas.getAttachedSceneContext() != null) markCurrentSceneSaveRequired();
        StandaloneTextureCache.clear(true);
        canvas.invalidateStandaloneAssetVisuals();

        persistRuntimeAvailabilityRemoval(cfg, removals);
        refreshAssetsPanel();
        app.getHudEditorSession().refreshAssetOptions();
    }

    private Array<AssetMeta> resolveAssetsForDeletion(Array<Integer> assetIds, AssetMetaDatabase catalog) {
        Array<AssetMeta> metas = new Array<>();
        HashSet<Integer> seen = new HashSet<>();

        for (Integer assetId : assetIds) {
            if (!seen.add(assetId)) {
                continue;
            }

            AssetMeta meta = assetId == null ? null : catalog.findById(assetId);
            if (meta == null) {
                throw new AssetUsageScanner.AssetDeletionRejectedException("Asset metadata not found for id: " + assetId);
            }
            if (meta.sourceRelPath() == null || meta.sourceRelPath().isBlank()) {
                throw new AssetUsageScanner.AssetDeletionRejectedException(
                        "Cannot delete asset without a source path: " + meta.logicalPath());
            }
            if (catalog.sourceOwnerCount(meta.sourceRelPath()) > 1) {
                throw new AssetUsageScanner.AssetDeletionRejectedException(
                        "Cannot delete a shared original: " + meta.sourceRelPath());
            }
            metas.add(meta);
        }

        return metas;
    }

    private void deleteAssetSource(FileHandle projectDir, AssetMeta meta) {
        FileHandle file = projectDir.child(meta.sourceRelPath());
        if (meta.type() == AssetType.FONT || meta.type() == AssetType.SKIN) file = file.parent();
        if (!file.exists()) {
            return;
        }

        if (file.isDirectory()) {
            file.deleteDirectory();
        } else {
            file.delete();
        }

        if (file.exists()) {
            throw new IllegalStateException("Failed to delete asset source: " + meta.sourceRelPath());
        }
    }

    private String buildAssetInUseMessage(AssetMeta meta, AssetUsageScanner.AssetUsageReport usage) {
        StringBuilder message = new StringBuilder();
        message.append("Cannot delete asset \"")
                .append(meta.logicalPath() != null ? meta.logicalPath() : meta.id())
                .append("\" because it is still used in the project.");

        if (usage.sceneNames().notEmpty()) {
            message.append(" Used in scene").append(usage.sceneNames().size > 1 ? "s: " : ": ")
                    .append(usage.sceneNames().toString(", "));
        }
        if (usage.documentNames().notEmpty()) {
            message.append(" Used in HUD document").append(usage.documentNames().size > 1 ? "s: " : ": ")
                    .append(usage.documentNames().toString(", "));
        }
        return message.toString();
    }

    private boolean changeRuntimeAvailability(java.util.function.Predicate<SceneMeta> change) {
        var cfg = ProjectConfig.getInstance();
        var scene = cfg == null ? null : cfg.getCurrentSceneMeta();
        if (scene == null) {
            return false;
        }
        var previous = runtimeAvailabilityService.data(scene);
        var draft = runtimeAvailabilityService.draft(scene);
        if (!change.test(draft)) {
            return false;
        }
        scene.runtimeAvailability = draft.runtimeAvailability;
        boolean changed;
        try {
            changed = selectCurrentScene(cfg);
        } catch (RuntimeException failure) {
            scene.runtimeAvailability = previous;
            throw failure;
        }
        markCurrentSceneSaveRequired();
        saveProjectFile(cfg);
        requestAvailabilityPack(cfg, changed);
        return true;
    }

    private Map<SceneMeta, SceneRuntimeAvailabilityData> prepareAvailabilityRemoval(
            ProjectConfig cfg, java.util.function.Predicate<SceneMeta> remove) {
        atlasStudioService.requireWritableSources();
        var project = StudioFs.requireStudioProjectDir(cfg);
        var removals = new LinkedHashMap<SceneMeta, SceneRuntimeAvailabilityData>();
        for (String name : cfg.getSceneNames()) {
            var scene = cfg.getSceneMeta(name);
            var draft = runtimeAvailabilityService.draft(scene);
            if (remove.test(draft)) {
                removals.put(scene, draft.runtimeAvailability);
            }
        }
        for (var scene : removals.keySet()) {
            sceneAtlasInputService.invalidate(project, cfg.canonicalSceneTagFor(scene), Set.of());
        }
        return removals;
    }

    private void persistRuntimeAvailabilityRemoval(ProjectConfig cfg, Map<SceneMeta, SceneRuntimeAvailabilityData> removals) {
        if (removals.isEmpty()) {
            return;
        }
        removals.forEach((scene, data) -> scene.runtimeAvailability = data);
        // The catalog deletion has already committed. Persist the matching references
        // even if maintenance of the derived atlas subsequently fails.
        saveProjectFile(cfg);
        var active = canvas.getAttachedSceneContext();
        if (active == null) {
            return;
        }
        active.markExplicitSaveRequired();
        if (removals.containsKey(active.sceneMeta()) && active.sceneMeta() == cfg.getCurrentSceneMeta()) {
            requestAvailabilityPack(cfg, selectCurrentScene(cfg));
        }
    }

    private boolean selectCurrentScene(ProjectConfig cfg) {
        return sceneAtlasInputService.selectScene(cfg, sceneContext().world(), cfg.getCurrentSceneMeta(),
                assetMetaDatabase, tileAnimationsMetaDatabase);
    }

    private void requestAvailabilityPack(ProjectConfig cfg, boolean changed) {
        if (changed) {
            atlasStudioService.requestAsyncPack(cfg.canonicalSceneTagCurrent(),
                    AsyncAtlasRepackCoordinator.RepackReason.GENERIC);
        }
    }

    private void maybeRepackAtlas(SaveExecutionPlan plan) {
        requireSavePlanCurrent(plan);
        if (!plan.hasSceneToSave()) return;
        if (!EditorSettings.get().autoRepackAtlases) return;

        String canonicalTag = plan.canonicalTag();
        if (canonicalTag == null || canonicalTag.isBlank()) return;

        if (canReuseForSave(plan)) {
            logSaveAtlasRepackSkipped(canonicalTag);
            return;
        }

        SceneAtlasLoaderService.packSceneAtlas(plan.cfg(), canonicalTag, plan.studioDir(), sceneAtlasInputService);

        SceneAtlasLoaderService.loadSceneAtlas(
                plan.cfg(),
                canonicalTag,
                plan.studioDir(),
                canvas
        );
    }

    private void maybeRepackAtlasAsync(SaveExecutionPlan plan,
                                       SaveProgressRunner.ProgressHandle progress,
                                       Runnable onDone,
                                       java.util.function.Consumer<Throwable> onError) {
        requireSavePlanCurrent(plan);
        if (!plan.hasSceneToSave() || !EditorSettings.get().autoRepackAtlases) {
            progress.update(0.60f, "Atlas packing skipped");
            onDone.run();
            return;
        }

        String canonicalTag = plan.canonicalTag();
        if (canonicalTag == null || canonicalTag.isBlank()) {
            progress.update(0.60f, "Atlas unchanged");
            onDone.run();
            return;
        }

        if (canReuseForSave(plan)) {
            progress.update(0.60f, "Atlas unchanged");
            logSaveAtlasRepackSkipped(canonicalTag);
            onDone.run();
            return;
        }

        long generation = atlasStudioService.currentPackGeneration();
        boolean pending = atlasStudioService.hasAsyncPackQueuedOrRunningFor(canonicalTag);
        boolean replace = pending && !atlasStudioService.pendingMatches(plan.source(), generation);
        if (!pending || replace) {
            generation = atlasStudioService.requestAsyncPack(canonicalTag, AsyncAtlasRepackCoordinator.RepackReason.SAVE);
        }
        waitForAsyncPackCompletion(plan, canonicalTag, generation, replace, progress, onDone, onError);
    }

    private boolean canReuseForSave(SaveExecutionPlan plan) {
        sceneAtlasInputService.selectScene(plan.cfg(), plan.sourceWorld(), plan.source().sceneMeta(),
                assetMetaDatabase, tileAnimationsMetaDatabase);
        return !atlasStudioService.hasAsyncPackQueuedOrRunningFor(plan.canonicalTag())
                && hasUsableSceneAtlas(plan.studioDir(), plan.canonicalTag(), atlasStudioService);
    }

    static boolean hasUsableSceneAtlas(FileHandle studioDir,
                                       String sceneTag,
                                       AtlasStudioService atlasStudioService) {
        if (studioDir == null || sceneTag == null || sceneTag.isBlank()) return false;
        if (atlasStudioService == null || atlasStudioService.getAtlas(sceneTag) == null) return false;

        FileHandle atlasesDir = studioDir.child(StudioFs.DIR_ATLASES);
        FileHandle atlasFile = atlasesDir.child(StudioFs.withExt(sceneTag, StudioFs.EXT_ATLAS));
        if (!atlasFile.exists() || atlasFile.isDirectory() || atlasFile.length() <= 0L) return false;

        var plan = atlasStudioService.inputService().publishedPlan(studioDir, sceneTag);
        return plan != null && plan.pages().values().stream().allMatch(Files::isRegularFile);
    }

    private static void logSaveAtlasRepackSkipped(String sceneTag) {
        Gdx.app.log("AtlasStudioService",
                "Save atlas repack skipped scene=" + sceneTag
                        + " planReused=true");
    }

    private void waitForAsyncPackCompletion(SaveExecutionPlan plan, String canonicalTag,
                                            long generation, boolean replacement,
                                            SaveProgressRunner.ProgressHandle progress,
                                            Runnable onDone,
                                            java.util.function.Consumer<Throwable> onError) {
        try {
            requireSavePlanCurrent(plan);
            atlasStudioService.updateAsyncPack();
            atlasStudioService.applyIfPackReady();

            long currentGeneration = atlasStudioService.currentPackGeneration();
            if (currentGeneration != generation) {
                if (!canonicalTag.equals(atlasStudioService.currentPackSceneTag())) {
                    throw new CancellationException("Atlas pack for scene '" + canonicalTag
                            + "' was superseded by another scene");
                }
                generation = currentGeneration;
                replacement = true;
            }

            if (packPublishedOrThrow(canonicalTag, generation,
                    atlasStudioService.lastPackCompletion(),
                    atlasStudioService.hasAsyncPackQueuedOrRunningFor(canonicalTag))) {
                progress.update(0.60f, "Atlas published");
                onDone.run();
                return;
            }

            var sample = atlasStudioService.packProgress(plan.source(), generation);
            if (sample == null) {
                throw new CancellationException("Atlas owner changed before save publication: " + canonicalTag);
            }
            String label = sample.message();
            if (replacement && sample.phase() == AtlasPackProgress.Phase.WAITING) {
                label = "Atlas changed. Waiting for new pack...";
            }
            progress.update(.25f + .35f * sample.fraction(), label);

            final boolean replaced = replacement;
            final long awaitedGeneration = generation;
            // Save completion must advance while libGDX's lifecycle Timer is paused.
            // Like the other save steps, poll on the application's next runnable cycle.
            Gdx.app.postRunnable(() -> waitForAsyncPackCompletion(
                    plan, canonicalTag, awaitedGeneration, replaced, progress, onDone, onError));
        } catch (Throwable t) {
            if (onError != null) {
                onError.accept(t);
            } else {
                Gdx.app.error("SceneManager", "Async atlas save step failed", t);
            }
        }
    }

    static boolean packPublishedOrThrow(String sceneTag, long generation,
                                        AtlasStudioService.PackCompletion completion,
                                        boolean pending) {
        if (completion != null && completion.generation() == generation
                && sceneTag.equals(completion.sceneTag())) {
            if (completion.failure() != null) throw new IllegalStateException(
                    "Atlas pack failed for scene '" + sceneTag + "' generation " + generation,
                    completion.failure());
            return true;
        }
        if (!pending) throw new IllegalStateException("Atlas pack ended without publication for scene '"
                + sceneTag + "' generation " + generation);
        return false;
    }

    private void repackSceneAtlas(ProjectConfig cfg,
                                  String sceneName,
                                  FileHandle projectDir) {
        if (cfg == null) return;
        if (projectDir == null) return;
        if (sceneName == null || sceneName.isBlank()) return;

        String canonicalTag = cfg.canonicalSceneTag(sceneName);
        if (canonicalTag == null || canonicalTag.isBlank()) {
            Gdx.app.error("SceneManager",
                    "repackSceneAtlas: unable to determine the canonical tag for '" + sceneName + "'");
            return;
        }

        selectCurrentScene(cfg);
        if (!atlasStudioService.hasAsyncPackQueuedOrRunningFor(canonicalTag)
                && hasUsableSceneAtlas(projectDir, canonicalTag, atlasStudioService)) {
            logSaveAtlasRepackSkipped(canonicalTag);
            return;
        }

        SceneAtlasLoaderService.packSceneAtlas(cfg, canonicalTag, projectDir, sceneAtlasInputService);

        reloadAtlasAndRebind(cfg, canonicalTag, projectDir);

        GpuSnapshotManager snapshotManager = canvas.getGpuSnapshotManager();
        if (snapshotManager != null) {
            snapshotManager.markDirty(canonicalTag, "scene-repack-complete");
        }

        refreshAssetsPanel();

        Gdx.app.log("SceneManager", "Repack complete: " + canonicalTag);
    }

    private void reloadAtlasAndRebind(ProjectConfig cfg,
                                      String canonicalTag,
                                      FileHandle projectDir) {
        rebuildRenderRuntimeForScene(cfg, canonicalTag, projectDir);
    }

    // ---------------------------------------------------------------------
    // RENDER REBUILD PIPELINE
    // ---------------------------------------------------------------------

    private void rebuildSparseFromDense() {
        rebuildSparseFromDense(sceneContext().world());
    }

    static void rebuildSparseFromDense(World world) {
        ComponentMapper<TiledLayerComponent> mTiled =
                world.getMapper(TiledLayerComponent.class);

        IntBag bag = world.getAspectSubscriptionManager()
                .get(Aspect.all(TiledLayerComponent.class))
                .getEntities();

        int[] dataArr = bag.getData();

        for (int i = 0; i < bag.size(); i++) {

            int e = dataArr[i];
            TiledLayerComponent tiled = mTiled.get(e);
            if (tiled == null || tiled.data == null) continue;

            tiled.spatialEnabled = tiled.data.spatialEnabled;
            tiled.defaultTileAltitude = tiled.data.defaultTileAltitude;
            tiled.defaultTileHeight = tiled.data.defaultTileHeight;

            tiled.ensureSparseTileStorageConsistency();
            tiled.tileXs.clear();
            tiled.tileYs.clear();
            tiled.tileAssetIds.clear();
            tiled.tileTransformFlags.clear();
            // The sparse order can change after any brush edit. Rebuild overrides by cell.
            tiled.tileAltitudes = null;
            tiled.tileHeights = null;
            tiled.tileSpatialFlags = null;
            tiled.tileSpatialOverrides = null;
            boolean hasOverrides = false;

            var chunks = tiled.data.getChunks();

            while (chunks.hasNext()) {
                var chunk = chunks.next();

                for (int ly = 0; ly < chunk.chunkHeight; ly++) {
                    for (int lx = 0; lx < chunk.chunkWidth; lx++) {

                        int assetId = chunk.get(lx, ly);
                        boolean override = chunk.hasSpatialOverride(lx, ly);
                        if (assetId == 0 && !override) {
                            continue;
                        }
                        hasOverrides |= override;

                        int gx = chunk.chunkX * tiled.data.chunkSize + lx;
                        int gy = chunk.chunkY * tiled.data.chunkSize + ly;
                        byte flags = TileTransformFlags.sanitize(chunk.transformFlags[ly * chunk.chunkWidth + lx]);

                        tiled.tileXs.add(gx);
                        tiled.tileYs.add(gy);
                        tiled.tileAssetIds.add(assetId);
                        tiled.tileTransformFlags.add(flags);
                    }
                }
            }
            if (hasOverrides) {
                // Allocate once at the final size, even if the only explicit value is zero.
                tiled.ensureSparseSpatialStorage();
                for (int tile = 0; tile < tiled.tileAssetIds.size; tile++) {
                    int x = tiled.tileXs.get(tile);
                    int y = tiled.tileYs.get(tile);
                    if (tiled.data.hasTileSpatialOverride(x, y)) {
                        tiled.setSparseSpatialOverride(tile, tiled.data.getTileAltitude(x, y),
                                tiled.data.getTileHeight(x, y), tiled.data.getTileSpatialFlags(x, y));
                    }
                }
            }
        }
    }

    private void rebuildRenderRuntimeForScene(ProjectConfig cfg,
                                              String canonicalTag,
                                              FileHandle projectDir) {
        long diagnosticStarted = games.pixscape.studio.service.StartupDiagnostics.start();
        if (canonicalTag == null || canonicalTag.isBlank()) return;

        publishStudioAssetMetadata(projectDir);

        if (activatingProject != null && activatingProject.uploaded != null) {
            PreparedAtlasPublication.Uploaded uploaded = activatingProject.uploaded;
            activatingProject.uploaded = null;
            try (uploaded) {
                if (opening == null || opening.prepared != activatingProject || opening.cancelled
                        || uploaded.generation() != opening.generation || cfg != ProjectConfig.getInstance()
                        || cfg != activatingProject.context.config() || !canonicalTag.equals(uploaded.sceneTag())) {
                    throw new IllegalStateException("Stale project atlas publication");
                }
                atlasStudioService.publishLoadedAtlas(uploaded);
                if (!canvas.getGpuSnapshotManager().publishPreparedSnapshot(canonicalTag,
                        uploaded.generation(), opening.generation, uploaded)) {
                    throw new IllegalStateException("Project snapshot became stale during publication");
                }
                canvas.synchronizeAtlasPublication(sceneContext());
                rebindTiles();
                canvas.refreshProjectBoundServices(true);
            }
        } else {
            SceneAtlasLoaderService.loadSceneAtlas(cfg, canonicalTag, projectDir, canvas);
            rebindTiles();
            canvas.refreshProjectBoundServices();
        }
        sceneAtlasInputService.resumeInstalled(projectDir, canonicalTag, atlasStudioService.getAtlas(canonicalTag));
        games.pixscape.studio.service.StartupDiagnostics.record("render-runtime", diagnosticStarted);

    }

    private void publishStudioAssetMetadata(FileHandle projectDir) {
        if (assetMetaDatabase == null && projectDir != null) {
            FileHandle assetsFile = projectDir.child(StudioFs.FILE_ASSETS_JSON);
            if (assetsFile.exists()) {
                assetMetaDatabase = AssetMetaDatabase.load(assetsFile);
            }
        }
        canvas.publishAssetMetaDatabase(assetMetaDatabase);
    }

    private void rebindTiles() {
        World world = sceneContext().world();
        ComponentMapper<TiledLayerComponent> mTiled =
                world.getMapper(TiledLayerComponent.class);

        IntBag bag = world.getAspectSubscriptionManager()
                .get(Aspect.all(TiledLayerComponent.class))
                .getEntities();

        int[] data = bag.getData();

        for (int i = 0; i < bag.size(); i++) {
            TiledLayerComponent tiled = mTiled.get(data[i]);
            if (tiled != null && tiled.data != null) {
                tiled.data.markAllChunksContentDirty();
            }
        }
    }

    private void refreshParticleEffectsRoot(ProjectConfig cfg) {
        var particleSystem = sceneContext().world().getSystem(RenderParticleSyncSystem.class);
        if (particleSystem == null) return;

        FileHandle effectsRoot = null;
        if (cfg != null && cfg.projectFileName != null && !cfg.projectFileName.isBlank()) {
            effectsRoot = StudioFs.requireStudioProjectDir(cfg).child(StudioFs.DIR_ORIG_EFFECTS);
        }
        particleSystem.setEffectsRoot(effectsRoot);
    }

    private void applyProjectFixedSettings(ProjectConfig cfg) {
        if (cfg == null) return;

        atlasStudioService.setSceneFilters(cfg.sceneFilters());

        // shaders root = project STUDIO directory
        FileHandle shadersRoot = StudioFs.requireStudioProjectDir(cfg);
        games.pixscape.studio.helper.BundledMaterialUpgrade.upgrade(shadersRoot.child(StudioFs.DIR_ORIG_SHADERS));
        ShaderRegistry.reloadForProject(shadersRoot, StudioFs.DIR_ORIG_SHADERS);
        ShaderRegistry.saveProjectIndices();
        EventFlow.i().publish(new EventFlow.ShaderListChanged(EventFlow.tag(this)));

        // MSAA (restart required)
        int projSamples = cfg.glSamples;
        int editorSamples = EditorSettings.get().msaaSamples;
        if (editorSamples != projSamples) {
            EditorSettings.get().msaaSamples = projSamples;
            EditorSettings.save();
            String msg = "Project MSAA is " + projSamples + "x. Restart the studio to apply.";
            Gdx.app.log("SceneService", msg);
            EventFlow.i().publish(new EventFlow.LogMessage(msg));
        }
    }

    // ---------------------------------------------------------------------
    // CHANGE / CREATE / DELETE SCENE
    // ---------------------------------------------------------------------

    public void changeSceneNow(String sceneName) {
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) return;
        if (sceneName == null || sceneName.isBlank()) return;

        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        try {
            loadScene(cfg, sceneName, projectDir);
            sceneMetaBridge.pushCurrentSceneMetaToUI();
            StudioLog.info("Scene opened: " + sceneName);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to open scene '" + sceneName + "'.", ex);
        }
    }

    public void createNewScene(String desiredSceneName) {
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) {
            cfg = new ProjectConfig();
            cfg.projectFileName = "Untitled";
            ProjectConfig.setInstance(cfg);
        }

        String sceneName = cfg.uniqueSceneName(desiredSceneName);
        String previousSceneName = cfg.getCurrentSceneName();
        SceneEditorContext previousContext = canvas.getAttachedSceneContext();
        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        String createdSceneFileName = null;
        SceneEditorContext candidate = null;
        try {
            // fileName is managed by nextSceneIndex in ProjectConfig
            cfg.createSceneMeta(sceneName);
            SceneMeta meta = cfg.getSceneMeta(sceneName);
            createdSceneFileName = (meta != null) ? meta.getFile() : null;

            FileHandle atlasesDir = projectDir.child(StudioFs.DIR_ATLASES);
            atlasesDir.mkdirs();

            String canonicalTag = cfg.canonicalSceneTagFor(meta);
            candidate = canvas.createSceneContext(canonicalTag, meta);
            canvas.attach(candidate);
            candidate.bindSceneIdentity(canonicalTag);
            bindSceneIdentityAuthorities(meta);
            int indexL = candidate.layerService().addLayerTop("Main layer");
            int layerEntityId = candidate.layerService().getLayerEntity(indexL);
            candidate.selectionService().setActivelayerId(layerEntityId);
            candidate.world().process();

            saveCurrentSceneOnly(cfg);
            saveProjectFile(cfg);
            candidate.markSaved();
            app.getEditorDocumentManager().openScene(canonicalTag, sceneName, candidate);
            assertCurrentSceneMetadataIntegrity(cfg, sceneName, "createNewScene");
            sceneMetaBridge.pushCurrentSceneMetaToUI();

            Gdx.graphics.setTitle(STUDIO_TITLE + " (" + cfg.projectTitle + " - " + sceneName + ")");
            StudioLog.info("Scene created: " + sceneName);
            if (previousContext != null && !isDocumentOwned(previousContext)) {
                canvas.releaseSceneContext(previousContext);
                previousContext.dispose();
            }
        } catch (RuntimeException ex) {
            if (isDocumentOwned(candidate)) throw ex;
            if (candidate != null && !candidate.isDisposed()) {
                canvas.releaseSceneContext(candidate);
                candidate.dispose();
            }
            if (previousContext != null && !previousContext.isDisposed()) {
                canvas.attach(previousContext);
            }
            final ProjectConfig rollbackCfg = cfg;
            final String rollbackPreviousSceneName = previousSceneName;
            final String rollbackSceneName = sceneName;
            final String rollbackCreatedSceneFileName = createdSceneFileName;
            final FileHandle rollbackProjectDir = projectDir;
            throw failAfterRollback(
                    "Failed to create scene '" + sceneName + "'.",
                    ex,
                    () -> rollbackSceneCreate(
                            rollbackCfg,
                            rollbackPreviousSceneName,
                            rollbackSceneName,
                            rollbackCreatedSceneFileName,
                            rollbackProjectDir
                    )
            );
        }
    }

    /**
     * Imports and activates a TMX scene after the caller has resolved the current-scene save decision.
     */
    public TmxSceneImportResult importTmxAsNewScene(TmxSceneImportRequest request) {
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) {
            throw new IllegalStateException("No project is loaded.");
        }
        String previousSceneName = cfg.getCurrentSceneName();

        ensureAssetMetaDatabaseLoaded();
        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        atlasStudioService.requireWritableSources();
        TmxSceneImportService importService = new TmxSceneImportService(cfg, projectDir, assetMetaDatabase);
        invalidateRuntimeExport();
        TmxSceneImportResult result = importService.importScene(request);

        if (result.imported()) {
            try {
                activateImportedTmxScene(cfg, projectDir, result);
            } catch (RuntimeException activationFailure) {
                throw recoverTmxImportActivationFailure(
                        result,
                        previousSceneName,
                        activationFailure,
                        () -> restorePreviousSceneAfterTmxActivationFailure(cfg, previousSceneName, projectDir)
                );
            }
        }

        return result;
    }

    /** Cold enumeration for the explicit sprite image selector. */
    public Array<AssetMeta> getImageAssetMetas() {
        ensureAssetMetaDatabaseLoaded();
        Array<AssetMeta> images = new Array<>();
        if (assetMetaDatabase == null) {
            return images;
        }
        for (int i = 0; i < assetMetaDatabase.size(); i++) {
            AssetMeta meta = assetMetaDatabase.assetAt(i);
            if (meta.type() == AssetType.IMAGE && meta.isUserVisible()) {
                images.add(meta);
            }
        }
        images.sort((left, right) -> {
            int byName = AssetDisplayInfo.from(left).displayName()
                    .compareToIgnoreCase(AssetDisplayInfo.from(right).displayName());
            return byName != 0 ? byName : Integer.compare(left.id(), right.id());
        });
        return images;
    }

    public Array<AnimationAssetMeta> getAnimationAssetMetas() {
        ensureAssetMetaDatabaseLoaded();
        Array<AnimationAssetMeta> animations = new Array<>();
        if (assetMetaDatabase == null) return animations;
        for (int i = 0; i < assetMetaDatabase.size(); i++) {
            AssetMeta meta = assetMetaDatabase.assetAt(i);
            if (meta instanceof AnimationAssetMeta animation) animations.add(animation);
        }
        animations.sort((left, right) -> {
            int byName = AssetDisplayInfo.from(left).displayName()
                    .compareToIgnoreCase(AssetDisplayInfo.from(right).displayName());
            return byName != 0 ? byName : Integer.compare(left.id(), right.id());
        });
        return animations;
    }

    public TmxDestination captureTmxDestination() {
        return TmxDestination.capture(app);
    }

    public void importTmxIntoLayerWithProgress(Stage stage, TmxDestination target, TmxImportPlan plan,
                                               String mapName, Runnable success,
                                               java.util.function.Consumer<Throwable> failure) {
        target.validate(app);
        var runner = new SaveProgressRunner(stage, "Importing Tiled map", "Checking destination...");
        Array<SaveProgressRunner.Step> steps = new Array<>();
        steps.add(SaveProgressRunner.Step.sync(0.10f, "Checking destination...", () -> target.validate(app)));
        steps.add(SaveProgressRunner.Step.sync(0.35f, "Importing assets and map hierarchy...",
                () -> importTmxIntoLayer(target, plan, mapName)));
        steps.add(SaveProgressRunner.Step.sync(1.00f, "Import complete", () -> {
        }));
        runner.run(steps, success, failure);
    }

    /** One UI-thread transaction. No event-loop yield between resource publication and history commit. */
    public void importTmxIntoLayer(TmxDestination target, TmxImportPlan plan, String mapName) {
        target.validate(app);
        if (mapName == null || mapName.isBlank()) {
            throw new IllegalArgumentException("Map name is required.");
        }
        ensureAssetMetaDatabaseLoaded();
        var context = target.owner().context();
        atlasStudioService.requireWritableSources();
        var project = StudioFs.requireStudioProjectDir(target.project());
        var previousAnimations = tileAnimationsMetaDatabase;
        int previousSize = assetMetaDatabase.size();
        try (var assets = new TmxProjectAssets(project, assetMetaDatabase, previousAnimations)) {
            var importer = new TmxSceneImportService(target.project(), project, assets.catalog);
            var additions = new SceneMeta();
            var graph = importer.prepareMap(plan, additions, assets.animations, assets.staging,
                    target.tag(), mapName.trim(), target.layerIndex(), nextMapOrder(target));
            target.validate(app);
            invalidateRuntimeExport();
            assets.publish();
            try {
                if (assets.animationsChanged()) {
                    tileAnimationsMetaDatabase = assets.animations;
                    reloadTileAnimationRegistryFromProjectData();
                }
                validateClipboardAssets(target.tag(), graph);
                var insertion = new EntityGraphInstantiationService(target.world(), context.historyManager(),
                        context.identityRegistry(), canvas.getPhysicsService(), () -> target.scene().physicsEnabled);
                var prepared = insertion.prepareMap(graph, target.layerIndex());
                target.validate(app);
                context.historyManager().execute(new ImportTmxMapCommand(context, prepared,
                        additions.runtimeAvailability, atlasStudioService));
                assets.commit();
            } catch (RuntimeException | Error failure) {
                if (tileAnimationsMetaDatabase != previousAnimations) {
                    tileAnimationsMetaDatabase = previousAnimations;
                    reloadTileAnimationRegistryFromProjectData();
                }
                throw failure;
            }
        }
        if (previousSize != assetMetaDatabase.size()) {
            canvas.publishAssetMetaDatabase(assetMetaDatabase);
        }
        refreshAssetsPanel();
    }

    // Append above the existing roots without normalizing their z values or touching child order.
    private static int nextMapOrder(TmxDestination target) {
        var roots = target.world().getAspectSubscriptionManager().get(Aspect.all(EntityIndexComponent.class)
                .exclude(games.pixscape.runtime.component.GameObjectMemberComponent.class)).getEntities();
        var indices = target.world().getMapper(EntityIndexComponent.class);
        int order = 0;
        for (int i = 0; i < roots.size(); i++) {
            var index = indices.get(roots.get(i));
            if (index.layerIndex == target.layerIndex()) {
                order = Math.max(order, Math.incrementExact(index.zIndex));
            }
        }
        return order;
    }

    private void activateImportedTmxScene(ProjectConfig cfg,
                                          FileHandle projectDir,
                                          TmxSceneImportResult result) {
        reloadTileAnimationsFromProject(projectDir);
        loadScene(cfg, result.sceneName(), projectDir);
        SceneEditorContext importedContext = sceneContext();
        IntBag maps = importedContext.world().getAspectSubscriptionManager()
                .get(Aspect.all(games.pixscape.runtime.component.TiledMapComponent.class)).getEntities();
        if (maps.size() != 1) {
            throw new IllegalStateException("TMX import requires one map container.");
        }
        importedContext.historyManager().execute(new games.pixscape.studio.history.commands.ImportTiledMapCommand(
                importedContext.world(), importedContext.historyManager().historyIds(), maps.get(0),
                importedContext.layerService().getTiledAllocatorService()));
        importedContext.historyManager().markSaved();
        canvas.centerCamera();
        assertCurrentSceneMetadataIntegrity(cfg, result.sceneName(), "importTmxAsNewScene");
        sceneMetaBridge.pushCurrentSceneMetaToUI();
        app.getBottomBar().refreshSelectBox();
        refreshAssetsPanel();
        Gdx.graphics.setTitle(STUDIO_TITLE + " (" + cfg.projectTitle + " - " + result.sceneName() + ")");
        StudioLog.info("TMX scene imported: " + result.sceneName());
    }

    private void restorePreviousSceneAfterTmxActivationFailure(ProjectConfig cfg,
                                                               String previousSceneName,
                                                               FileHandle projectDir) {
        if (cfg == null || !hasSceneName(previousSceneName) || cfg.getSceneMeta(previousSceneName) == null) {
            unloadProjectToEmptyEditor();
            return;
        }

        cfg.setCurrentSceneByName(previousSceneName);
        reloadTileAnimationsFromProject(projectDir);
        loadScene(cfg, previousSceneName, projectDir);
        assertCurrentSceneMetadataIntegrity(cfg, previousSceneName, "importTmxAsNewScene.restorePrevious");
        sceneMetaBridge.pushCurrentSceneMetaToUI();
        app.getBottomBar().refreshSelectBox();
        refreshAssetsPanel();
    }

    static IllegalStateException recoverTmxImportActivationFailure(TmxSceneImportResult result,
                                                                   String previousSceneName,
                                                                   RuntimeException activationFailure,
                                                                   Runnable previousSceneRestorer) {
        RuntimeException failure = activationFailure != null
                ? activationFailure
                : new IllegalStateException("TMX import activation failed.");

        boolean rollbackSucceeded = false;
        boolean rollbackAvailable = result != null && result.rollback() != null;
        if (rollbackAvailable) {
            try {
                result.rollback().rollback();
                rollbackSucceeded = true;
            } catch (RuntimeException rollbackFailure) {
                failure = attachRollbackFailure(failure, rollbackFailure);
            }
        }

        boolean previousRestoreAttempted = hasSceneName(previousSceneName) && previousSceneRestorer != null;
        boolean previousRestoreSucceeded = false;
        if (previousRestoreAttempted) {
            try {
                previousSceneRestorer.run();
                previousRestoreSucceeded = true;
            } catch (RuntimeException restoreFailure) {
                failure = attachRollbackFailure(failure, restoreFailure);
            }
        }

        String message;
        if (rollbackSucceeded && previousRestoreSucceeded) {
            message = "TMX scene import activation failed; imported scene was rolled back and previous scene was restored.";
        } else if (rollbackSucceeded) {
            message = "TMX scene import activation failed; imported scene was rolled back.";
        } else if (!rollbackAvailable && previousRestoreSucceeded) {
            message = "TMX scene import activation failed; no import rollback transaction was available, but previous scene was restored.";
        } else if (!rollbackAvailable) {
            message = "TMX scene import activation failed and no import rollback transaction was available.";
        } else {
            message = "TMX scene import activation failed and rollback did not complete.";
        }

        return new IllegalStateException(message, failure);
    }

    public void deleteScene(String sceneName) {
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) return;

        SceneMeta meta = cfg.getSceneMeta(sceneName);
        if (meta == null) return;

        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle scenesDir = projectDir.child(StudioFs.DIR_SCENES);
        FileHandle sceneFile = scenesDir.child(meta.getFile());

        byte[] sceneBackup = ProjectFileCleanupService.snapshotFile(sceneFile);

        String canonicalTag = cfg.canonicalSceneTagFor(meta);
        if (canonicalTag == null || canonicalTag.isBlank()) {
            throw new IllegalStateException("Cannot delete scene: canonical atlas tag is blank.");
        }

        if (AtlasStudioService.isRepackRequired(projectDir, canonicalTag)) {
            // Validate both locations and retain the signal through deletion or rollback of the mirror.
            atlasStudioService.markRepackRequired(projectDir, canonicalTag);
        }
        FileHandle atlasDir = projectDir.child(StudioFs.DIR_ATLASES);
        Array<ProjectFileCleanupService.FileSnapshotEntry> atlasPageBackups =
                ProjectFileCleanupService.snapshotAtlasPages(atlasDir, canonicalTag);

        String previousCurrentSceneName = cfg.getCurrentSceneName();
        boolean wasActive = sceneName.equals(previousCurrentSceneName);

        String nextSceneName = null;
        if (wasActive) {
            Array<String> names = cfg.getSceneNames();
            for (String name : names) {
                if (!sceneName.equals(name)) {
                    nextSceneName = name;
                    break;
                }
            }
        }

        try {
            ProjectFileCleanupService.deleteFileAndBackups(sceneFile);
            ProjectFileCleanupService.deleteSceneAtlasFiles(projectDir, canonicalTag);

            atlasStudioService.unload(canonicalTag);

            cfg.removeSceneMeta(sceneName);
            app.getEditorDocumentManager().closeNow(
                    new games.pixscape.studio.document.EditorDocumentKey(
                            games.pixscape.studio.document.EditorDocumentType.SCENE,
                            canonicalTag));

            if (wasActive) {
                if (nextSceneName == null || cfg.getSceneMeta(nextSceneName) == null) {
                    throw new IllegalStateException(
                            "Cannot delete the active scene: no fallback scene available."
                    );
                }

                saveProjectFile(cfg);
                loadScene(cfg, nextSceneName, projectDir);
                sceneMetaBridge.pushCurrentSceneMetaToUI();
                app.getBottomBar().refreshSelectBox();
            } else {
                saveProjectAndCurrentScene();
            }

            AtlasStudioService.clearRepackRequired(projectDir, canonicalTag);
            StudioLog.info("Scene deleted: " + sceneName);
        } catch (RuntimeException ex) {
            throw failAfterRollback(
                    "Failed to delete scene '" + sceneName + "'.",
                    ex,
                    () -> {
                        rollbackSceneDelete(
                                cfg,
                                sceneName,
                                meta,
                                previousCurrentSceneName,
                                sceneFile,
                                sceneBackup,
                                atlasDir,
                                atlasPageBackups,
                                projectDir
                        );
                    }
            );
        }
    }

    // ---------------------------------------------------------------------
    // SCENE ROLLBACK HELPERS
    // ---------------------------------------------------------------------

    private IllegalStateException failAfterRollback(String baseMessage,
                                                    RuntimeException primaryFailure,
                                                    Runnable rollbackAction) {
        try {
            rollbackAction.run();
            return new IllegalStateException(baseMessage + " Previous stable state was restored.", primaryFailure);
        } catch (RuntimeException rollbackFailure) {
            RuntimeException mergedFailure = attachRollbackFailure(primaryFailure, rollbackFailure);
            try {
                unloadProjectToEmptyEditor();
            } catch (RuntimeException safeFallbackFailure) {
                mergedFailure.addSuppressed(safeFallbackFailure);
            }
            return new IllegalStateException(
                    baseMessage + " Rollback failed; editor was reset to an empty safe state.",
                    mergedFailure
            );
        }
    }

    private void rollbackSceneCreate(ProjectConfig cfg,
                                     String previousSceneName,
                                     String createdSceneName,
                                     String createdSceneFileName,
                                     FileHandle projectDir) {
        if (cfg == null) {
            unloadProjectToEmptyEditor();
            return;
        }

        rollbackSceneCreateState(cfg, previousSceneName, createdSceneName, createdSceneFileName, projectDir);

        if (hasSceneName(previousSceneName)) {
            saveProjectFile(cfg);
            loadScene(cfg, previousSceneName, projectDir);
        } else {
            unloadProjectToEmptyEditor();
            return;
        }

        sceneMetaBridge.pushCurrentSceneMetaToUI();
        app.getBottomBar().refreshSelectBox();
    }

    private void rollbackSceneDelete(ProjectConfig cfg,
                                     String deletedSceneName,
                                     SceneMeta deletedMeta,
                                     String previousCurrentSceneName,
                                     FileHandle deletedSceneFile,
                                     byte[] deletedSceneBackup,
                                     FileHandle atlasDir,
                                     Array<ProjectFileCleanupService.FileSnapshotEntry> atlasPageBackups,
                                     FileHandle projectDir) {
        rollbackDeletedSceneMeta(cfg, deletedSceneName, deletedMeta, previousCurrentSceneName);
        ProjectFileCleanupService.restoreFileFromSnapshot(deletedSceneFile, deletedSceneBackup);
        ProjectFileCleanupService.restoreAtlasPagesFromSnapshot(atlasDir, atlasPageBackups);

        if (cfg == null || previousCurrentSceneName == null || previousCurrentSceneName.isBlank()) {
            unloadProjectToEmptyEditor();
            return;
        }

        cfg.setCurrentSceneByName(previousCurrentSceneName);
        saveProjectFile(cfg);
        loadScene(cfg, previousCurrentSceneName, projectDir);
        sceneMetaBridge.pushCurrentSceneMetaToUI();
        app.getBottomBar().refreshSelectBox();
    }

    static byte[] snapshotFile(FileHandle file) {
        if (file == null || !file.exists() || file.isDirectory()) return null;
        return file.readBytes();
    }

    static RuntimeException attachRollbackFailure(RuntimeException primaryFailure, RuntimeException rollbackFailure) {
        if (primaryFailure != null && rollbackFailure != null) {
            primaryFailure.addSuppressed(rollbackFailure);
        }
        return primaryFailure;
    }

    static void rollbackCreatedSceneMeta(ProjectConfig cfg, String createdSceneName) {
        if (cfg == null || createdSceneName == null || createdSceneName.isBlank()) return;
        cfg.removeSceneMeta(createdSceneName);
    }

    static void assertCurrentSceneMetadataIntegrity(ProjectConfig cfg, String expectedSceneName, String operation) {
        if (cfg == null) throw new IllegalStateException(operation + ": ProjectConfig is null.");
        if (expectedSceneName == null || expectedSceneName.isBlank()) {
            throw new IllegalStateException(operation + ": expected scene name is blank.");
        }
        String currentSceneName = cfg.getCurrentSceneName();
        if (!expectedSceneName.equals(currentSceneName)) {
            throw new IllegalStateException(
                    operation + ": current scene mismatch (expected '" + expectedSceneName
                            + "', got '" + currentSceneName + "').");
        }
        SceneMeta currentMeta = cfg.getCurrentSceneMeta();
        if (currentMeta == null) {
            throw new IllegalStateException(operation + ": current scene meta is missing for '" + expectedSceneName + "'.");
        }
        if (!expectedSceneName.equals(currentMeta.getName())) {
            throw new IllegalStateException(
                    operation + ": current scene meta name mismatch (expected '" + expectedSceneName
                            + "', got '" + currentMeta.getName() + "').");
        }
    }

    static boolean rollbackSceneSwitchConfigPointer(ProjectConfig cfg, String previousSceneName) {
        if (cfg == null || !hasSceneName(previousSceneName)) return false;
        cfg.setCurrentSceneByName(previousSceneName);
        return true;
    }

    static void rollbackSceneCreateState(ProjectConfig cfg,
                                         String previousSceneName,
                                         String createdSceneName,
                                         String createdSceneFileName,
                                         FileHandle projectDir) {
        if (cfg == null) return;
        rollbackCreatedSceneMeta(cfg, createdSceneName);
        if (projectDir != null && hasSceneName(createdSceneFileName)) {
            FileHandle createdSceneFile = projectDir.child(StudioFs.DIR_SCENES).child(createdSceneFileName);
            if (createdSceneFile.exists()) createdSceneFile.delete();
        }
        if (hasSceneName(previousSceneName)) {
            cfg.setCurrentSceneByName(previousSceneName);
        }
    }

    static void rollbackDeletedSceneMeta(ProjectConfig cfg,
                                         String deletedSceneName,
                                         SceneMeta deletedMeta,
                                         String previousCurrentSceneName) {
        if (cfg == null || deletedMeta == null || deletedSceneName == null || deletedSceneName.isBlank()) return;
        cfg.getScenesMap().put(deletedSceneName, deletedMeta);
        if (previousCurrentSceneName != null && !previousCurrentSceneName.isBlank()) {
            cfg.setCurrentSceneByName(previousCurrentSceneName);
        }
    }

    private static boolean hasSceneName(String sceneName) {
        return sceneName != null && !sceneName.isBlank();
    }

    // ---------------------------------------------------------------------
    // TILE ANIMATIONS
    // ---------------------------------------------------------------------

    private void reloadTileAnimationsFromProject(FileHandle projectDir) {
        tileAnimationHistory(); // Release prior-project command snapshots at the load boundary.
        tileAnimationsMetaDatabase = TileAnimationsIO.load(
                projectDir.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON)
        );
        reloadTileAnimationRegistryFromProjectData();
    }

    private void reloadTileAnimationRegistryFromProjectData() {
        tileAnimationsById.clear();
        TileAnimationRegistry registry = canvas.getTileAnimationRegistry();
        registry.clear();

        if (tileAnimationsMetaDatabase == null || tileAnimationsMetaDatabase.animations == null) {
            canvas.requestTiledFallbackValidation();
            return;
        }

        for (TileAnimationProjectDefData projectDef : tileAnimationsMetaDatabase.animations) {
            if (tileAnimationsById.containsKey(projectDef.id))
                throw new IllegalStateException("Duplicate tile animation ID.");
            tileAnimationsById.put(projectDef.id, projectDef);
            if (!isRuntimeReadyTileAnimation(projectDef)) {
                continue;
            }

            TileAnimationDefData runtimeData = new TileAnimationDefData();
            runtimeData.id = projectDef.id;
            runtimeData.frameAssetIds = projectDef.frameAssetIds;
            runtimeData.baseTileAssetId = projectDef.baseTileAssetId;
            runtimeData.frameDurationsMs = projectDef.frameDurationsMs;

            registry.put(runtimeData);
        }
        canvas.requestTiledFallbackValidation();
    }

    private boolean isRuntimeReadyTileAnimation(TileAnimationProjectDefData def) {
        if (def == null) return false;
        if (def.id <= 0) return false;
        if (def.frameAssetIds == null || def.frameDurationsMs == null) return false;
        if (def.frameAssetIds.length == 0) return false;
        if (def.frameAssetIds.length != def.frameDurationsMs.length) return false;

        for (int i = 0; i < def.frameAssetIds.length; i++) {
            if (def.frameAssetIds[i] <= 0) return false;
            if (def.frameDurationsMs[i] <= 0) return false;
        }

        return true;
    }

    public int createEmptyTileAnimation(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Tile animation name is empty.");
        }

        ProjectConfig cfg = ProjectConfig.getInstance();
        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle tileAnimationsFile = projectDir.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON);
        FileHandle assetsFile = projectDir.child(StudioFs.FILE_ASSETS_JSON);

        if (tileAnimationsMetaDatabase == null) {
            tileAnimationsMetaDatabase = TileAnimationsIO.load(tileAnimationsFile);
            reloadTileAnimationRegistryFromProjectData();
        }

        if (assetMetaDatabase == null) {
            assetMetaDatabase = AssetMetaDatabase.load(assetsFile);
        }

        String trimmedName = name.trim();

        for (TileAnimationProjectDefData existing : tileAnimationsMetaDatabase.animations) {
            if (existing != null && trimmedName.equalsIgnoreCase(existing.name)) {
                throw new IllegalStateException("A tiled animation with this name already exists.");
            }
        }

        int id = assetMetaDatabase.allocateNextId();
        assetMetaDatabase.save(assetsFile);

        TileAnimationProjectDefData def = new TileAnimationProjectDefData();
        def.id = id;
        def.name = trimmedName;
        def.frameAssetIds = new int[0];
        def.frameDurationsMs = new int[0];

        tileAnimationHistory().execute(new games.pixscape.studio.history.commands.Command() {
            @Override
            public String label() {
                return "Create tile animation";
            }

            @Override
            public void redo() {
                apply(true);
            }

            @Override
            public void undo() {
                apply(false);
            }

            private void apply(boolean present) {
                if (ProjectConfig.getInstance() != cfg) throw new IllegalStateException("The project has changed.");
                if (!present && AssetUsageScanner.scanTileAnimation(cfg, id, openSceneContexts().values()).used()) {
                    throw new TileCatalogEditRejectedException("This animation is used by a scene.");
                }
                TileAnimationsMetaDatabase candidate = TileAnimationsIO.createEmpty();
                for (var existing : tileAnimationsMetaDatabase.animations)
                    if (existing.id != id) candidate.animations.add(existing);
                if (present) candidate.animations.add(copyTileAnimation(def, def.frameAssetIds, def.frameDurationsMs));
                saveTileAnimationEdit(candidate, tileAnimationsFile);
                tileAnimationsMetaDatabase = candidate;
                if (!present) {
                    canvas.clearRemovedTileAnimationBrush(id);
                }
                reloadTileAnimationRegistryFromProjectData();
                markTileAnimationSaveRequired();
                refreshAssetsPanel();
            }
        });

        return def.id;
    }

    public void addTileToTileAnimation(int tileAnimationId, int tileAssetId) {
        if (tileAnimationId <= 0) {
            throw new IllegalArgumentException("Invalid tiled animation id.");
        }
        if (tileAssetId <= 0) {
            throw new IllegalArgumentException("Invalid tile asset id.");
        }

        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) {
            throw new IllegalStateException("No project is loaded.");
        }

        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle tileAnimationsFile = projectDir.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON);

        if (tileAnimationsMetaDatabase == null) {
            tileAnimationsMetaDatabase = TileAnimationsIO.load(tileAnimationsFile);
            reloadTileAnimationRegistryFromProjectData();
        }

        TileAnimationProjectDefData def = findTileAnimationProjectDef(tileAnimationId);
        if (def == null) {
            throw new IllegalStateException("Tiled animation not found.");
        }

        insertTileAnimationFrames(tileAnimationId, def.frameAssetIds.length, new int[]{tileAssetId});
    }

    public void deleteTileAnimation(int tileAnimationId) {
        if (tileAnimationId <= 0) {
            throw new IllegalArgumentException("Invalid tiled animation id.");
        }

        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) {
            throw new IllegalStateException("No project is loaded.");
        }

        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle tileAnimationsFile = projectDir.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON);

        if (tileAnimationsMetaDatabase == null) {
            tileAnimationsMetaDatabase = TileAnimationsIO.load(tileAnimationsFile);
            reloadTileAnimationRegistryFromProjectData();
        }

        TileAnimationProjectDefData toRemove = null;
        for (TileAnimationProjectDefData def : tileAnimationsMetaDatabase.animations) {
            if (def != null && def.id == tileAnimationId) {
                toRemove = def;
                break;
            }
        }

        if (toRemove == null) {
            throw new IllegalStateException("Tiled animation not found.");
        }

        var usage = AssetUsageScanner.scanTileAnimation(cfg, tileAnimationId, openSceneContexts().values());
        if (usage.used()) {
            throw new IllegalStateException("Cannot delete tile animation '" + toRemove.name
                    + "'. Used in scenes: " + usage.sceneNames().toString(", ") + ".");
        }

        var removals = prepareAvailabilityRemoval(cfg, scene ->
                runtimeAvailabilityService.removeTiledAnimation(scene, tileAnimationId));
        tileAnimationsMetaDatabase.animations.removeValue(toRemove, true);
        TileAnimationsIO.save(tileAnimationsMetaDatabase, tileAnimationsFile);

        reloadTileAnimationRegistryFromProjectData();
        if (canvas.getAttachedSceneContext() != null) {
            markCurrentSceneSaveRequired();
        }

        canvas.clearRemovedTileAnimationBrush(tileAnimationId);

        persistRuntimeAvailabilityRemoval(cfg, removals);
        tileAnimationHistory().resetAfterIrreversibleChange();
        refreshAssetsPanel();
    }

    public void removeFrameFromTileAnimation(int tileAnimationId, int frameIndex) {
        removeFramesFromTileAnimation(tileAnimationId, new int[]{frameIndex});
    }

    /**
     * Occurrence indices, not tile IDs: duplicates retain independent positions and durations.
     */
    public void removeFramesFromTileAnimation(int tileAnimationId, int[] indices) {
        if (tileAnimationId <= 0) {
            throw new IllegalArgumentException("Invalid tiled animation id.");
        }

        TileAnimationProjectDefData def = findTileAnimationProjectDef(tileAnimationId);
        if (def == null) {
            throw new TileCatalogEditRejectedException("Tiled animation not found.");
        }

        if (def.frameAssetIds == null || def.frameDurationsMs == null) {
            throw new IllegalStateException("Tiled animation data is invalid.");
        }

        if (indices == null || indices.length == 0) return;
        boolean[] removed = new boolean[def.frameAssetIds.length];
        int count = 0;
        for (int index : indices) {
            if (index < 0 || index >= removed.length) throw new IllegalArgumentException("Invalid frame index.");
            if (!removed[index]) {
                removed[index] = true;
                count++;
            }
        }
        int[] frames = new int[removed.length - count], durations = new int[frames.length];
        for (int i = 0, next = 0; i < removed.length; i++)
            if (!removed[i]) {
                frames[next] = def.frameAssetIds[i];
                durations[next++] = def.frameDurationsMs[i];
            }
        editTileAnimationFrames(def, frames, durations, "Remove tile animation frames");
    }

    /**
     * Destination is a gap in the sequence AFTER removing the selected occurrences. One atomic history entry.
     */
    public void moveFramesInTileAnimation(int id, int[] indices, int destination, TileAnimationProjectDefData expected) {
        var def = findTileAnimationProjectDef(id);
        if (def == null || expected == null || def != expected)
            throw new TileCatalogEditRejectedException("Animation changed during the drag. Move cancelled.");
        if (indices == null || indices.length == 0) return;
        int length = def.frameAssetIds.length;
        boolean[] moving = new boolean[length];
        for (int index : indices) {
            if (index < 0 || index >= length || moving[index])
                throw new IllegalArgumentException("Invalid frame selection.");
            moving[index] = true;
        }
        if (destination < 0 || destination > length - indices.length)
            throw new IllegalArgumentException("Invalid move destination.");
        int[] order = new int[length];
        for (int i = 0, remaining = 0, moved = 0; i < length; i++) {
            if (moving[i]) order[destination + moved++] = i;
            else {
                order[remaining + (remaining >= destination ? indices.length : 0)] = i;
                remaining++;
            }
        }
        int[] frames = new int[length], durations = new int[length];
        for (int i = 0; i < length; i++) {
            frames[i] = def.frameAssetIds[order[i]];
            durations[i] = def.frameDurationsMs[order[i]];
        }
        editTileAnimationFrames(def, frames, durations, "Move tile animation frames");
    }


    public void updateTileAnimationFrameDuration(int tileAnimationId, int frameIndex, int durationMs) {
        if (tileAnimationId <= 0) {
            throw new IllegalArgumentException("Invalid tiled animation id.");
        }
        if (durationMs <= 0) {
            throw new IllegalArgumentException("Frame duration must be > 0.");
        }

        TileAnimationProjectDefData def = findTileAnimationProjectDef(tileAnimationId);
        if (def == null) {
            throw new TileCatalogEditRejectedException("Tiled animation not found.");
        }

        if (def.frameDurationsMs == null || frameIndex < 0 || frameIndex >= def.frameDurationsMs.length) {
            throw new IllegalArgumentException("Invalid frame index.");
        }

        int[] durations = def.frameDurationsMs.clone();
        durations[frameIndex] = durationMs;
        editTileAnimationFrames(def, def.frameAssetIds, durations, "Edit tile animation duration");
    }

    public void insertTileAnimationFrames(int id, int index, int[] tiles) {
        TileAnimationProjectDefData def = findTileAnimationProjectDef(id);
        if (def == null) throw new IllegalArgumentException("Tile animation is unavailable.");
        validateTileAnimationFrames(id, tiles);
        if (index < 0 || index > def.frameAssetIds.length)
            throw new IllegalArgumentException("Invalid insertion position.");
        int[] frames = new int[def.frameAssetIds.length + tiles.length];
        int[] durations = new int[frames.length];
        System.arraycopy(def.frameAssetIds, 0, frames, 0, index);
        System.arraycopy(def.frameDurationsMs, 0, durations, 0, index);
        System.arraycopy(tiles, 0, frames, index, tiles.length);
        java.util.Arrays.fill(durations, index, index + tiles.length, DEFAULT_TILE_ANIMATION_FRAME_DURATION_MS);
        System.arraycopy(def.frameAssetIds, index, frames, index + tiles.length, def.frameAssetIds.length - index);
        System.arraycopy(def.frameDurationsMs, index, durations, index + tiles.length, def.frameDurationsMs.length - index);
        editTileAnimationFrames(def, frames, durations, "Add tile animation frames");
    }

    /**
     * The existing Studio model permits mixed tilesets; imported TSX ownership remains on baseTileAssetId.
     */
    public void validateTileAnimationFrames(int id, int[] tiles) {
        if (findTileAnimationProjectDef(id) == null)
            throw new IllegalArgumentException("Tile animation is unavailable.");
        if (tiles == null || tiles.length == 0) throw new IllegalArgumentException("Drop one or more tiles.");
        for (int tile : tiles)
            if (!(assetMetaDatabase.findById(tile) instanceof TileAssetMeta))
                throw new IllegalArgumentException("Only tile assets can be added.");
    }

    /**
     * Indexed at load/publication, including empty Studio definitions. No filesystem polling.
     */
    public TileAnimationProjectDefData findTileAnimationProjectDef(int tileAnimationId) {
        return tileAnimationsById.get(tileAnimationId);
    }

    private void editTileAnimationFrames(TileAnimationProjectDefData before, int[] frames, int[] durations, String label) {
        if (java.util.Arrays.equals(before.frameAssetIds, frames) && java.util.Arrays.equals(before.frameDurationsMs, durations))
            return;
        TileAnimationProjectDefData after = copyTileAnimation(before, frames, durations);
        TileAnimationsMetaDatabase validation = TileAnimationsIO.createEmpty();
        validation.animations.add(after);
        long total = 0;
        for (int duration : durations) total += duration;
        if (total > Integer.MAX_VALUE) throw new IllegalArgumentException("Animation cycle is too long.");
        TileAnimationsIO.validateOrThrow(validation, "tile animation edit");
        TileAnimationProjectDefData original = copyTileAnimation(before, before.frameAssetIds, before.frameDurationsMs);
        boolean durationsOnly = java.util.Arrays.equals(original.frameAssetIds, after.frameAssetIds);
        ProjectConfig project = ProjectConfig.getInstance();
        tileAnimationHistory().execute(new games.pixscape.studio.history.commands.Command() {
            @Override
            public String label() {
                return label;
            }

            @Override
            public void redo() {
                apply(original, after);
            }

            @Override
            public void undo() {
                apply(after, original);
            }

            private void apply(TileAnimationProjectDefData expected, TileAnimationProjectDefData value) {
                if (ProjectConfig.getInstance() != project) throw new IllegalStateException("The project has changed.");
                TileAnimationProjectDefData current = findTileAnimationProjectDef(value.id);
                if (current == null) {
                    throw new TileCatalogEditRejectedException("Tile animation was deleted.");
                }
                if (!java.util.Arrays.equals(current.frameAssetIds, expected.frameAssetIds)
                        || !java.util.Arrays.equals(current.frameDurationsMs, expected.frameDurationsMs)) {
                    throw new TileCatalogEditRejectedException("Tile animation changed since this edit. Its newer sequence was preserved.");
                }
                // Undo or Redo may restore frames from a tileset removed since the original edit.
                for (int tileId : value.frameAssetIds) {
                    if (!(assetMetaDatabase.findById(tileId) instanceof TileAssetMeta)) {
                        throw new TileCatalogEditRejectedException("Tile " + tileId
                                + " is unavailable. The animation was left unchanged.");
                    }
                }
                TileAnimationsMetaDatabase candidate = TileAnimationsIO.createEmpty();
                for (var def : tileAnimationsMetaDatabase.animations)
                    candidate.animations.add(def.id == value.id ? copyTileAnimation(current, value.frameAssetIds, value.frameDurationsMs) : def);
                // Validate and persist before publishing. A failed write leaves the live definition unchanged.
                saveTileAnimationEdit(candidate, StudioFs.requireStudioProjectDir(project).child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON));
                tileAnimationsMetaDatabase = candidate;
                reloadTileAnimationRegistryFromProjectData();
                markTileAnimationSaveRequired();
                markTileAnimationUsersDirty(value.id);
                if (durationsOnly) {
                    var inspector = app.inspectedTileAnimationProperties();
                    if (inspector != null && inspector.assetId() == value.id) inspector.refresh();
                } else refreshAssetsPanel();
            }
        });
    }

    private static void saveTileAnimationEdit(TileAnimationsMetaDatabase candidate, FileHandle file) {
        try {
            TileAnimationsIO.save(candidate, file);
        } catch (RuntimeException failure) {
            throw TileCatalogWriteException.diagnose(file, failure);
        }
    }

    private static TileAnimationProjectDefData copyTileAnimation(TileAnimationProjectDefData def, int[] frames, int[] durations) {
        TileAnimationProjectDefData copy = new TileAnimationProjectDefData();
        copy.id = def.id;
        copy.name = def.name;
        copy.baseTileAssetId = def.baseTileAssetId;
        copy.frameAssetIds = frames.clone();
        copy.frameDurationsMs = durations.clone();
        return copy;
    }

    private void markTileAnimationUsersDirty(int tileAnimationId) {
        for (var context : openSceneContexts().values()) markTileAnimationUsersDirty(context, tileAnimationId);
    }

    private void markTileAnimationSaveRequired() {
        var context = canvas.getAttachedSceneContext();
        if (context == null) context = app.getMostRecentSceneEditorContext();
        if (context != null && !context.isDisposed()) context.markExplicitSaveRequired();
    }

    private void markTileAnimationUsersDirty(SceneEditorContext context, int tileAnimationId) {
        if (tileAnimationId <= 0) {
            return;
        }

        World world = context.world();
        ComponentMapper<TiledLayerComponent> mTiled = world.getMapper(TiledLayerComponent.class);

        IntBag tiledLayers = world.getAspectSubscriptionManager()
                .get(Aspect.all(TiledLayerComponent.class))
                .getEntities();

        int[] data = tiledLayers.getData();
        TileAnimationLookup lookup = canvas.getTileAnimationRegistry();

        for (int i = 0; i < tiledLayers.size(); i++) {
            TiledLayerComponent tiled = mTiled.get(data[i]);
            if (tiled == null || tiled.data == null) {
                continue;
            }

            boolean changed = false;
            for (TileChunk chunk : tiled.data.getChunks()) {
                for (int ly = 0; ly < chunk.chunkHeight; ly++) {
                    for (int lx = 0; lx < chunk.chunkWidth; lx++) {
                        int logicalId = chunk.get(lx, ly);
                        if (logicalId != tileAnimationId) {
                            continue;
                        }

                        int localIndex = chunk.localIndexFor(lx, ly);
                        changed = true;
                        chunk.markLocalDirty(localIndex);

                        if (lookup != null) {
                            TileAnimationStateSupport.syncCell(chunk, localIndex, logicalId, lookup);
                        }
                    }
                }
            }
            if (changed) {
                context.markExplicitSaveRequired();
                // Definition edits are cold authored mutations, unlike playback frame changes.
                DirtyTrackerSystem dirty = world.getSystem(DirtyTrackerSystem.class);
                if (dirty != null) dirty.geometry(data[i], games.pixscape.runtime.render.GeometryDirty.ALL);
                if (context == canvas.getAttachedSceneContext())
                    EventFlow.i().publish(new EventFlow.EntityChanged(data[i],
                            games.pixscape.studio.history.commands.TransformOp.SCALE, EventFlow.tag(this)));
            }
        }
    }


    // ---------------------------------------------------------------------
    // IMPORT ASSETS
    // ---------------------------------------------------------------------

    public void importAssets(Array<ImportDialog.ImportItem> items) {
        if (items == null || items.size == 0) return;

        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) return;

        prepareAssetWrites(cfg, items);
        AssetImportContext ctx = prepareAssetImportContext(cfg);

        int importedCount = 0;
        boolean pendingCatalog = false;

        for (ImportDialog.ImportItem item : items) {
            if (item == null || item.file == null || !item.file.exists()) continue;
            boolean transactional = item.tilesetPlan != null || resolveImportType(item) == ImportDialog.ImportType.TILESET_TSX;
            if (transactional && pendingCatalog) {
                assetMetaDatabase.save(ctx.projectDir.child(StudioFs.FILE_ASSETS_JSON));
                canvas.publishAssetMetaDatabase(assetMetaDatabase);
                pendingCatalog = false;
            }
            importedCount += importSingleAsset(ctx, item);
            if (!transactional) pendingCatalog = true;
        }

        if (pendingCatalog) {
            assetMetaDatabase.save(ctx.projectDir.child(StudioFs.FILE_ASSETS_JSON));
        }
        refreshImportedAssets(pendingCatalog);
        StudioLog.info("Assets imported: " + importedCount);
    }

    public void refreshImportedAssets(boolean publishCatalog) {
        if (publishCatalog) {
            canvas.publishAssetMetaDatabase(assetMetaDatabase);
        }
        refreshAssetsPanel();
        app.getHudEditorSession().refreshAssetOptions();
    }

    public void importAssetsWithProgress(Array<ImportDialog.ImportItem> items, Stage stage,
                                         Runnable complete, java.util.function.Consumer<Throwable> failure) {
        // Check the whole selection before dispatch. Each item still rechecks after async tileset work.
        if (items.size > 1) {
            try {
                prepareAssetWrites(ProjectConfig.getInstance(), items);
            } catch (RuntimeException error) {
                failure.accept(error);
                return;
            }
        }
        class ImportQueue {
            int index;

            void advance() {
                if (index >= items.size) {
                    app.getHudEditorSession().refreshAssetOptions();
                    complete.run();
                    return;
                }
                ImportDialog.ImportItem item = items.get(index++);
                if (item.tilesetPlan == null) {
                    try {
                        importAssets(new Array<>(new ImportDialog.ImportItem[]{item}));
                        advance();
                    } catch (Throwable error) {
                        failure.accept(error);
                    }
                    return;
                }
                applyTilesetImportPlanWithProgress(item.tilesetPlan, stage, result -> {
                    try {
                        advance();
                    } catch (Throwable error) {
                        failure.accept(error);
                    }
                }, failure);
            }
        }
        new ImportQueue().advance();
    }

    private AssetImportContext prepareAssetImportContext(ProjectConfig cfg) {
        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);

        FileHandle imagesRoot = projectDir.child(StudioFs.DIR_ORIG_IMAGES);
        imagesRoot.mkdirs();

        FileHandle tilesRoot = projectDir.child(StudioFs.DIR_ORIG_TILES);
        tilesRoot.mkdirs();

        String animRootRel = StudioFs.DIR_ORIG_ANIMATIONS;
        FileHandle animRoot = projectDir.child(animRootRel);
        animRoot.mkdirs();

        FileHandle effectsRoot = projectDir.child(StudioFs.DIR_ORIG_EFFECTS);
        effectsRoot.mkdirs();

        return new AssetImportContext(
                cfg,
                projectDir,
                imagesRoot,
                tilesRoot,
                animRoot,
                animRootRel,
                effectsRoot
        );
    }

    private int importSingleAsset(AssetImportContext ctx, ImportDialog.ImportItem item) {
        if (item == null || item.file == null || !item.file.exists()) {
            return 0;
        }

        ImportDialog.ImportType type = resolveImportType(item);

        return switch (type) {
            case IMAGE -> importImageAsset(ctx, item);
            case TILESET -> importTilesetAtlasAsset(ctx, item);
            case TILESET_TSX -> importTsxTilesetAsset(ctx, item);
            case SPRITESHEET -> importSpritesheetAsset(ctx, item);
            case ATLAS -> new games.pixscape.studio.service.asset.TextureAtlasAssetImportService(assetMetaDatabase)
                    .importNew(item.file, ctx.projectDir).size();
            case PARTICLE_EFFECT -> importParticleEffectAsset(ctx, item);
            case FONT -> importBitmapFontAsset(ctx, item);
            case SKIN -> importScene2dSkinAsset(ctx, item);
        };
    }

    private int importBitmapFontAsset(AssetImportContext ctx, ImportDialog.ImportItem item) {
        new games.pixscape.studio.service.asset.BitmapFontAssetImportService(assetMetaDatabase)
                .importNew(item.file, ctx.projectDir);
        return 1;
    }

    private int importScene2dSkinAsset(AssetImportContext ctx, ImportDialog.ImportItem item) {
        new Scene2dSkinAssetImportService(assetMetaDatabase).importNew(item.file, ctx.projectDir);
        return 1;
    }

    public void reimportScene2dSkinAsset(int assetId,
                                         String expectedSourceRelPath,
                                         FileHandle expectedProjectDir,
                                         FileHandle descriptor) {
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) throw new IllegalStateException("No project is loaded.");
        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        requireSameProject(expectedProjectDir, projectDir);
        FileHandle assetsFile = projectDir.child(StudioFs.FILE_ASSETS_JSON);
        assetMetaDatabase = AssetMetaDatabase.load(assetsFile);
        AssetMeta original = assetMetaDatabase.findById(assetId);
        if (original == null || original.type() != AssetType.SKIN
                || !Objects.equals(original.sourceRelPath(), expectedSourceRelPath)) {
            throw new IllegalStateException("The selected Skin Asset no longer belongs to the original project context.");
        }
        invalidateRuntimeExport();
        new Scene2dSkinAssetImportService(assetMetaDatabase)
                .reimport(assetId, descriptor, projectDir);
        assetMetaDatabase.save(assetsFile);
        canvas.publishAssetMetaDatabase(assetMetaDatabase);
        try {
            refreshHudAfterReimport(app.getSceneHudRuntimePreparationService()
                    .invalidateReimportedSkin(original.sourceRelPath()));
        } finally {
            refreshAssetsPanel();
        }
    }

    public void reimportBitmapFontAsset(int assetId,
                                        String expectedSourceRelPath,
                                        FileHandle expectedProjectDir,
                                        FileHandle descriptor) {
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) throw new IllegalStateException("No project is loaded.");
        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        requireSameProject(expectedProjectDir, projectDir);
        FileHandle assetsFile = projectDir.child(StudioFs.FILE_ASSETS_JSON);
        assetMetaDatabase = AssetMetaDatabase.load(assetsFile);
        AssetMeta original = assetMetaDatabase.findById(assetId);
        if (original == null || original.type() != AssetType.FONT
                || !Objects.equals(original.sourceRelPath(), expectedSourceRelPath)) {
            throw new IllegalStateException("The selected Font Asset no longer belongs to the original project context.");
        }
        invalidateRuntimeExport();
        new BitmapFontAssetImportService(assetMetaDatabase)
                .reimport(assetId, descriptor, projectDir);
        assetMetaDatabase.save(assetsFile);
        canvas.publishAssetMetaDatabase(assetMetaDatabase);
        try {
            refreshHudAfterReimport(app.getSceneHudRuntimePreparationService()
                    .invalidateReimportedFont(assetId));
        } finally {
            refreshAssetsPanel();
        }
    }

    private void refreshHudAfterReimport(SceneHudRuntimePreparationService.ReimportImpact impact) {
        var editor = app.getHudEditorSession();
        refreshHudAfterReimport(impact, editor.screenId(), editor::reloadResources,
                editor::markResourcesStale);
    }

    static void refreshHudAfterReimport(SceneHudRuntimePreparationService.ReimportImpact impact,
                                        String activeScreen, Runnable reloadResources,
                                        Runnable markResourcesStale) {
        if (activeScreen == null) return;
        if (impact.openScreensToReload().contains(activeScreen)) {
            reloadResources.run();
        } else if (impact.uncertainOpenScreens().contains(activeScreen)) {
            markResourcesStale.run(); // Keep the last valid preview until its usage can be resolved.
        }
    }

    static void requireSameProject(FileHandle expectedProjectDir,
                                   FileHandle currentProjectDir) {
        if (expectedProjectDir == null || currentProjectDir == null) {
            throw new IllegalStateException("The project changed before asset reimport completed.");
        }
        try {
            if (!Files.isSameFile(expectedProjectDir.file().toPath(),
                    currentProjectDir.file().toPath())) {
                throw new IllegalStateException("The project changed before asset reimport completed.");
            }
        } catch (IOException | SecurityException failure) {
            throw new IllegalStateException("Unable to verify the asset reimport project context.", failure);
        }
    }

    static ImportDialog.ImportType resolveImportType(ImportDialog.ImportItem item) {
        if (item == null) {
            return ImportDialog.ImportType.IMAGE;
        }
        if (item.type != null) {
            return item.type;
        }
        return resolveAuto(item.file);
    }

    private int importImageAsset(AssetImportContext ctx, ImportDialog.ImportItem item) {
        if (!isImage(item.file)) {
            warnUnsupported(item.file);
            return 0;
        }

        String base = baseName(item.file.name());
        String logical = StudioFs.PREFIX_IMAGES + base;

        AssetMeta meta = assetMetaDatabase.registerIfAbsent(
                AssetType.IMAGE,
                logical,
                null,
                AssetMeta.AssetScope.USER
        );

        int id = meta.id();

        String newFileName = StudioFs.importedImageFileName(base, id, item.file.extension());
        FileHandle dst = ctx.imagesRoot.child(newFileName);

        if (!dst.exists()) {
            item.file.copyTo(dst);
        }

        assetMetaDatabase.updateSourceRelPath(
                meta.id(),
                StudioFs.DIR_ORIG_IMAGES + "/" + newFileName
        );
        return 1;
    }

    private int importTilesetAtlasAsset(AssetImportContext ctx, ImportDialog.ImportItem item) {
        if (item.tilesetPlan != null) return applyTilesetImportPlan(item.tilesetPlan).importedCount();
        TilesetImportResult result = new TilesetAssetImportService(assetMetaDatabase)
                .importAtlas(tilesetAtlasImportRequestForManualImport(item, ctx.tilesRoot));
        return result.importedCount();
    }

    private int importTsxTilesetAsset(AssetImportContext ctx, ImportDialog.ImportItem item) {
        var plan = item.tilesetPlan != null ? item.tilesetPlan
                : new TilesetReimportService(assetMetaDatabase).prepareTsx(item.file, ctx.tilesRoot, -1, tilesetUsageProof(), item.tiledProject);
        return applyTilesetImportPlan(plan).importedCount();
    }

    static TilesetAtlasImportRequest tilesetAtlasImportRequestForManualImport(ImportDialog.ImportItem item,
                                                                              FileHandle tilesRoot) {
        return new TilesetAtlasImportRequest(
                item.file,
                tilesRoot,
                item.tileWidth,
                item.tileHeight,
                item.tileSpacing,
                item.tileMargin,
                null,
                item.tilesetProfileSettings()
        );
    }

    public int importTilesetDirectory(FileHandle directory) {
        return importTilesetDirectory(directory, null);
    }

    public java.util.List<TilesetAssetMeta> tilesetImportCandidates(FileHandle source, String name) {
        return new TilesetReimportService(assetMetaDatabase).candidates(source, name);
    }

    private java.util.List<SceneEditorContext> tilesetImportContexts() {
        java.util.List<SceneEditorContext> contexts = new java.util.ArrayList<>();
        for (OpenEditorDocument document : app.getEditorDocumentManager().documents()) {
            if (document instanceof games.pixscape.studio.document.ContextEditorDocument owner
                    && !owner.isClosed() && owner.context().isInitialized()) contexts.add(owner.context());
        }
        SceneEditorContext active = app.getMostRecentSceneEditorContext();
        if (active != null && active.isInitialized() && !contexts.contains(active)) contexts.add(active);
        return contexts;
    }

    private TilesetReimportService.UsageProof tilesetUsageProof() {
        return ids -> {
            java.util.List<HudScreenEditorDocument> hud = new java.util.ArrayList<>();
            for (OpenEditorDocument document : app.getEditorDocumentManager().documents())
                if (document instanceof HudScreenEditorDocument open) hud.add(open);
            Map<World, String> worlds = new LinkedHashMap<>();
            for (SceneEditorContext context : tilesetImportContexts()) {
                var meta = context.sceneMeta();
                String name = meta != null ? meta.getName() : null;
                worlds.put(context.world(), name == null || name.isBlank() ? context.documentType().name() : name);
            }
            return new AssetUsageScanner(null, ProjectConfig.getInstance(), assetMetaDatabase, hud)
                    .tileRetentionReasons(ids, worlds);
        };
    }

    public TilesetReimportService.Plan prepareTilesetDirectoryImport(FileHandle source,
                                                                     TilesetProfileImportSettings settings, int targetId) {
        return new TilesetReimportService(assetMetaDatabase).prepareDirectory(new TilesetDirectoryImportRequest(
                        source, StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()).child(StudioFs.DIR_ORIG_TILES), settings),
                targetId, tilesetUsageProof());
    }

    public TilesetReimportService.Plan prepareTilesetAtlasImport(ImportDialog.ImportItem item, int targetId) {
        FileHandle tiles = StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()).child(StudioFs.DIR_ORIG_TILES);
        if (item.type == ImportDialog.ImportType.TILESET_TSX)
            return new TilesetReimportService(assetMetaDatabase).prepareTsx(item.file, tiles, targetId, tilesetUsageProof(), item.tiledProject);
        var request = tilesetAtlasImportRequestForManualImport(item, tiles);
        return new TilesetReimportService(assetMetaDatabase).prepareAtlas(request, targetId, tilesetUsageProof());
    }


    public boolean isTilesetImportInProgress() {
        return atlasStudioService.isImporting();
    }

    private record TilesetImportInputs(ProjectConfig cfg, FileHandle project,
                                       java.util.Map<String, SceneEditorContext> openScenes,
                                       Set<String> repackTags,
                                       TileAnimationsMetaDatabase previousAnimations, String animationJson,
                                       java.util.List<SceneEditorContext> contexts,
                                       TilesetReimportService.UsageProof usage) {
    }

    private Map<String, SceneEditorContext> openSceneContexts() {
        Map<String, SceneEditorContext> openScenes = new LinkedHashMap<>();
        for (OpenEditorDocument document : app.getEditorDocumentManager().documents())
            if (document instanceof SceneEditorDocument open && !open.isClosed())
                openScenes.put(open.context().sceneIdentity(), open.context());
        SceneEditorContext activeScene = app.getMostRecentSceneEditorContext();
        if (activeScene != null && activeScene.isInitialized()) {
            String tag = activeScene.sceneIdentity();
            // Game Object editors also have a World, but no authored Scene identity.
            if (tag != null) openScenes.putIfAbsent(tag, activeScene);
        }
        return openScenes;
    }

    /**
     * Capture changed references while the editor owns the Worlds and catalog.
     */
    private TilesetImportInputs captureTilesetImportInputs(TilesetReimportService.Plan plan) {
        if (atlasStudioService.hasAsyncPackQueuedOrRunningFor(null))
            throw new IllegalArgumentException("An atlas publication is pending. Finish it before applying the tileset import.");
        FileHandle project = StudioFs.requireStudioProjectDir(ProjectConfig.getInstance());
        ProjectConfig cfg = ProjectConfig.getInstance();
        Map<String, SceneEditorContext> openScenes = openSceneContexts();
        if (!assetMetaDatabase.toSnapshotJson().equals(plan.catalogSnapshot())) {
            throw new IllegalArgumentException("Asset metadata changed. Review the tileset update again.");
        }
        var missing = new HashSet<>(plan.removed());
        missing.addAll(plan.retained().keySet());
        var retained = missing.isEmpty() ? Map.<Integer, String>of() : tilesetUsageProof().retentionReasons(missing);
        if (!retained.equals(plan.retained())) {
            throw new IllegalArgumentException("Tile usage changed. Review the tileset update again.");
        }
        TilesetReimportService.UsageProof usage = ids -> {
            if (!ids.equals(missing)) {
                throw new IllegalArgumentException("Source membership changed. Review the tileset update again.");
            }
            return retained;
        };
        String animationJson = plan.tsx() != null && plan.targetId() <= 0 && !plan.tsx().tileAnimations().isEmpty()
                && tileAnimationsMetaDatabase != null ? new com.badlogic.gdx.utils.Json().toJson(tileAnimationsMetaDatabase) : null;
        return new TilesetImportInputs(cfg, project, openScenes, new LinkedHashSet<>(), tileAnimationsMetaDatabase,
                animationJson, tilesetImportContexts(), usage);
    }

    private void protectTilesetImport(TilesetImportInputs inputs, TilesetReimportService.Plan plan,
                                      TilesetReimportService.Changes changes) {
        var cfg = inputs.cfg();
        var project = inputs.project();
        if (cfg != ProjectConfig.getInstance() || !project.equals(StudioFs.requireStudioProjectDir(cfg))
                || !project.child(StudioFs.DIR_ORIG_TILES).equals(plan.tilesRoot())
                || !inputs.openScenes().equals(openSceneContexts()) || !inputs.contexts().equals(tilesetImportContexts())
                || !assetMetaDatabase.toSnapshotJson().equals(plan.catalogSnapshot())
                || atlasStudioService.hasAsyncPackQueuedOrRunningFor(null)) {
            throw new IllegalArgumentException("The project changed. Review the tileset update again.");
        }
        if (changes.catalogChanged() || !changes.tiles().isEmpty()) {
            invalidateRuntimeExport();
        }
        if (plan.targetId() <= 0 || changes.tiles().isEmpty()) {
            return;
        }
        for (var entry : inputs.openScenes().entrySet()) {
            var scene = entry.getValue();
            if (sceneAtlasInputService.usesTiles(cfg, scene.world(), scene.sceneMeta(), assetMetaDatabase,
                    tileAnimationsMetaDatabase, changes.tiles(), changes.paths())) {
                inputs.repackTags().add(entry.getKey());
            }
        }
        sceneAtlasInputService.invalidateSources(cfg, project, changes.paths(), inputs.repackTags(), changes.tiles());
    }

    public TilesetImportResult applyTilesetImportPlan(TilesetReimportService.Plan plan) {
        atlasStudioService.requireWritableSources();
        return applyTilesetImportPlan(plan, captureTilesetImportInputs(plan), ignored -> {
        }, Runnable::run);
    }

    /**
     * Existing long-task dialog keeps Stage responsive; source/atlas work runs without a rendering World.
     */
    public void applyTilesetImportPlanWithProgress(TilesetReimportService.Plan plan, Stage stage,
                                                   java.util.function.Consumer<TilesetImportResult> complete, java.util.function.Consumer<Throwable> failure) {
        try {
            atlasStudioService.beginImport();
        } catch (IllegalStateException busy) {
            failure.accept(busy);
            return;
        }
        canvas.setResourceImportBusy(true);
        final TilesetImportInputs[] inputs = {null};
        final TilesetImportResult[] result = {null};
        SaveProgressRunner runner = new SaveProgressRunner(stage, "Importing tileset", "Checking project references...");
        Array<SaveProgressRunner.Step> steps = new Array<>();
        steps.add(SaveProgressRunner.Step.sync(Float.NaN, "Checking project references...", () -> inputs[0] = captureTilesetImportInputs(plan)));
        steps.add(SaveProgressRunner.Step.async(Float.NaN, "Preparing color and normal sources...", (progress, next, fail) -> {
            Thread worker = new Thread(() -> {
                try {
                    result[0] = applyTilesetImportPlan(plan, inputs[0],
                            message -> Gdx.app.postRunnable(() -> progress.update(Float.NaN, message)),
                            SceneService::runImportPublicationOnUi);
                    next.run();
                } catch (Throwable error) {
                    fail.accept(error);
                }
            }, "pixscape-tileset-import");
            worker.setDaemon(true);
            worker.start();
        }));
        runner.run(steps, () -> {
            atlasStudioService.endImport();
            canvas.setResourceImportBusy(false);
            complete.accept(result[0]);
        }, error -> {
            atlasStudioService.endImport();
            canvas.setResourceImportBusy(false);
            failure.accept(error);
        });
    }

    private static void runImportPublicationOnUi(Runnable action) {
        java.util.concurrent.CompletableFuture<Void> accepted = new java.util.concurrent.CompletableFuture<>();
        Gdx.app.postRunnable(() -> {
            try {
                action.run();
                accepted.complete(null);
            } catch (Throwable failure) {
                accepted.completeExceptionally(failure);
            }
        });
        accepted.join();
    }

    private TilesetImportResult applyTilesetImportPlan(TilesetReimportService.Plan plan, TilesetImportInputs inputs,
                                                       java.util.function.Consumer<String> progress, java.util.function.Consumer<Runnable> onUi) {
        var catalog = AssetMetaDatabase.fromSnapshotJson(plan.catalogSnapshot());
        var importer = new TilesetReimportService(catalog);
        var fresh = plan.tsx() != null ? importer.prepareTsx(plan.source(), plan.tilesRoot(), plan.targetId(), inputs.usage(), plan.tsx().tiledProject())
                : plan.grid() == null
                ? importer.prepareDirectory(new TilesetDirectoryImportRequest(plan.source(), plan.tilesRoot(), plan.settings()),
                plan.targetId(), inputs.usage())
                : importer.prepareAtlas(plan.grid(), plan.targetId(), inputs.usage());
        if (!fresh.matches().equals(plan.matches()) || !fresh.removed().equals(plan.removed())
                || !fresh.retained().keySet().equals(plan.retained().keySet())
                || !fresh.sources().equals(plan.sources()))
            throw new IllegalArgumentException("Source membership or usage changed. Review the tileset update again.");
        final var prepared = fresh;
        FileHandle project = inputs.project();
        ProjectConfig cfg = inputs.cfg();
        // Updating images/properties preserves authored animation edits. New TSX animations are
        // prepared before saving the allocator/catalog and published together with the assets.
        boolean importAnimations = prepared.tsx() != null && prepared.targetId() <= 0
                && !prepared.tsx().tileAnimations().isEmpty();
        FileHandle animationFile = project.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON);
        byte[] animationBytes = importAnimations ? ProjectFileCleanupService.snapshotFile(animationFile) : null;
        TileAnimationsMetaDatabase candidateAnimations = !importAnimations ? null
                : inputs.animationJson() == null ? TileAnimationsIO.load(animationFile)
                : new com.badlogic.gdx.utils.Json().fromJson(TileAnimationsMetaDatabase.class, inputs.animationJson());
        var openScenes = inputs.openScenes();
        var changes = new TilesetReimportService.Changes();
        boolean[] acceptingResources = {false};
        var repackTags = inputs.repackTags();

        TilesetImportResult result;
        try {
            progress.accept("Copying and validating color and normal sources...");
            result = importer.apply(prepared, imported -> {
                if (importAnimations) {
                    TiledAnimationImportSupport.importTileAnimations(catalog, candidateAnimations,
                            prepared.base(), prepared.tsx().tileAnimations(), imported.localTileAssetIds());
                }
            }, changes, () -> onUi.accept(() -> protectTilesetImport(inputs, plan, changes)), () -> {
                if (!changes.catalogChanged() && changes.tiles().isEmpty()) {
                    return;
                }
                if (!repackTags.isEmpty()) {
                    onUi.accept(() -> {
                        for (String tag : repackTags) {
                            var scene = openScenes.get(tag);
                            sceneAtlasInputService.selectScene(cfg, scene.world(), scene.sceneMeta(), catalog,
                                    tileAnimationsMetaDatabase);
                        }
                    });
                }
                atlasStudioService.repackImportedScenes(cfg, project, repackTags, () -> {
                    if (importAnimations) TileAnimationsIO.save(candidateAnimations, animationFile);
                    catalog.save(project.child(StudioFs.FILE_ASSETS_JSON));
                    progress.accept("Uploading and rebinding loaded resources...");
                    onUi.accept(() -> {
                        acceptingResources[0] = true;
                        if (changes.catalogChanged()) {
                            if (plan.targetId() > 0) {
                                assetMetaDatabase.replaceStateFrom(catalog);
                            } else {
                                assetMetaDatabase.appendImportedAssets(catalog);
                            }
                        }
                        if (importAnimations) {
                            tileAnimationsMetaDatabase = candidateAnimations;
                        }
                        refreshImportedTiles(inputs, changes, plan.targetId() > 0, importAnimations);
                    });
                }, progress, onUi);
            });
        } catch (RuntimeException failure) {
            progress.accept("Restoring previous resources...");
            try {
                if (importAnimations) {
                    ProjectFileCleanupService.restoreFileFromSnapshot(animationFile, animationBytes);
                }
                onUi.accept(() -> {
                    if (cfg != ProjectConfig.getInstance() || !project.equals(StudioFs.requireStudioProjectDir(cfg))) {
                        return;
                    }
                    if (acceptingResources[0] || assetMetaDatabase.nextId() < catalog.nextId()) {
                        assetMetaDatabase.restoreAfterFailedImport(catalog);
                    }
                    if (importAnimations) {
                        tileAnimationsMetaDatabase = inputs.previousAnimations();
                    }
                    if (acceptingResources[0] && !restorationUncertain(failure)) {
                        refreshImportedTiles(inputs, changes, plan.targetId() > 0, importAnimations);
                        refreshAssetsPanel();
                    }
                });
            } catch (RuntimeException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            throw tilesetImportFailure(failure);
        }
        onUi.accept(() -> {
            if (plan.targetId() > 0 && (changes.catalogChanged() || !changes.tiles().isEmpty())) {
                for (SceneEditorContext context : inputs.contexts()) {
                    context.historyManager().resetAfterIrreversibleChange();
                }
            }
            refreshAssetsPanel();
            StudioLog.info("Tileset import applied (not undoable). " + plan.summary());
        });
        return result;
    }

    private void refreshImportedTiles(TilesetImportInputs inputs, TilesetReimportService.Changes changes,
                                      boolean reimport, boolean animations) {
        if (changes.catalogChanged()) {
            canvas.publishAssetMetaDatabase(assetMetaDatabase);
        }
        if (animations) {
            reloadTileAnimationRegistryFromProjectData();
        }
        if (!reimport || changes.tiles().isEmpty()) {
            return;
        }
        StandaloneTextureCache.reloadProjectRelative(changes.paths());
        // Retire old bindings before replacing textures. Suspended owners rebind on attachment.
        canvas.importedAssetPixelsChanged(changes.tiles(), inputs.repackTags());
        for (String tag : inputs.repackTags()) {
            var atlas = inputs.project().child(StudioFs.DIR_ATLASES).child(tag + ".atlas");
            if (atlas.exists()) {
                atlasStudioService.load(tag, atlas);
            } else {
                atlasStudioService.unload(tag);
            }
        }
        if (!inputs.repackTags().isEmpty()) {
            canvas.rebindImportedSceneResources(inputs.repackTags());
        }
        for (SceneEditorContext context : inputs.contexts()) {
            if (context.sceneIdentity() == null) {
                prepareGameObjectNormals(context.world(), context.sceneMeta());
            }
        }
    }

    private static boolean restorationUncertain(Throwable failure) {
        return failure.getSuppressed().length != 0
                || (failure.getCause() != null && failure.getCause().getSuppressed().length != 0);
    }

    static IllegalArgumentException tilesetImportFailure(RuntimeException failure) {
        String message = "Tileset update failed. " + failure.getMessage();
        if (restorationUncertain(failure)) {
            message += " Restoration uncertain.";
            for (Throwable error : failure.getSuppressed()) {
                message += " " + error.getMessage();
            }
        }
        return new IllegalArgumentException(message, failure);
    }

    public int importTilesetDirectory(FileHandle directory, TilesetProfileImportSettings profileSettings) {
        if (ProjectConfig.getInstance() == null) return 0;
        return applyTilesetImportPlan(prepareTilesetDirectoryImport(directory, profileSettings, -1)).importedCount();
    }

    public void deleteTilesetDirectory(String relativeTilesPath) {
        if (relativeTilesPath == null || relativeTilesPath.isBlank()) {
            throw new IllegalArgumentException("Tileset path is empty.");
        }

        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) {
            throw new IllegalStateException("No project is loaded.");
        }

        if (assetMetaDatabase == null) {
            throw new IllegalStateException("Asset database is not loaded.");
        }

        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);

        String normalizedPath = relativeTilesPath.replace('\\', '/').trim();
        if (normalizedPath.isEmpty()) {
            throw new IllegalArgumentException("Tileset path is empty.");
        }

        String tilesetLogicalPath = StudioFs.PREFIX_TILES + normalizedPath;
        AssetMeta meta = assetMetaDatabase.findByLogicalPath(tilesetLogicalPath);

        if (!(meta instanceof games.pixscape.studio.asset.TilesetAssetMeta tilesetMeta)) {
            throw new IllegalStateException("Tileset not found: " + normalizedPath);
        }

        TileAnimationsMetaDatabase tileAnimations = tileAnimationsMetaDatabase != null
                ? tileAnimationsMetaDatabase
                : TileAnimationsIO.load(projectDir.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON));
        Array<String> tileAnimationNames = findTileAnimationsUsingTileset(
                assetMetaDatabase,
                tileAnimations,
                tilesetMeta.id()
        );
        var usage = AssetUsageScanner.scanTileset(cfg, assetMetaDatabase, tilesetMeta.id(), openSceneContexts().values());
        if (usage.used() || tileAnimationNames.size > 0) {
            String message = "Cannot delete tileset '" + normalizedPath + "'.";
            if (usage.used()) message += " Used in scenes: " + usage.sceneNames().toString(", ") + ".";
            if (tileAnimationNames.size > 0)
                message += " Used by tile animations: " + tileAnimationNames.toString(", ") + ".";
            throw new IllegalStateException(message);
        }

        var removals = prepareAvailabilityRemoval(cfg, scene ->
                runtimeAvailabilityService.removeDeletedTileset(scene, assetMetaDatabase, tilesetMeta.id()));

        FileHandle tilesRoot = projectDir.child(StudioFs.DIR_ORIG_TILES);
        FileHandle tilesetDir = tilesRoot.child(normalizedPath);

        if (tilesetDir.exists()) {
            tilesetDir.deleteDirectory();
        }

        // Remove child tile metas first
        String tilePrefix = tilesetLogicalPath + "/";
        assetMetaDatabase.removeByLogicalPathPrefix(tilePrefix);

        // Remove tileset meta itself
        assetMetaDatabase.removeByLogicalPath(tilesetLogicalPath);

        assetMetaDatabase.save(projectDir.child(StudioFs.FILE_ASSETS_JSON));

        // Clear current tile selection if it pointed to a removed tile
        if (canvas.getAttachedSceneContext() != null) {
            canvas.getTiledPaintService().setActiveTileAssetId(-1);
        }

        persistRuntimeAvailabilityRemoval(cfg, removals);
        refreshAssetsPanel();

        StudioLog.info("Tileset deleted: " + normalizedPath);
    }

    private void prepareAssetWrites(ProjectConfig cfg, Array<ImportDialog.ImportItem> items) {
        invalidateRuntimeExport();
        atlasStudioService.requireWritableSources();
        var frames = new HashSet<String>();
        var replaced = new HashSet<Integer>();
        for (var item : items) {
            if (item == null || resolveImportType(item) != ImportDialog.ImportType.SPRITESHEET
                    || item.file == null || !item.file.exists() || !isImage(item.file)) {
                continue;
            }
            String base = baseName(item.file.name());
            if (assetMetaDatabase.findByLogicalPath(StudioFs.PREFIX_ANIMATIONS + base) instanceof AnimationAssetMeta meta) {
                replaced.add(meta.id());
                String prefix = StudioFs.importedAssetName(base, meta.id());
                for (int i = 0; i < meta.frameCount; i++) {
                    frames.add(StudioFs.DIR_ORIG_ANIMATIONS + "/" + prefix + "/" + StudioAnimationAssets.frameFileName(prefix, i));
                }
            }
        }
        sceneAtlasInputService.invalidateSources(cfg, StudioFs.requireStudioProjectDir(cfg), frames, Set.of(), replaced);
    }

    private int importSpritesheetAsset(AssetImportContext ctx, ImportDialog.ImportItem item) {
        if (!isImage(item.file)) {
            warnUnsupported(item.file);
            return 0;
        }

        String base = baseName(item.file.name());
        String logical = StudioFs.PREFIX_ANIMATIONS + base;

        AnimationAssetMeta meta = (AnimationAssetMeta) assetMetaDatabase.registerIfAbsent(
                AssetType.ANIMATION,
                logical,
                null,
                AssetMeta.AssetScope.USER
        );

        int id = meta.id();
        String physicalName = StudioFs.importedAssetName(base, id);

        FileHandle animDir = ctx.animRoot.child(physicalName);
        animDir.mkdirs();

        ImageSize size = readImageSize(item.file);
        int columns = Math.max(1, size.width / Math.max(1, item.tileWidth));
        int rows = Math.max(1, size.height / Math.max(1, item.tileHeight));

        splitGridImage(
                item.file,
                animDir,
                Math.max(1, item.tileWidth),
                Math.max(1, item.tileHeight),
                physicalName
        );

        assetMetaDatabase.updateSourceRelPath(
                meta.id(),
                ctx.animRootRel + "/" + physicalName
        );
        StudioAnimationAssets.initializeImportedFrames(meta, columns * rows);
        return 1;
    }

    private int importParticleEffectAsset(AssetImportContext ctx, ImportDialog.ImportItem item) {
        if (!isParticle(item.file)) {
            warnUnsupported(item.file);
            return 0;
        }

        return importParticleEffectWithImages(ctx.cfg, ctx.projectDir, item.file) ? 1 : 0;
    }

    private boolean importParticleEffectWithImages(ProjectConfig cfg,
                                                   FileHandle projectDir,
                                                   FileHandle originalPFile) {

        if (cfg == null || projectDir == null || originalPFile == null || !originalPFile.exists())
            return false;

        FileHandle effectsRoot = projectDir.child(StudioFs.DIR_ORIG_EFFECTS);
        effectsRoot.mkdirs();

        FileHandle imagesRoot = projectDir.child(StudioFs.DIR_ORIG_IMAGES);
        imagesRoot.mkdirs();

        ParticleEffect effect = new ParticleEffect();
        try {
            effect.loadEmitters(originalPFile);
        } catch (Exception ex) {
            Gdx.app.error("Import", "Failed to parse particle file: " + originalPFile.path(), ex);
            StudioLog.error("Asset import failed: " + originalPFile.name());
            return false;
        }

        Map<String, FileHandle> resolvedImages = new LinkedHashMap<>();
        boolean missingImage = false;

        for (ParticleEmitter emitter : effect.getEmitters()) {
            for (String imagePath : emitter.getImagePaths()) {

                String fileName = new File(imagePath.replace('\\', '/')).getName();
                FileHandle srcImg = resolveParticleImage(originalPFile, imagePath);

                if (srcImg == null || !srcImg.exists()) {
                    Gdx.app.error("Import", "Particle image missing: " + imagePath);
                    StudioLog.warn("Asset import warning: missing particle image " + fileName);
                    missingImage = true;
                    continue;
                }

                var existing = resolvedImages.putIfAbsent(fileName, srcImg);
                if (existing != null && !existing.equals(srcImg)) {
                    throw new IllegalArgumentException("Conflicting particle images: " + existing + " and " + srcImg);
                }
            }
        }

        if (missingImage) {
            StudioLog.error("Asset import failed: particle effect references missing images.");
            return false;
        }

        Map<String, String> renameMap = new LinkedHashMap<>();

        for (Map.Entry<String, FileHandle> imageEntry : resolvedImages.entrySet()) {
            String fileName = imageEntry.getKey();
            FileHandle srcImg = imageEntry.getValue();
            String base = baseName(fileName);

            AssetMeta meta = assetMetaDatabase.registerIfAbsent(
                    AssetType.IMAGE,
                    StudioFs.PREFIX_IMAGES + base,
                    null,
                    AssetMeta.AssetScope.INTERNAL
            );

            int id = meta.id();

            String newName = base + "__a" + id + "." + srcImg.extension();
            FileHandle dstImg = imagesRoot.child(newName);

            if (!dstImg.exists()) {
                srcImg.copyTo(dstImg);
            }

            assetMetaDatabase.updateSourceRelPath(
                    meta.id(),
                    StudioFs.DIR_ORIG_IMAGES + "/" + newName
            );

            renameMap.put(fileName, newName);
        }

        // Rewrite the .p file
        String content = originalPFile.readString("UTF-8");

        for (Map.Entry<String, String> entry : renameMap.entrySet()) {
            content = content.replace(entry.getKey(), entry.getValue());
        }

        FileHandle dstP = effectsRoot.child(originalPFile.name());
        dstP.writeString(content, false, "UTF-8");

        assetMetaDatabase.registerIfAbsent(
                AssetType.PARTICLE,
                StudioFs.PREFIX_EFFECTS + StudioFs.baseName(originalPFile.name()),
                StudioFs.DIR_ORIG_EFFECTS + "/" + dstP.name(),
                AssetMeta.AssetScope.USER
        );

        canvas.invalidateStudioParticleFallbacks();
        return true;
    }

    static FileHandle resolveParticleImage(FileHandle originalPFile, String imagePath) {

        String normalized = imagePath.replace('\\', '/');
        String fileName = new File(normalized).getName();

        FileHandle relativePath = originalPFile.parent().child(normalized);
        if (relativePath.exists()) return relativePath;

        FileHandle relative = originalPFile.parent().child(fileName);
        if (relative.exists()) return relative;

        FileHandle abs = Gdx.files.absolute(normalized);
        if (abs.exists()) return abs;

        return null;
    }

    static Array<String> findTileAnimationsUsingTileset(AssetMetaDatabase assetDb,
                                                        TileAnimationsMetaDatabase tileAnimationsDb,
                                                        int tilesetId) {
        Array<String> animationNames = new Array<>();
        if (assetDb == null || tileAnimationsDb == null || tileAnimationsDb.animations == null || tilesetId <= 0) {
            return animationNames;
        }

        Set<Integer> tileAssetIds = new HashSet<>();
        for (int i = 0; i < assetDb.size(); i++) {
            AssetMeta asset = assetDb.assetAt(i);
            if (asset instanceof TileAssetMeta tile && tile.tilesetId == tilesetId) {
                tileAssetIds.add(tile.id());
            }
        }
        if (tileAssetIds.isEmpty()) {
            return animationNames;
        }

        for (TileAnimationProjectDefData animation : tileAnimationsDb.animations) {
            if (animation == null) continue;
            if (tileAssetIds.contains(animation.baseTileAssetId)) {
                animationNames.add((animation.name != null && !animation.name.isBlank()
                        ? animation.name : "Tile animation " + animation.id) + " (base tile " + animation.baseTileAssetId + ")");
                continue;
            }
            if (animation.frameAssetIds == null) continue;
            for (int frameAssetId : animation.frameAssetIds) {
                if (tileAssetIds.contains(frameAssetId)) {
                    animationNames.add(animation.name != null && !animation.name.isBlank()
                            ? animation.name
                            : "Tile animation " + animation.id);
                    break;
                }
            }
        }
        return animationNames;
    }

    private ImageSize readImageSize(FileHandle file) {
        Pixmap pixmap = new Pixmap(file);
        try {
            return new ImageSize(pixmap.getWidth(), pixmap.getHeight());
        } finally {
            pixmap.dispose();
        }
    }

    private void warnUnsupported(FileHandle file) {
        String ext = file.extension();
        StudioLog.warn("Unsupported file format: " +
                (ext == null || ext.isBlank() ? file.name() : ("." + ext.toLowerCase(Locale.ROOT))));
    }

    private void splitGridImage(FileHandle sourceFile,
                                FileHandle outputDir,
                                int tileWidth,
                                int tileHeight,
                                String prefix) {
        if (sourceFile == null || !sourceFile.exists()) {
            throw new IllegalArgumentException("Source image is missing");
        }
        if (outputDir == null) {
            throw new IllegalArgumentException("Output directory is null");
        }
        if (tileWidth <= 0 || tileHeight <= 0) {
            throw new IllegalArgumentException("Tile size must be > 0");
        }

        outputDir.mkdirs();

        Pixmap source = new Pixmap(sourceFile);
        try {
            int imageWidth = source.getWidth();
            int imageHeight = source.getHeight();

            int columns = imageWidth / tileWidth;
            int rows = imageHeight / tileHeight;

            if (columns <= 0 || rows <= 0) {
                throw new IllegalStateException(
                        "Image is smaller than the requested grid size: "
                                + imageWidth + "x" + imageHeight
                                + " for tiles " + tileWidth + "x" + tileHeight
                );
            }

            if ((imageWidth % tileWidth) != 0 || (imageHeight % tileHeight) != 0) {
                StudioLog.warn(
                        "Grid split will ignore extra pixels: image="
                                + imageWidth + "x" + imageHeight
                                + ", tile=" + tileWidth + "x" + tileHeight
                );
            }

            for (int index = 0; index < rows * columns; index++) {
                Pixmap tile = StudioAnimationAssets.gridFrame(source, tileWidth, tileHeight, index);
                try {
                    String fileName = StudioAnimationAssets.frameFileName(prefix, index);
                    PixmapIO.writePNG(outputDir.child(fileName), tile);
                } finally {
                    tile.dispose();
                }
            }
        } finally {
            source.dispose();
        }
    }

    private static boolean isImage(FileHandle f) {
        return f != null && StudioFs.isImageFile(f.name());
    }

    private static boolean isParticle(FileHandle f) {
        return f != null && StudioFs.isParticleFile(f.name());
    }

    private static boolean isTsx(FileHandle f) {
        return f != null && "tsx".equalsIgnoreCase(f.extension());
    }

    private static ImportDialog.ImportType resolveAuto(FileHandle f) {
        if (f != null && "atlas".equalsIgnoreCase(f.extension())) return ImportDialog.ImportType.ATLAS;
        if (f != null && StudioFs.isParticleFile(f.name())) {
            return ImportDialog.ImportType.PARTICLE_EFFECT;
        }
        if (isTsx(f)) {
            return ImportDialog.ImportType.TILESET_TSX;
        }
        if (isImage(f)) {
            return ImportDialog.ImportType.IMAGE;
        }
        return ImportDialog.ImportType.IMAGE;
    }

    private static String baseName(String name) {
        return StudioFs.baseName(name);
    }

    private static String fileNameFromPath(String path) {
        return StudioFs.fileNameFromPath(path);
    }

    // ---------------------------------------------------------------------
    // WORLD / RENDER STATE RESET
    // ---------------------------------------------------------------------

    private void clearWorldAndRenderState() {

        if (canvas == null) return;

        canvas.resetEditingContexts();
        canvas.getPhysicsSelectionReconciler().clearSceneContext();
        World world = sceneContext().world();

        // Delete all entities
        IntBag bag = world.getAspectSubscriptionManager()
                .get(Aspect.all())
                .getEntities();

        int[] data = bag.getData();
        for (int i = 0, n = bag.size(); i < n; i++) {
            world.delete(data[i]);
        }

        // Process to flush deletions
        world.process();

        // Reset render memory
        canvas.clearRenderMemory();
        canvas.getTiledAllocatorService().reset();

        // Reset services studio
        sceneContext().selectionService().clearSelection();
        sceneContext().layerService().reset();

        // Nettoyage caches
        StandaloneTextureCache.clear(true);
        canvas.invalidateStandaloneAssetVisuals();

        // Reset historique
        clearCurrentSceneSaveRequired();
    }

    private void bindSceneIdentityAuthorities(SceneMeta meta) {
        sceneContext().identityRegistry().bind(sceneContext().world(), meta);
        canvas.getPhysicsService().setPhysicsShapeIdState(meta);
    }

    // ---------------------------------------------------------------------
    // UI / CALLBACKS / CONSISTENCY CHECKS
    // ---------------------------------------------------------------------

    private void refreshAssetsPanel() {
        canvas.invalidateAssetVisualMetadata();
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) return;

        if (assetsPanel != null) {
            assetsPanel.reloadFromProject(cfg);
            return;
        }

        AssetsPanel found = null;
        for (DockablePanel panel : app.getDockManager().getPanels()) {
            if (panel instanceof AssetsPanel ap) {
                found = ap;
                break;
            }
        }
        if (found != null) {
            assetsPanel = found;
            assetsPanel.reloadFromProject(cfg);
        }
    }

    // ---------------------------------------------------------------------
    // PROJECT VALIDATION HELPERS
    // ---------------------------------------------------------------------

    public static void requireValidExportRootOrThrow(ProjectConfig cfg, String operation) {
        if (cfg == null) throw new IllegalArgumentException("cfg is null");
        String exportRoot = cfg.exportRootPathDir;
        if (exportRoot == null || exportRoot.isBlank()) {
            String op = (operation == null || operation.isBlank()) ? "operation" : operation;
            throw new CancellationException(op + ": exportRootPathDir is required and cannot be blank.");
        }
        try {
            RuntimeExportPaths.userRootPath(Path.of(exportRoot));
        } catch (InvalidPathException ex) {
            String op = (operation == null || operation.isBlank()) ? "operation" : operation;
            throw new IllegalStateException(op + ": exportRootPathDir is invalid: " + exportRoot, ex);
        }
    }

    private static void rejectRuntimeExportProjectOrInvalidStudioKind(FileHandle projectFile) {
        JsonValue root;
        try {
            root = new com.badlogic.gdx.utils.JsonReader().parse(projectFile);
        } catch (Exception ex) {
            return;
        }
        String kind = (root != null) ? root.getString("projectKind", null) : null;
        if (RuntimeExport.RUNTIME_PROJECT_KIND.equals(kind)) {
            throw new IllegalStateException("This is an exported Pixscape runtime project, not a Studio project.");
        }
        if (kind != null && !ProjectConfig.STUDIO_PROJECT_KIND.equals(kind)) {
            throw new IllegalStateException("Unsupported project file kind: " + kind);
        }
    }

    private static void validateProjectPathSafetyOrThrow(FileHandle projectFile, FileHandle projectDir, ProjectConfig cfg) {
        if (projectFile == null || projectFile.isDirectory()) {
            throw new IllegalStateException("Project file is missing or invalid: " + (projectFile == null ? "<null>" : projectFile.path()));
        }
        if (projectDir == null || !projectDir.exists() || !projectDir.isDirectory()) {
            throw new IllegalStateException("Project directory is missing or invalid.");
        }
        requireValidExportRootOrThrow(cfg, "openProject");
    }

    static void cleanupFailedNewProjectDir(FileHandle projectDir, boolean projectDirExistedBeforeAttempt) {
        if (projectDir == null || !projectDir.exists() || projectDirExistedBeforeAttempt) return;
        projectDir.deleteDirectory();
    }

    static void resetProjectConfigToEmptyState() {
        ProjectConfig.setInstance(new ProjectConfig());
    }

    // ---------------------------------------------------------------------
    // INNER TYPES
    // ---------------------------------------------------------------------

    record OpenProjectContext(ProjectConfig config, FileHandle projectDir, String sceneName,
                              FileHandle assetsMetaFile) {
    }

    static final class SpatialSceneActivationException extends IllegalStateException {
        SpatialSceneActivationException(String message) {
            super(message);
        }
    }

    static final class TiledMapResolutionException extends IllegalStateException {
        TiledMapResolutionException(String message) {
            super(message);
        }
    }

    private record SaveExecutionPlan(ProjectConfig cfg,
                                     FileHandle studioDir,
                                     String sceneName,
                                     FileHandle sceneFile,
                                     String canonicalTag,
                                     boolean hasSceneToSave,
                                     SceneEditorContext source,
                                     World sourceWorld,
                                     SceneMeta sourceMeta,
                                     long sourceGeneration,
                                     int sourceAttachCount,
                                     String exportRoot) {
    }

    private record AssetImportContext(ProjectConfig cfg, FileHandle projectDir, FileHandle imagesRoot,
                                      FileHandle tilesRoot, FileHandle animRoot, String animRootRel,
                                      FileHandle effectsRoot) {
    }

    private record ImageSize(int width, int height) {
    }

}

