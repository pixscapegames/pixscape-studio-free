package games.pixscape.studio.service.atlas;

import com.artemis.World;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import games.pixscape.runtime.service.AtlasRuntimeService;
import games.pixscape.runtime.service.NormalMapAtlas;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.io.AtomicDirectoryPublication;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.GpuSnapshotManager;
import games.pixscape.studio.service.PreparedAtlasPublication;
import games.pixscape.studio.service.ProjectFileCleanupService;
import games.pixscape.studio.service.asset.StudioAssetVisualResolver;
import games.pixscape.studio.ui.main.WorldCanvas;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.function.LongSupplier;

public final class AtlasStudioService extends AtlasRuntimeService {
    @Override
    protected boolean allowsNormalPreview() {
        return true;
    }

    @Override
    protected boolean usesStandardPublicationRevisions() {
        // Prepared uploads are published through the inherited publication path.
        return true;
    }


    private final WorldCanvas canvas;
    private final SceneAtlasInputService inputService = new SceneAtlasInputService();

    public SceneAtlasInputService inputService() {
        return inputService;
    }

    private final AsyncAtlasRepackCoordinator<ScenePrepared> repackCoordinator;
    private final PreparedPublisher preparedPublisher;
    private volatile boolean disposed = false;
    private PackCompletion lastCompletion;
    private PendingPack pendingPack;

    private record PendingPack(ProjectConfig project, SceneEditorContext owner, long contextGeneration,
                               SceneAtlasInputService.InputRequest inputs, long generation, AtlasPackProgress progress) {
    }

    public boolean ownsPendingPack(SceneEditorContext owner, long generation) {
        PendingPack pack = pendingPack;
        return pack != null && pack.generation() == generation && pack.project() == ProjectConfig.getInstance()
                && pack.owner() == owner && !owner.isDisposed() && pack.contextGeneration() == owner.generation()
                && pack.inputs().tag().equals(owner.sceneIdentity())
                && pack.inputs().project().equals(StudioFs.requireStudioProjectDir(pack.project()));
    }

    public AtlasPackProgress.Sample packProgress(SceneEditorContext owner, long generation) {
        return ownsPendingPack(owner, generation) ? pendingPack.progress().latest() : null;
    }

    private boolean importing;

    public boolean isImporting() {
        return importing;
    }

    public void beginImport() {
        requireWritableSources();
        importing = true;
    }

    public void endImport() {
        importing = false;
    }

    public void requireWritableSources() {
        if (importing) {
            throw new IllegalStateException("Tileset import in progress. Retry after it finishes.");
        }
        if (repackCoordinator.hasActiveWorkers()) {
            throw new IllegalStateException("WORLD is reading project images. Retry after packing finishes.");
        }
    }

    public boolean pendingMatches(SceneEditorContext owner, long generation) {
        return ownsPendingPack(owner, generation) && inputService.isCurrent(pendingPack.inputs());
    }

    private static final String REPACK_REQUIRED_FILE = ".repack-required";

    public record PackCompletion(String sceneTag, long generation, Throwable failure) {
    }

    @FunctionalInterface
    interface PreparedPublisher {
        void publish(ScenePrepared artifact, FileHandle atlasesDir);
    }

    private static final String TAG = "AtlasStudioService";

    /**
     * Cold per-tag lookup; scene documents can retain independent GPU publications.
     */
    public static boolean usesNormalMaps(String sceneTag) {
        for (var entry : ProjectConfig.getInstance().getScenesMap())
            if (sceneTag.equals(ProjectConfig.sceneDirName(entry.value)))
                return entry.value.lightingEnabled && entry.value.useNormalMaps;
        return true;
    }

    /**
     * Command-time normal-only replacement. Color pages and snapshots keep their identity.
     */
    public void prepareSceneNormalMaps(games.pixscape.studio.configuration.SceneMeta scene, boolean enabled) {
        String tag = ProjectConfig.sceneDirName(scene);
        if (tag == null || getAtlas(tag) == null) return;
        FileHandle project = StudioFs.requireStudioProjectDir(ProjectConfig.getInstance());
        FileHandle root = project.child(StudioFs.DIR_ATLASES);
        FileHandle preview = root.child(tag + games.pixscape.runtime.service.NormalMapAtlas.SUFFIX + ".atlas");
        if (enabled && !preview.exists()) {
            publishNormalMaps(tag, games.pixscape.runtime.service.NormalMapAtlas.embedded(tag, getAtlas(tag)));
        } else {
            replaceNormalMaps(tag, enabled ? preview : null);
        }
    }

    /**
     * Isolated Game Object authoring uses grouped normal pages and full-image color coordinates.
     */
    public void prepareAuthoringNormals(FileHandle project, World world, java.util.Set<String> required,
                                        games.pixscape.studio.asset.AssetMetaDatabase db) {
        boolean declared = false;
        for (int i = 0; i < db.size(); i++)
            if (db.assetAt(i) instanceof games.pixscape.studio.asset.TileAssetMeta tile
                    && tile.normalSourceRelPath != null && required.contains(tile.sourceRelPath())) {
                declared = true;
                break;
            }
        if (!declared) {
            world.getSystem(games.pixscape.runtime.system.LightingGeometrySystem.class).publishAuthoringNormals(null);
            return;
        }
        FileHandle candidate = games.pixscape.studio.io.AtomicDirectoryPublication.createCandidate(project.child(StudioFs.DIR_ATLASES).child("authoring-normals"));
        boolean transferred = false;
        try {
            FileHandle output = candidate.child("output");
        NormalAtlasPackingService.pack(project, db, required, output, "authoring");
        FileHandle descriptor = output.child("authoring.normals.atlas");
            if (descriptor.exists()) {
                world.getSystem(games.pixscape.runtime.system.LightingGeometrySystem.class)
                        .publishAuthoringNormals(new games.pixscape.runtime.service.NormalMapAtlas("authoring", descriptor, null),
                                () -> games.pixscape.studio.io.AtomicDirectoryPublication.discardCandidate(candidate));
                transferred = true;
            }
        } finally {
            if (!transferred) games.pixscape.studio.io.AtomicDirectoryPublication.discardCandidate(candidate);
        }
    }

    /**
     * Import preflight uses the scene packer policy without publishing any atlas generation.
     */
    public static void validateTilesetImportCandidate(FileHandle project, java.util.List<String> colors) {
        if (colors.isEmpty()) {
            return;
        }
        var work = games.pixscape.studio.io.AtomicDirectoryPublication.createCandidate(project.child("import-check"));
        try {
            var sources = new java.util.ArrayList<WorldAtlasPacker.Source>();
            for (String path : colors) {
                var relative = java.nio.file.Path.of(path);
                sources.add(new WorldAtlasPacker.Source(WorldAtlasPacker.colorKey(relative.getFileName().toString()),
                        relative, null));
            }
            AtlasPackingService.packScene(project, sources, work, "import-check", null, null, java.util.Set.of());
        } finally {
            games.pixscape.studio.io.AtomicDirectoryPublication.discardCandidate(work);
        }
    }

    /**
     * One synchronous import boundary: all packs finish before any visible page set is replaced.
     * The caller holds the source/catalog backup until this operation and resource acceptance succeed.
     */
    public void repackImportedScenes(ProjectConfig cfg, FileHandle project, java.util.Set<String> tags,
                                     Runnable acceptResources, java.util.function.Consumer<String> progress) {
        repackImportedScenes(cfg, project, tags, acceptResources, inputService, progress, Runnable::run);
    }

    public void repackImportedScenes(ProjectConfig cfg, FileHandle project, java.util.Set<String> tags,
                                     Runnable acceptResources, java.util.function.Consumer<String> progress,
                                     java.util.function.Consumer<Runnable> onUi) {
        repackImportedScenes(cfg, project, tags, acceptResources, inputService, progress, onUi);
    }

    @FunctionalInterface
    interface ImportScenePacker {
        WorldAtlasPacker.Result pack(ProjectConfig cfg, String tag, FileHandle project, FileHandle output);
    }

    private static void repackImportedScenes(ProjectConfig cfg, FileHandle project, java.util.Set<String> tags,
                                     Runnable acceptResources, ImportScenePacker packer,
                                     SceneAtlasInputService inputs, java.util.function.Consumer<Runnable> onUi,
                                     Map<String, SceneAtlasInputService.InputRequest> requests) {
        var packed = new HashMap<String, WorldAtlasPacker.Result>();
        FileHandle atlasRoot = project.child(StudioFs.DIR_ATLASES);
        var publication = new PagePublication(atlasRoot);
        Map<String, FileHandle> outputs = new HashMap<>();
        try {
            for (String tag : tags) {
                FileHandle output = AtomicDirectoryPublication.createCandidate(atlasRoot.child(tag));
                outputs.put(tag, output);
                packed.put(tag, packer.pack(cfg, tag, project, output));
            }
            for (String tag : tags) {
                publication.prepare(tag, outputs.get(tag), packed.get(tag), requests.get(tag));
            }
            publication.install();
            // Only private entries remain here, including links to retained pages.
            for (FileHandle output : outputs.values()) {
                AtomicDirectoryPublication.discardCandidate(output);
            }
            outputs.clear();
            acceptResources.run();
            for (String tag : tags) {
                clearRepackRequired(project, tag);
            }
            publication.commit();
        } catch (RuntimeException | Error failure) {
            boolean restored = publication.rollback(failure);
            for (String tag : tags) {
                try {
                    requireRepack(project, tag);
                } catch (RuntimeException markerFailure) {
                    failure.addSuppressed(markerFailure);
                }
            }
            for (FileHandle output : outputs.values()) {
                try {
                    AtomicDirectoryPublication.discardCandidate(output);
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            if (!restored) {
                if (inputs != null) {
                    onUi.accept(() -> tags.forEach(tag -> inputs.forgetReplacedPages(project, tag)));
                }
                throw publication.uncertain(failure);
            }
            throw failure;
        }
        // Only the entire accepted batch can become a source of reusable pages.
        if (inputs != null && !packed.isEmpty()) {
            onUi.accept(() -> packed.forEach((tag, result) -> inputs.accept(project, tag, result)));
        }
    }

    static void repackImportedScenes(ProjectConfig cfg, FileHandle project, java.util.Set<String> tags,
                                     Runnable acceptResources, ImportScenePacker packer) {
        repackImportedScenes(cfg, project, tags, acceptResources, packer, null, Runnable::run, Map.of());
    }

    static void repackImportedScenes(ProjectConfig cfg, FileHandle project, java.util.Set<String> tags,
                                     Runnable acceptResources,
                                     SceneAtlasInputService inputs, java.util.function.Consumer<String> progress,
                                     java.util.function.Consumer<Runnable> onUi) {
        var requests = new HashMap<String, SceneAtlasInputService.InputRequest>();
        if (!tags.isEmpty()) {
            onUi.accept(() -> tags.forEach(tag -> requests.put(tag, inputs.capture(project, tag))));
        }
        repackImportedScenes(cfg, project, tags, () -> {
            if (!requests.isEmpty()) {
                onUi.accept(() -> {
                    for (var request : requests.values()) {
                        if (!inputs.isCurrent(request)) {
                            throw new IllegalStateException("Scene changed during import: " + request.tag());
                        }
                    }
                });
            }
            acceptResources.run();
        }, (config, tag, root, output) -> {
            progress.accept("Packing scene " + tag + "...");
            return SceneAtlasLoaderService.pack(requests.get(tag), output, null);
        }, inputs, onUi, requests);
    }

    private StudioAssetVisualResolver assetVisualResolver;

    /**
     * Scene-only worker result: temporary atlas files plus the prepared GPU publication.
     */
    static final class ScenePrepared implements AutoCloseable {
        private final String sceneTag;
        private final FileHandle outputDir;
        private final WorldAtlasPacker.Result packing;
        private PreparedAtlasPublication preparedPublication;
        private SceneAtlasInputService.InputRequest inputs;
        private ProjectConfig projectOwner;
        private SceneEditorContext contextOwner;
        private long contextGeneration;

        ScenePrepared(String sceneTag, FileHandle outputDir,
                      WorldAtlasPacker.Result packing,
                      PreparedAtlasPublication preparedPublication) {
            this.sceneTag = sceneTag;
            this.outputDir = outputDir;
            this.packing = packing;
            this.preparedPublication = preparedPublication;
        }

        private String sceneTag() {
            return sceneTag;
        }

        FileHandle outputDir() {
            return outputDir;
        }

        private PreparedAtlasPublication takePreparedPublication() {
            PreparedAtlasPublication taken = preparedPublication;
            preparedPublication = null;
            return taken;
        }

        @Override
        public void close() {
            if (preparedPublication != null) {
                preparedPublication.close();
                preparedPublication = null;
            }
            try {
                if (outputDir.exists()) AtomicDirectoryPublication.discardCandidate(outputDir);
            } catch (RuntimeException ignored) {
            }
        }
    }

    public AtlasStudioService(WorldCanvas canvas) {
        this.canvas = canvas;
        this.repackCoordinator = new AsyncAtlasRepackCoordinator<>(new AsyncAtlasRepackCoordinator.PackRunner<ScenePrepared>() {
            @Override
            public AsyncAtlasRepackCoordinator.PackRunner<ScenePrepared> capture(String tag, long requestedGeneration) {
                FileHandle project = StudioFs.requireStudioProjectDir(ProjectConfig.getInstance());
                var inputs = inputService.capture(project, tag);
                boolean normals = usesNormalMaps(tag);
                ProjectConfig projectOwner = ProjectConfig.getInstance();
                SceneEditorContext owner = canvas != null ? canvas.findAtlasOwner(tag) : null;
                if (owner == null) {
                    throw new IllegalStateException("No live Scene owns atlas publication: " + tag);
                }
                var snapshots = canvas.getGpuSnapshotManager();
                boolean reuse = snapshots != null && inputService.installed(inputs, getAtlas(tag))
                        && snapshots.canCopyLayers(tag);
                long contextGeneration = owner.generation();
                AtlasPackProgress progress = new AtlasPackProgress();
                pendingPack = new PendingPack(projectOwner, owner, contextGeneration, inputs, requestedGeneration, progress);
                return (target, generation, reason) -> {
                    ScenePrepared prepared = packAsyncToTemp(inputs, generation, normals, progress, reuse);
                    prepared.projectOwner = projectOwner;
                    prepared.contextOwner = owner;
                    prepared.contextGeneration = contextGeneration;
                    return prepared;
                };
            }

            @Override
            public ScenePrepared pack(String tag, long generation, AsyncAtlasRepackCoordinator.RepackReason reason) {
                throw new IllegalStateException("Scene inputs must be captured before scheduling");
            }
        });
        this.preparedPublisher = null;
    }

    AtlasStudioService(WorldCanvas canvas,
                       AsyncAtlasRepackCoordinator.PackRunner<ScenePrepared> runner,
                       ExecutorService executor, LongSupplier clock) {
        this(canvas, runner, executor, clock, null);
    }

    AtlasStudioService(WorldCanvas canvas,
                       AsyncAtlasRepackCoordinator.PackRunner<ScenePrepared> runner,
                       ExecutorService executor, LongSupplier clock,
                       PreparedPublisher preparedPublisher) {
        this.canvas = canvas;
        this.repackCoordinator = new AsyncAtlasRepackCoordinator<>(
                runner, executor, clock, 0);
        this.preparedPublisher = preparedPublisher;
    }

    public void setAssetVisualResolver(StudioAssetVisualResolver assetVisualResolver) {
        this.assetVisualResolver = assetVisualResolver;
    }

    public void requestAsyncPack(String sceneTag) {
        requestAsyncPack(sceneTag, AsyncAtlasRepackCoordinator.RepackReason.GENERIC);
    }

    public long requestAsyncPack(String sceneTag, AsyncAtlasRepackCoordinator.RepackReason reason) {
        if (sceneTag == null || sceneTag.isBlank()) {
            throw new IllegalArgumentException("sceneTag is blank");
        }
        if (disposed) {
            if (reason == AsyncAtlasRepackCoordinator.RepackReason.SAVE) {
                throw new IllegalStateException("Atlas service is disposed during save");
            }
            return repackCoordinator.currentGeneration();
        }
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (canvas != null && cfg != null && cfg.projectDirectoryPath != null
                && !cfg.projectDirectoryPath.isBlank()) {
            markRepackRequired(StudioFs.requireStudioProjectDir(cfg), sceneTag);
        }
        long generation = repackCoordinator.requestAsyncPack(sceneTag, reason);
        markPublicationPending(sceneTag);
        return generation;
    }

    /** Undo can precede both the next ECS subscription flush and a ready publication. */
    public boolean cancelPendingPack(SceneEditorContext owner) {
        if (!ownsPendingPack(owner, currentPackGeneration())) {
            return false;
        }
        pendingPack = null;
        repackCoordinator.cancelPending();
        return true;
    }

    public void markDirty(String sceneTag) {
        requestAsyncPack(sceneTag);
    }

    public void updateAsyncPack() {
        if (!disposed && !importing) {
            repackCoordinator.update();
        }
    }

    public boolean isPackInProgress() {
        return repackCoordinator.isAsyncPackRunning();
    }

    public boolean isPackRequested() {
        return repackCoordinator.isAsyncPackRequested();
    }

    public boolean hasAsyncPackQueuedOrRunningFor(String sceneTag) {
        return repackCoordinator.hasQueuedOrRunningFor(sceneTag);
    }

    public long currentPackGeneration() {
        return repackCoordinator.currentGeneration();
    }

    public String currentPackSceneTag() {
        return repackCoordinator.currentTargetKey();
    }

    public PackCompletion lastPackCompletion() {
        return lastCompletion;
    }

    /**
     * A marker survives failed work and restart; atlas region names cannot prove pixel freshness.
     */
    public void markRepackRequired(FileHandle projectDir, String tag) {
        requireRepack(projectDir, tag);
    }

    private static FileHandle repackMarker(FileHandle project, String tag) {
        if (tag.isBlank() || tag.contains("/") || tag.contains("\\") || tag.contains(":")
                || tag.equals(".") || tag.equals("..")) {
            throw new IllegalArgumentException("Invalid scene tag: " + tag);
        }
        return project.child(StudioFs.DIR_ATLASES).child(tag + REPACK_REQUIRED_FILE);
    }

    private static FileHandle oldMarker(FileHandle project, String tag) {
        return project.child(StudioFs.DIR_ATLASES).child("input").child(tag).child(REPACK_REQUIRED_FILE);
    }

    public static boolean isRepackRequired(FileHandle project, String tag) {
        return repackMarker(project, tag).exists() || oldMarker(project, tag).exists();
    }

    static void requireRepack(FileHandle project, String tag) {
        var marker = repackMarker(project, tag);
        var legacy = oldMarker(project, tag);
        if (Files.exists(legacy.file().toPath(), LinkOption.NOFOLLOW_LINKS)) {
            checkMarker(legacy);
        }
        if (!marker.exists()) {
            games.pixscape.studio.io.AtomicDirectoryPublication.rejectSymlinks(marker.file().toPath());
            marker.parent().mkdirs();
            try {
                Files.createFile(marker.file().toPath());
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot mark WORLD for repacking: " + marker, failure);
            }
        } else {
            checkMarker(marker);
        }
    }

    private static void checkMarker(FileHandle marker) {
        var path = marker.file().toPath();
        games.pixscape.studio.io.AtomicDirectoryPublication.rejectSymlinks(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || marker.length() != 0) {
            throw new IllegalStateException("Unexpected file at WORLD marker: " + marker);
        }
    }

    public static void clearRepackRequired(FileHandle project, String tag) {
        var marker = repackMarker(project, tag);
        for (var file : java.util.List.of(oldMarker(project, tag), marker)) {
            if (file.exists()) {
                checkMarker(file);
                if (!file.delete()) {
                    throw new IllegalStateException("Cannot clear WORLD marker: " + file);
                }
            }
        }
    }

    static ScenePrepared packAsyncToTemp(
            SceneAtlasInputService.InputRequest request,
            long generation,
            boolean normalMaps, AtlasPackProgress progress
    ) {
        return packAsyncToTemp(request, generation, normalMaps, progress, false);
    }

    private static ScenePrepared packAsyncToTemp(SceneAtlasInputService.InputRequest request, long generation,
                                                 boolean normalMaps, AtlasPackProgress progress, boolean reuse) {
        String sceneTag = request.tag();
        FileHandle projectDir = request.project();

        FileHandle atlasesDir = projectDir.child(StudioFs.DIR_ATLASES);
        FileHandle tmpRoot = atlasesDir.child(".tmp");
        FileHandle outputDir = tmpRoot.child(sceneTag + "-gen" + generation);

        checkDirectory(atlasesDir.file().toPath());
        checkDirectory(tmpRoot.file().toPath());
        try {
            Files.createDirectories(tmpRoot.file().toPath());
            Files.createDirectory(outputDir.file().toPath());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot create private WORLD output: " + outputDir, failure);
        }

        PreparedAtlasPublication preparedPublication = null;
        try {
            progress.preparingInputs();
            var packing = SceneAtlasLoaderService.pack(request, outputDir, progress);
            var atlasFile = outputDir.child(sceneTag + ".atlas");
            preparedPublication = PreparedAtlasPublication.prepare(sceneTag, generation, atlasFile, normalMaps,
                    progress::prepared, reuse ? packing.plan().retained : java.util.Set.of());
            progress.publishing();

            var result = new ScenePrepared(sceneTag, outputDir, packing, preparedPublication);
            result.inputs = request;
            return result;
        } catch (RuntimeException | Error failure) {
            if (preparedPublication != null) preparedPublication.close();
            try {
                AtomicDirectoryPublication.discardCandidate(outputDir);
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    // ============================================================
    // APPLY ON MAIN THREAD
    // ============================================================

    public void applyIfPackReady() {
        AsyncAtlasRepackCoordinator.PackFailure workerFailure = repackCoordinator.pollFailure();
        if (workerFailure != null) {
            pendingPack = null;
            lastCompletion = new PackCompletion(workerFailure.targetKey(), workerFailure.generation(),
                    workerFailure.cause());
        }
        AsyncAtlasRepackCoordinator.Prepared<ScenePrepared> preparedResult =
                repackCoordinator.pollReadyAsyncPack();

        if (preparedResult == null) return;

        final long generation = preparedResult.generation();
        ScenePrepared artifact = preparedResult.takePayload();

        final String tag = artifact.sceneTag();

        Gdx.app.log(TAG, "Applying async pack for scene=" + tag + " gen=" + generation);

        PreparedAtlasPublication.Uploaded uploaded = null;
        PagePublication publication = null;
        TextureAtlas previousAtlas = null;
        long applyStarted = System.nanoTime();
        long fileReplaceNs = 0L;
        long atlasPublicationNs = 0L;
        long publishNs = 0L;
        long workerPagePreparationNs = 0L;
        long workerPageFileReadNs = 0L;
        long workerPageDecodeNormalizeNs = 0L;
        long pageTextureUploadNs = 0L;
        long textureArrayUploadNs = 0L;
        long atlasAssemblyNs = 0L;
        try {
            if (artifact.contextOwner != null && (artifact.projectOwner != ProjectConfig.getInstance()
                    || !canvas.ownsSceneContext(artifact.contextOwner)
                    || artifact.contextOwner.generation() != artifact.contextGeneration
                    || !tag.equals(artifact.contextOwner.sceneIdentity()))) {
                throw new IllegalStateException("Atlas owner was closed or replaced before publication: " + tag);
            }
            if (artifact.inputs != null && !artifact.inputs.project().equals(
                    StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()))) {
                throw new IllegalStateException("Atlas project changed before publication: " + tag);
            }
            if (artifact.packing == null) {
                throw new IllegalStateException("Prepared atlas has no validated WORLD result: " + tag);
            }
            ProjectConfig cfg = ProjectConfig.getInstance();
            FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
            FileHandle atlasesDir = projectDir.child(StudioFs.DIR_ATLASES);
            if (artifact.inputs != null && !inputService.isCurrent(artifact.inputs)) {
                if (inputService.hasProjection(projectDir, tag)) {
                    requestAsyncPack(tag);
                } else {
                    throw new IllegalStateException("WORLD sources changed for " + tag + ". Save to rebuild the atlas.");
                }
                return;
            }

            GpuSnapshotManager snapshotManager = preparedPublisher == null ? canvas.getGpuSnapshotManager() : null;
            if (preparedPublisher == null) {
                if (snapshotManager == null) {
                    throw new IllegalStateException("GPU snapshot manager is unavailable.");
                }

                PreparedAtlasPublication preparedPublication = artifact.takePreparedPublication();
                if (preparedPublication == null) {
                    throw new IllegalStateException("Atlas artifact has no prepared publication candidate.");
                }
                if (preparedPublication.reusesPages() && !inputService.installed(artifact.inputs, getAtlas(tag))) {
                    preparedPublication.close();
                    requestAsyncPack(tag);
                    return;
                }
                if (!usesNormalMaps(tag)) preparedPublication.omitNormalMaps();
                long currentGeneration = repackCoordinator.currentGeneration();
                if (!snapshotManager.acceptPreparedPublication(preparedPublication, currentGeneration)) return;

                uploaded = snapshotManager.uploadPreparedPublication(
                        tag,
                        generation,
                        currentGeneration,
                        atlasesDir
                );
                if (uploaded == null) return;
                workerPagePreparationNs = uploaded.pagePixelsPreparationNs();
                workerPageFileReadNs = uploaded.pageFileReadNs();
                workerPageDecodeNormalizeNs = uploaded.pageDecodeNormalizeNs();
                pageTextureUploadNs = uploaded.pageTextureUploadNs();
                textureArrayUploadNs = uploaded.textureArrayUploadNs();
                atlasAssemblyNs = uploaded.atlasAssemblyNs();
                if (generation != repackCoordinator.currentGeneration()) return;
            }

            long phaseStarted = System.nanoTime();
            previousAtlas = getAtlas(tag);
            publication = new PagePublication(atlasesDir);
            publication.prepare(tag, artifact.outputDir(), artifact.packing, artifact.inputs);
            publication.install();
            fileReplaceNs = System.nanoTime() - phaseStarted;
            SceneAtlasCoverage.checkFiles(artifact.packing.plan(), atlasesDir.file().toPath());
            if (preparedPublisher != null) {
                preparedPublisher.publish(artifact, atlasesDir);
                completePublishedPack(tag, generation, artifact, projectDir);
                publication.commit();
                return;
            }
            phaseStarted = System.nanoTime();
            // The option may have been re-enabled since the worker prepared color pages.
            if (usesNormalMaps(tag)) {
                uploaded.ensureNormals(atlasesDir.child(tag + games.pixscape.runtime.service.NormalMapAtlas.SUFFIX + ".atlas"));
            }
            atlasPublicationNs = System.nanoTime() - phaseStarted;

            phaseStarted = System.nanoTime();
            refreshSceneFilters();
            boolean published = snapshotManager.publishPreparedSnapshot(
                    tag,
                    generation,
                    repackCoordinator.currentGeneration(),
                    uploaded,
                    ready -> {
                        if (generation != repackCoordinator.currentGeneration())
                            throw new IllegalStateException("Superseded WORLD publication: " + tag);
                        publishPreparedAtlas(tag, ready);
                    }
            );
            publishNs = System.nanoTime() - phaseStarted;
            uploaded = null;
            if (!published) {
                throw new IllegalStateException("Prepared GPU snapshot became stale during publication.");
            }

            publication.commit();
            // Inactive owners catch up during attach, before their first render. Never touch
            // the World currently displayed merely because it shares this render surface.
            canvas.synchronizeAtlasPublication(artifact.contextOwner);
            completePublishedPack(tag, generation, artifact, projectDir);
        } catch (RuntimeException | Error failure) {
            Throwable reported = failure;
            if (publication != null) {
                // Runtime may already own the new textures even if a later notification failed.
                if (getAtlas(tag) != previousAtlas) {
                    publication.commit();
                    inputService.forgetReplacedPages(artifact.inputs.project(), tag);
                } else if (!publication.rollback(failure)) {
                    reported = publication.uncertain(failure);
                    inputService.forgetReplacedPages(artifact.inputs.project(), tag);
                }
            }
            lastCompletion = new PackCompletion(tag, generation, reported);
            if (Gdx.app != null) {
                Gdx.app.error(TAG, "Atlas publication failed scene=" + tag + " gen=" + generation, reported);
            }
        } finally {
            if (uploaded != null) uploaded.close();
            if (pendingPack != null && pendingPack.generation() == generation) {
                pendingPack = null;
            }
            artifact.close();
            if (Boolean.getBoolean(GpuSnapshotManager.PROPERTY_DIAGNOSTICS)) {
                Gdx.app.log(TAG,
                        "PREPARED_ATLAS_APPLY scene=" + tag
                                + " generation=" + generation
                                + " fileReplaceMs=" + ms(fileReplaceNs)
                                + " workerPageDecodePrepareMs=" + ms(workerPagePreparationNs)
                                + " workerPageFileReadMs=" + ms(workerPageFileReadNs)
                                + " workerPageDecodeNormalizeMs=" + ms(workerPageDecodeNormalizeNs)
                                + " pageTextureGlUploadMs=" + ms(pageTextureUploadNs)
                                + " textureArrayGlUploadMs=" + ms(textureArrayUploadNs)
                                + " atlasRegionAssemblyMs=" + ms(atlasAssemblyNs)
                                + " runtimeAtlasPublicationMs=" + ms(atlasPublicationNs)
                                + " preparedPublishMs=" + ms(publishNs)
                                + " totalMs=" + ms(System.nanoTime() - applyStarted));
            }
        }
    }

    private void completePublishedPack(String tag, long generation, ScenePrepared artifact, FileHandle projectDir) {
        if (generation != repackCoordinator.currentGeneration()
                || (artifact.inputs != null && !inputService.isCurrent(artifact.inputs))) {
            throw new IllegalStateException("Superseded WORLD publication: " + tag);
        }
        clearRepackRequired(projectDir, tag);
        inputService.accept(projectDir, tag, artifact.packing, getAtlas(tag));
        lastCompletion = new PackCompletion(tag, generation, null);
    }

    /** Load-only publication of an existing atlas; no packing or file replacement. */
    public void publishLoadedAtlas(PreparedAtlasPublication.Uploaded uploaded) {
        String tag = uploaded.sceneTag();
        refreshSceneFilters();
        publishPreparedAtlas(tag, uploaded);
        requestTiledFallbackValidation();
    }

    private void refreshSceneFilters() {
        // The owner has been checked. A settings save may precede its queued GL refresh.
        if (canvas != null) {
            setSceneFilters(ProjectConfig.getInstance().sceneFilters());
        }
    }

    private void publishPreparedAtlas(String tag, PreparedAtlasPublication.Uploaded uploaded) {
        TextureAtlas previous = getAtlas(tag);
        // Runtime disposes the owned set on either rejection or replacement. Shared textures
        // stay outside both disposal sets until the surviving owner is known.
        for (var page : uploaded.borrowedPages()) previous.getTextures().remove(page);
        try {
            publishOwnedAtlas(tag, uploaded.takeAtlas(), uploaded.takeNormals());
        } finally {
            for (var page : uploaded.borrowedPages()) getAtlas(tag).getTextures().add(page);
        }
        if (assetVisualResolver != null) {
            assetVisualResolver.invalidateAtlasTag(tag);
        }
    }

    private static float ms(long ns) {
        return ns / 1_000_000f;
    }

    // One reversible set of moves for a single upload or an entire import. No file contents are buffered.
    private static final class PagePublication {
        private final Path root;
        private final List<Path> previous = new ArrayList<>();
        private final List<Path> candidates = new ArrayList<>();
        private Path backup;
        private int saved;
        private int installed;

        PagePublication(FileHandle atlases) {
            root = atlases.file().toPath().toAbsolutePath().normalize();
            checkDirectory(root);
            checkDirectory(root.resolve(".tmp"));
        }

        void prepare(String tag, FileHandle output, WorldAtlasPacker.Result result,
                     SceneAtlasInputService.InputRequest request) {
            Path directory = output.file().toPath().toAbsolutePath().normalize();
            checkDirectory(directory);
            var prior = request == null ? null : request.accepted();
            var old = files(root, tag, prior);
            old.addAll(files(root, tag + NormalMapAtlas.SUFFIX, null));
            var next = files(directory, tag, result);
            if (!next.contains(directory.resolve(tag + ".atlas"))) {
                throw new IllegalStateException("Missing WORLD descriptor for " + tag);
            }
            for (Path file : next) {
                Path target = root.resolve(file.getFileName());
                if (result != null && result.plan().retained.contains(file.getFileName().toString())) {
                    if (!old.remove(target)) {
                        throw new IllegalStateException("Missing retained WORLD page: " + target);
                    }
                    continue;
                }
                if (!old.contains(target) && !Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("Cannot replace unowned WORLD file: " + target);
                }
                candidates.add(file);
            }
            previous.addAll(old.reversed());
        }

        // A live plan identifies its files. At cold start and for separate normals use the descriptor,
        // never the directory's contents or a prefix match. Keep the descriptor last for installation.
        private LinkedHashSet<Path> files(Path directory, String tag, WorldAtlasPacker.Result result) {
            Path descriptor = directory.resolve(tag + ".atlas");
            var files = new LinkedHashSet<Path>();
            if (result != null && result.plan().descriptor() != null) {
                if (!descriptor.equals(result.plan().descriptor())) {
                    throw new IllegalStateException("Unexpected WORLD descriptor: " + result.plan().descriptor());
                }
                files.addAll(result.plan().pages().values());
            } else {
                if (Files.notExists(descriptor, LinkOption.NOFOLLOW_LINKS)) {
                    return files;
                }
                requireRegular(descriptor);
                var data = new TextureAtlas.TextureAtlasData(new FileHandle(descriptor.toFile()),
                        new FileHandle(directory.toFile()), false);
                for (var page : data.getPages()) {
                    Path path = directory.resolve(page.name);
                    if (!page.name.equals(path.getFileName().toString())) {
                        throw new IllegalStateException("Unexpected WORLD page name: " + page.name);
                    }
                    files.add(path);
                }
                if (files.isEmpty() || files.size() != data.getPages().size || data.getRegions().isEmpty()) {
                    throw new IllegalStateException("Unrecognized WORLD descriptor: " + descriptor);
                }
            }
            for (Path page : files) {
                String name = page.getFileName().toString();
                if (!directory.equals(page.getParent()) || !name.endsWith(".png")
                        || !ProjectFileCleanupService.isAtlasPageFile(tag, name)) {
                    throw new IllegalStateException("Unexpected WORLD page: " + page);
                }
            }
            files.add(descriptor);
            if (directory.equals(root)) {
                files.removeIf(file -> Files.notExists(file, LinkOption.NOFOLLOW_LINKS));
            }
            files.forEach(PagePublication::requireRegular);
            return files;
        }

        private static void requireRegular(Path path) {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Unsafe WORLD file: " + path);
            }
        }

        void install() {
            try {
                if (!previous.isEmpty()) {
                    backup = Files.createTempDirectory(root, ".backup-world-");
                    for (Path file : previous) {
                        Files.move(file, backup.resolve(file.getFileName()));
                        saved++;
                    }
                }
                for (Path file : candidates) {
                    Files.move(file, root.resolve(file.getFileName()));
                    installed++;
                }
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot publish WORLD files: " + failure.getMessage(), failure);
            }
        }

        boolean rollback(Throwable failure) {
            boolean restored = true;
            while (installed > 0) {
                Path file = candidates.get(--installed);
                try {
                    Files.deleteIfExists(root.resolve(file.getFileName()));
                } catch (IOException | RuntimeException error) {
                    failure.addSuppressed(error);
                    restored = false;
                }
            }
            while (saved > 0) {
                Path file = previous.get(--saved);
                try {
                    Files.move(backup.resolve(file.getFileName()), file);
                } catch (IOException | RuntimeException error) {
                    failure.addSuppressed(error);
                    restored = false;
                }
            }
            if (restored) {
                commit();
            }
            return restored;
        }

        IllegalStateException uncertain(Throwable failure) {
            return new IllegalStateException("WORLD publication state uncertain. Check " +
                    (backup == null ? root : backup), failure);
        }

        void commit() {
            if (backup == null) {
                return;
            }
            try {
                for (int i = 0; i < saved; i++) {
                    Files.delete(backup.resolve(previous.get(i).getFileName()));
                }
                Files.delete(backup);
                backup = null;
            } catch (IOException | RuntimeException cleanup) {
                if (Gdx.app != null) {
                    Gdx.app.error(TAG, "Cannot clean up WORLD backup " + backup, cleanup);
                }
            }
        }
    }

    private static void checkDirectory(Path path) {
        AtomicDirectoryPublication.rejectSymlinks(path);
        try {
            Path existing = path.toAbsolutePath().normalize();
            while (existing.getParent() != null && Files.notExists(existing, LinkOption.NOFOLLOW_LINKS)) {
                existing = existing.getParent();
            }
            if (!existing.equals(existing.toRealPath())) {
                throw new IllegalStateException("Unsafe WORLD directory: " + path);
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot inspect WORLD directory: " + path, failure);
        }
    }

    @Override
    public void load(String tag, FileHandle atlasFile) {
        super.load(tag, atlasFile, usesNormalMaps(tag));
        if (assetVisualResolver != null) {
            assetVisualResolver.invalidateAtlasTag(tag);
        }
        requestTiledFallbackValidation();
    }

    @Override
    public void unload(String tag) {
        super.unload(tag);
        if (assetVisualResolver != null) {
            assetVisualResolver.invalidateAtlasTag(tag);
        }
        requestTiledFallbackValidation();
    }

    @Override
    public void unloadAll() {
        pendingPack = null;
        repackCoordinator.cancelPending();
        lastCompletion = null;
        inputService.clearProject();
        super.unloadAll();
        if (assetVisualResolver != null) {
            assetVisualResolver.invalidateAll();
        }
        requestTiledFallbackValidation();
    }

    private void requestTiledFallbackValidation() {
        if (canvas != null) {
            canvas.requestTiledFallbackValidation();
        }
    }

    public synchronized void disposeAsyncPack() {
        if (disposed) return;
        disposed = true;
        pendingPack = null;
        repackCoordinator.dispose();
    }
}
