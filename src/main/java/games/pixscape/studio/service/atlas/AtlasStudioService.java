package games.pixscape.studio.service.atlas;

import com.artemis.World;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import games.pixscape.runtime.service.AtlasRuntimeService;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.GpuSnapshotManager;
import games.pixscape.studio.service.PreparedAtlasPublication;
import games.pixscape.studio.service.ProjectFileCleanupService;
import games.pixscape.studio.service.asset.StudioAssetVisualResolver;
import games.pixscape.studio.ui.main.WorldCanvas;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.HashMap;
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

    static void repackImportedScenes(ProjectConfig cfg, FileHandle project, java.util.Set<String> tags,
                                     Runnable acceptResources, ImportScenePacker packer,
                                     SceneAtlasInputService inputs, java.util.function.Consumer<Runnable> onUi) {
        var packed = new HashMap<String, WorldAtlasPacker.Result>();
        FileHandle atlasRoot = project.child(StudioFs.DIR_ATLASES);
        Map<String, com.badlogic.gdx.utils.Array<ProjectFileCleanupService.FileSnapshotEntry>> oldPages = new HashMap<>();
        Map<String, FileHandle> outputs = new HashMap<>();
        boolean publicationStarted = false;
        Throwable operationFailure = null;
        try {
            for (String tag : tags) {
                oldPages.put(tag, ProjectFileCleanupService.snapshotAtlasPages(atlasRoot, tag));
            }
            for (String tag : tags) {
                FileHandle output = games.pixscape.studio.io.AtomicDirectoryPublication.createCandidate(atlasRoot.child(tag));
                outputs.put(tag, output);
                var checked = packer.pack(cfg, tag, project, output);
                if (inputs != null) {
                    packed.put(tag, checked);
                }
            }
            publicationStarted = true;
            for (String tag : tags) {
                ProjectFileCleanupService.deleteSceneAtlasFiles(project, tag);
                FileHandle output = outputs.get(tag);
                FileHandle descriptor = output.child(tag + ".atlas");
                for (FileHandle file : output.list()) {
                    if (!file.equals(descriptor)) {
                        moveAtlasFile(tag, output, atlasRoot, file.file().toPath());
                    }
                }
                moveAtlasFile(tag, output, atlasRoot, descriptor.file().toPath());
            }
            // Required cleanup still belongs to the reversible part of the import.
            for (FileHandle output : outputs.values())
                games.pixscape.studio.io.AtomicDirectoryPublication.discardCandidate(output);
            outputs.clear();
            acceptResources.run();
            for (String tag : tags) {
                clearRepackRequired(project, tag);
            }
        } catch (RuntimeException | Error failure) {
            operationFailure = failure;
            for (String tag : oldPages.keySet()) {
                try {
                    requireRepack(project, tag);
                } catch (RuntimeException markerFailure) {
                    failure.addSuppressed(markerFailure);
                }
                try {
                    if (publicationStarted) {
                        ProjectFileCleanupService.deleteSceneAtlasFiles(project, tag);
                        ProjectFileCleanupService.restoreAtlasPagesFromSnapshot(atlasRoot, oldPages.get(tag));
                    }
                } catch (RuntimeException rollbackFailure) {
                    if (publicationStarted && inputs != null) {
                        onUi.accept(() -> inputs.forgetReplacedPages(project, tag));
                    }
                    failure.addSuppressed(rollbackFailure);
                }
            }
            throw failure;
        } finally {
            for (FileHandle output : outputs.values()) {
                try {
                    games.pixscape.studio.io.AtomicDirectoryPublication.discardCandidate(output);
                } catch (RuntimeException cleanupFailure) {
                    if (operationFailure != null) operationFailure.addSuppressed(cleanupFailure);
                    else throw cleanupFailure;
                }
            }
        }
        // Only the entire accepted batch can become a source of reusable pages.
        if (!packed.isEmpty()) {
            onUi.accept(() -> packed.forEach((tag, result) -> inputs.accept(project, tag, result)));
        }
    }

    static void repackImportedScenes(ProjectConfig cfg, FileHandle project, java.util.Set<String> tags,
                                     Runnable acceptResources, ImportScenePacker packer) {
        repackImportedScenes(cfg, project, tags, acceptResources, packer, null, Runnable::run);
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
        }, inputs, onUi);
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
                if (outputDir.exists()) outputDir.deleteDirectory();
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

        if (outputDir.exists()) {
            outputDir.deleteDirectory();
        }
        outputDir.mkdirs();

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
            outputDir.deleteDirectory();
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
        com.badlogic.gdx.utils.Array<ProjectFileCleanupService.FileSnapshotEntry> previousPageFiles = null;
        FileHandle replacementRoot = null;
        boolean replacingFiles = false, runtimePublished = false;
        long applyStarted = System.nanoTime();
        long deleteAndCopyNs = 0L;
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

            if (preparedPublisher != null) {
                replacementRoot = atlasesDir;
                preparedPublisher.publish(artifact, atlasesDir);
                SceneAtlasCoverage.checkFiles(artifact.packing.plan(), atlasesDir.file().toPath());
                completePublishedPack(tag, generation, artifact, projectDir);
                return;
            }
            GpuSnapshotManager snapshotManager = canvas.getGpuSnapshotManager();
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

            long phaseStarted = System.nanoTime();
            replacementRoot = atlasesDir;
            previousPageFiles = ProjectFileCleanupService.snapshotAtlasPages(atlasesDir, tag);
            replacingFiles = true;
            ProjectFileCleanupService.deleteSceneAtlasFiles(projectDir, tag);
            moveAtlasArtifactToFinalDir(artifact, atlasesDir);
            deleteAndCopyNs = System.nanoTime() - phaseStarted;
            SceneAtlasCoverage.checkFiles(artifact.packing.plan(), atlasesDir.file().toPath());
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

            runtimePublished = true;
            // Inactive owners catch up during attach, before their first render. Never touch
            // the World currently displayed merely because it shares this render surface.
            canvas.synchronizeAtlasPublication(artifact.contextOwner);
            completePublishedPack(tag, generation, artifact, projectDir);
        } catch (RuntimeException | Error failure) {
            if (replacingFiles && !runtimePublished) try {
                ProjectFileCleanupService.deleteSceneAtlasFiles(replacementRoot.parent(), tag);
                ProjectFileCleanupService.restoreAtlasPagesFromSnapshot(replacementRoot, previousPageFiles);
                replacementRoot = null;
            } catch (RuntimeException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            if (replacementRoot != null) {
                inputService.forgetReplacedPages(replacementRoot.parent(), tag);
            }
            lastCompletion = new PackCompletion(tag, generation, failure);
            if (Gdx.app != null) Gdx.app.error(TAG,
                    "Atlas publication failed scene=" + tag + " gen=" + generation, failure);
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
                                + " fileReplaceMs=" + ms(deleteAndCopyNs)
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

    // A reused candidate page may still share a file with the old publication if deletion failed.
    private static void requireRemoved(FileHandle target) {
        if (!Files.notExists(target.file().toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Cannot replace existing atlas file: " + target);
        }
    }

    static void moveAtlasArtifactToFinalDir(ScenePrepared artifact, FileHandle atlasesDir) {
        // Upload has finished. Transfer only the validated generation, descriptor last.
        var plan = artifact.packing.plan();
        for (var page : plan.pages().values()) {
            moveAtlasFile(artifact.sceneTag(), artifact.outputDir(), atlasesDir, page);
        }
        moveAtlasFile(artifact.sceneTag(), artifact.outputDir(), atlasesDir, plan.descriptor());
    }

    private static void moveAtlasFile(String tag, FileHandle output, FileHandle root, java.nio.file.Path source) {
        String name = source.getFileName().toString();
        if (!source.getParent().equals(output.file().toPath().toAbsolutePath().normalize())
                || !ProjectFileCleanupService.isSceneAtlasFile(tag, name)
                || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Invalid atlas candidate file: " + source);
        }
        FileHandle target = root.child(name);
        requireRemoved(target);
        try {
            Files.move(source, target.file().toPath());
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot publish atlas file: " + target, failure);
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
