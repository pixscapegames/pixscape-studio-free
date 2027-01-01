package games.pixscape.studio.service.atlas;

import com.artemis.World;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import games.pixscape.runtime.service.AtlasRuntimeService;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.TileAnimationsMetaDatabase;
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
    private final Map<String, SceneAtlasCoverage.Validation> validatedAtlases = new HashMap<>();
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

    public AtlasInputSyncResult syncForAsyncSave(SceneEditorContext owner, AssetMetaDatabase assets,
                                                 TileAnimationsMetaDatabase animations) {
        var pending = ownsPendingPack(owner, currentPackGeneration()) ? pendingPack.inputs() : null;
        return inputService.syncSceneAtlasInputForSave(ProjectConfig.getInstance(), owner.world(), assets,
                animations, pending);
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
        if (enabled) prepareSceneNormals(project, tag, null,
                games.pixscape.studio.asset.AssetMetaDatabase.load(project.child(StudioFs.FILE_ASSETS_JSON)));
        FileHandle root = project.child(StudioFs.DIR_ATLASES);
        FileHandle preview = root.child(tag + games.pixscape.runtime.service.NormalMapAtlas.SUFFIX + ".atlas");
        if (enabled && !preview.exists() && hasNormalInputs(root.child(StudioFs.DIR_INPUT).child(tag))) {
            publishNormalMaps(tag, games.pixscape.runtime.service.NormalMapAtlas.embedded(tag, getAtlas(tag)));
        } else {
            replaceNormalMaps(tag, enabled ? preview : null);
        }
    }

    private static boolean hasNormalInputs(FileHandle colors) {
        FileHandle manifest = NormalAtlasPackingService.input(colors).child("sources.tsv");
        return manifest.exists() && !manifest.readString("UTF-8").isBlank();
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
            FileHandle colors = candidate.child("input");
            colors.mkdirs();
            for (String source : required) {
                FileHandle file = project.child(source);
                if (file.exists() && !file.isDirectory()) file.copyTo(colors.child(file.name()));
            }
            NormalAtlasPackingService.sync(project, colors, db, required);
            FileHandle output = candidate.child("output");
            NormalAtlasPackingService.pack(colors, output, "authoring");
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
     * Cold Scene activation: prepare newly declared normal resources without repacking color pages.
     */
    public boolean prepareSceneNormals(FileHandle project, String tag, java.util.Set<String> required,
                                           games.pixscape.studio.asset.AssetMetaDatabase db) {
        long diagnosticStarted = games.pixscape.studio.service.StartupDiagnostics.start();
        FileHandle root = project.child(StudioFs.DIR_ATLASES), colors = root.child(StudioFs.DIR_INPUT).child(tag);
        FileHandle colorDescriptor = root.child(tag + ".atlas");
        if (required == null && db != null && colorDescriptor.exists()) {
            required = new java.util.HashSet<>();
            var data = new TextureAtlas.TextureAtlasData(colorDescriptor, root, false);
            for (var region : data.getRegions()) {
                int marker = region.name.lastIndexOf("__a");
                if (marker < 0) continue;
                var asset = db.findById(Integer.parseInt(region.name.substring(marker + 3)));
                if (asset instanceof games.pixscape.studio.asset.TileAssetMeta tile && tile.normalSourceRelPath != null) {
                    String source = tile.sourceRelPath();
                    if (!colors.child(new FileHandle(source).name()).exists())
                        throw new IllegalStateException("Normal preparation requires scene color input: asset " + tile.id() + " in " + tag);
                    required.add(source);
                }
            }
        }
        FileHandle input = NormalAtlasPackingService.input(colors);
        var oldInputs = ProjectFileCleanupService.snapshotDirectory(input);
        var oldPages = ProjectFileCleanupService.snapshotAtlasPages(root, tag + games.pixscape.runtime.service.NormalMapAtlas.SUFFIX);
        FileHandle candidate = null;
        boolean publishing = false;
        try {
            var change = inputService.syncNormals(project, tag, db, required);
            FileHandle manifest = input.child("sources.tsv");
            boolean declared = manifest.exists() && !manifest.readString("UTF-8").isBlank();
            FileHandle descriptor = root.child(tag + games.pixscape.runtime.service.NormalMapAtlas.SUFFIX + ".atlas");
            if (!change.changed() && (declared == descriptor.exists()
                    || declared && SceneAtlasCoverage.coversInput(colors, colorDescriptor))) {
                games.pixscape.studio.service.StartupDiagnostics.record("prepare-normals", diagnosticStarted);
                return false;
            }
            candidate = games.pixscape.studio.io.AtomicDirectoryPublication.createCandidate(root.child(tag + "-normal-preparation"));
            NormalAtlasPackingService.pack(colors, candidate, tag);
            publishing = true;
            ProjectFileCleanupService.deleteSceneAtlasFiles(project, tag + games.pixscape.runtime.service.NormalMapAtlas.SUFFIX);
            for (FileHandle file : candidate.list()) file.copyTo(root.child(file.name()));
        } catch (RuntimeException failure) {
            if (publishing) {
                ProjectFileCleanupService.deleteSceneAtlasFiles(project, tag + games.pixscape.runtime.service.NormalMapAtlas.SUFFIX);
                ProjectFileCleanupService.restoreAtlasPagesFromSnapshot(root, oldPages);
            }
            ProjectFileCleanupService.restoreDirectoryFromSnapshot(input, oldInputs);
            throw failure;
        } finally {
            if (candidate != null) games.pixscape.studio.io.AtomicDirectoryPublication.discardCandidate(candidate);
        }
        games.pixscape.studio.service.StartupDiagnostics.record("prepare-normals", diagnosticStarted);
        return true;

    }

    /**
     * Import preflight uses the scene packer policy without publishing any atlas generation.
     */
    public static void validateTilesetImportCandidate(FileHandle candidate, java.util.List<String> colors) {
        if (colors.isEmpty()) return;
        FileHandle work = games.pixscape.studio.io.AtomicDirectoryPublication.createCandidate(candidate);
        try {
            FileHandle input = work.child("input");
            input.mkdirs();
            for (String path : colors) candidate.child(path).copyTo(input.child(path));
            FileHandle output = work.child("output");
            AtlasPackingService.packScene(input, output, "import-check");
            new TextureAtlas.TextureAtlasData(output.child("import-check.atlas"), output, false);
        } finally {
            games.pixscape.studio.io.AtomicDirectoryPublication.discardCandidate(work);
        }
    }

    /**
     * One synchronous import boundary: all packs finish before any visible page set is replaced.
     * The caller holds the source/catalog backup until this operation and resource acceptance succeed.
     */
    public void repackImportedScenes(ProjectConfig cfg, FileHandle project, java.util.Set<String> tags,
                                     Runnable synchronizeInputs, Runnable acceptResources) {
        repackImportedScenes(cfg, project, tags, synchronizeInputs, acceptResources, ignored -> {
        });
    }

    public void repackImportedScenes(ProjectConfig cfg, FileHandle project, java.util.Set<String> tags,
                                     Runnable synchronizeInputs, Runnable acceptResources,
                                     java.util.function.Consumer<String> progress) {
        if (hasAsyncPackQueuedOrRunningFor(null))
            throw new IllegalStateException("An atlas publication is pending; review the import after it completes.");
        repackImportedScenes(cfg, project, tags, synchronizeInputs, acceptResources, inputService, progress);
    }

    @FunctionalInterface
    interface ImportScenePacker {
        SceneAtlasCoverage.Validation pack(ProjectConfig cfg, String tag, FileHandle project, FileHandle output);
    }

    static void repackImportedScenes(ProjectConfig cfg, FileHandle project, java.util.Set<String> tags,
                                     Runnable synchronizeInputs, Runnable acceptResources, ImportScenePacker packer,
                                     SceneAtlasInputService inputs) {
        var packed = new HashMap<String, WorldAtlasPacker.Result>();
        FileHandle atlasRoot = project.child(StudioFs.DIR_ATLASES);
        Map<String, com.badlogic.gdx.utils.Array<ProjectFileCleanupService.FileSnapshotEntry>> oldPages = new HashMap<>();
        Map<String, com.badlogic.gdx.utils.Array<ProjectFileCleanupService.FileSnapshotEntry>> oldInputs = new HashMap<>();
        Map<String, com.badlogic.gdx.utils.Array<ProjectFileCleanupService.FileSnapshotEntry>> oldNormalInputs = new HashMap<>();
        Map<String, FileHandle> outputs = new HashMap<>();
        boolean publicationStarted = false;
        Throwable operationFailure = null;
        try {
            for (String tag : tags) {
                oldPages.put(tag, ProjectFileCleanupService.snapshotAtlasPages(atlasRoot, tag));
                oldInputs.put(tag, ProjectFileCleanupService.snapshotDirectory(atlasRoot.child(StudioFs.DIR_INPUT).child(tag)));
                oldNormalInputs.put(tag, ProjectFileCleanupService.snapshotDirectory(NormalAtlasPackingService.input(atlasRoot.child(StudioFs.DIR_INPUT).child(tag))));
            }
            synchronizeInputs.run();
            for (String tag : tags) {
                FileHandle output = games.pixscape.studio.io.AtomicDirectoryPublication.createCandidate(atlasRoot.child(tag));
                outputs.put(tag, output);
                var checked = packer.pack(cfg, tag, project, output);
                if (inputs != null) {
                    packed.put(tag, checked.packing());
                }
            }
            publicationStarted = true;
            for (String tag : tags) {
                ProjectFileCleanupService.deleteSceneAtlasFiles(project, tag);
                for (FileHandle file : outputs.get(tag).list()) {
                    requireRemoved(atlasRoot.child(file.name()));
                    file.copyTo(atlasRoot.child(file.name()));
                }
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
            for (String tag : oldInputs.keySet()) {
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
                    ProjectFileCleanupService.restoreDirectoryFromSnapshot(atlasRoot.child(StudioFs.DIR_INPUT).child(tag), oldInputs.get(tag));
                    ProjectFileCleanupService.restoreDirectoryFromSnapshot(NormalAtlasPackingService.input(atlasRoot.child(StudioFs.DIR_INPUT).child(tag)), oldNormalInputs.get(tag));
                } catch (RuntimeException rollbackFailure) {
                    if (publicationStarted && inputs != null) {
                        inputs.forgetReplacedPages(project, tag);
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
        packed.forEach((tag, result) -> inputs.accept(project, tag, result));
    }

    static void repackImportedScenes(ProjectConfig cfg, FileHandle project, java.util.Set<String> tags,
                                     Runnable synchronizeInputs, Runnable acceptResources, ImportScenePacker packer) {
        repackImportedScenes(cfg, project, tags, synchronizeInputs, acceptResources, packer, null);
    }

    static void repackImportedScenes(ProjectConfig cfg, FileHandle project, java.util.Set<String> tags,
                                     Runnable synchronizeInputs, Runnable acceptResources,
                                     SceneAtlasInputService inputs, java.util.function.Consumer<String> progress) {
        repackImportedScenes(cfg, project, tags, synchronizeInputs, acceptResources, (config, tag, root, output) -> {
            progress.accept("Packing scene " + tag + "...");
            return SceneAtlasLoaderService.packSceneAtlasToDirectory(config, tag, root, output, inputs);
        }, inputs);
    }

    private StudioAssetVisualResolver assetVisualResolver;

    /**
     * Scene-only worker result: temporary atlas files plus the prepared GPU publication.
     */
    static final class ScenePrepared implements AutoCloseable {
        private final String sceneTag;
        private final FileHandle outputDir;
        private final FileHandle atlasFile;
        private final SceneAtlasCoverage.Validation validation;
        private final boolean inputsChangedDuringPack;
        private PreparedAtlasPublication preparedPublication;
        private SceneAtlasInputService.PreparedInputs inputs;
        private FileHandle projectDirectory;
        private ProjectConfig projectOwner;
        private SceneEditorContext contextOwner;
        private long contextGeneration;

        ScenePrepared(String sceneTag, FileHandle outputDir, FileHandle atlasFile,
                      SceneAtlasCoverage.Validation validation,
                      PreparedAtlasPublication preparedPublication,
                      boolean inputsChangedDuringPack) {
            this.sceneTag = sceneTag;
            this.outputDir = outputDir;
            this.atlasFile = atlasFile;
            this.validation = validation;
            this.inputsChangedDuringPack = inputsChangedDuringPack;
            this.preparedPublication = preparedPublication;
        }

        private String sceneTag() {
            return sceneTag;
        }

        FileHandle outputDir() {
            return outputDir;
        }

        private FileHandle atlasFile() {
            return atlasFile;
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
            if (inputs != null) {
                inputs.close();
                inputs = null;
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
                long contextGeneration = owner.generation();
                AtlasPackProgress progress = new AtlasPackProgress();
                pendingPack = new PendingPack(projectOwner, owner, contextGeneration, inputs, requestedGeneration, progress);
                return (target, generation, reason) -> {
                    ScenePrepared prepared = packAsyncToTemp(inputs, generation, normals, progress);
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
        if (disposed) return;
        repackCoordinator.update();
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
        validatedAtlases.remove(tag);
    }

    private static FileHandle repackMarker(FileHandle project, String tag) {
        if (tag.isBlank() || tag.contains("/") || tag.contains("\\") || tag.contains(":")
                || tag.equals(".") || tag.equals("..")) {
            throw new IllegalArgumentException("Invalid scene tag: " + tag);
        }
        return project.child(StudioFs.DIR_ATLASES).child(tag + REPACK_REQUIRED_FILE);
    }

    private static FileHandle oldMarker(FileHandle project, String tag) {
        return project.child(StudioFs.DIR_ATLASES).child(StudioFs.DIR_INPUT).child(tag).child(REPACK_REQUIRED_FILE);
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

    /**
     * Reuses the last complete descriptor check while inputs and published files are unchanged.
     */
    public boolean coversCurrentInput(String tag, FileHandle inputDir, FileHandle atlasFile) {
        try {
            if (isRepackRequired(atlasFile.parent().parent(), tag)) {
                return false;
            }
            SceneAtlasCoverage.InputSnapshot current = SceneAtlasCoverage.snapshot(inputDir);
            SceneAtlasCoverage.Validation cached = validatedAtlases.get(tag);
            if (cached != null && cached.stillCurrent(current, atlasFile)) return true;
            SceneAtlasCoverage.Validation checked = SceneAtlasCoverage.validate(current, atlasFile);
            validatedAtlases.put(tag, checked);
            return true;
        } catch (RuntimeException invalid) {
            validatedAtlases.remove(tag);
            return false;
        }
    }

    static ScenePrepared packAsyncToTemp(
            SceneAtlasInputService.InputRequest request,
            long generation,
            boolean normalMaps, AtlasPackProgress progress
    ) {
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
        SceneAtlasInputService.PreparedInputs inputs = null;
        try {
            progress.preparingInputs();
            inputs = SceneAtlasInputService.prepare(request);
            SceneAtlasCoverage.Validation validation = SceneAtlasLoaderService.packPreparedInputs(
                    inputs, outputDir, progress);

            FileHandle atlasFile = outputDir.child(sceneTag + ".atlas");
            FileHandle pngFile = outputDir.child(sceneTag + ".png");

            waitForAtlasFiles(atlasFile, pngFile);
            preparedPublication = PreparedAtlasPublication.prepare(sceneTag, generation, atlasFile, normalMaps,
                    progress::prepared);
            progress.publishing();

            ScenePrepared result = new ScenePrepared(
                    sceneTag,
                    outputDir,
                    atlasFile,
                    validation,
                    preparedPublication,
                    false
            );
            result.inputs = inputs;
            result.projectDirectory = projectDir;
            return result;
        } catch (SceneAtlasLoaderService.InputsChangedDuringPackException changed) {
            if (inputs != null) {
                inputs.close();
            }
            ScenePrepared result = new ScenePrepared(sceneTag, outputDir, outputDir.child(sceneTag + ".atlas"),
                    null, null, true);
            result.projectDirectory = projectDir;
            return result;
        } catch (RuntimeException | Error failure) {
            if (inputs != null) {
                inputs.close();
            }
            if (preparedPublication != null) preparedPublication.close();
            outputDir.deleteDirectory();
            throw failure;
        }
    }

    private static void waitForAtlasFiles(FileHandle atlasFile, FileHandle pngFile) {
        long timeout = System.currentTimeMillis() + 5000L;

        while (System.currentTimeMillis() < timeout) {
            if (Thread.currentThread().isInterrupted()) {
                throw new RuntimeException("Async pack interrupted");
            }

            if (atlasFile.exists() && pngFile.exists() && pngFile.length() > 0) {
                return;
            }

            try {
                Thread.sleep(10L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Async pack interrupted", ex);
            }
        }

        throw new IllegalStateException("Atlas files not fully written: " + atlasFile.path());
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
        games.pixscape.runtime.service.NormalMapAtlas uploadedNormals = null;
        com.badlogic.gdx.utils.Array<ProjectFileCleanupService.FileSnapshotEntry> previousPageFiles = null;
        FileHandle replacementRoot = null;
        boolean replacingFiles = false, runtimePublished = false;
        games.pixscape.studio.io.AtomicDirectoryPublication.Published inputPublication = null;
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
            if (artifact.projectDirectory != null && !artifact.projectDirectory.equals(
                    StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()))) {
                throw new IllegalStateException("Atlas project changed before publication: " + tag);
            }
            if (artifact.inputsChangedDuringPack) {
                Gdx.app.log(TAG, "Discarding obsolete atlas inputs scene=" + tag + " gen=" + generation);
                requestAsyncPack(tag, AsyncAtlasRepackCoordinator.RepackReason.GENERIC);
                return;
            }
            if (artifact.validation == null) {
                throw new IllegalStateException("Prepared atlas has no input validation: " + tag);
            }
            ProjectConfig cfg = ProjectConfig.getInstance();
            FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
            FileHandle atlasesDir = projectDir.child(StudioFs.DIR_ATLASES);
            FileHandle currentInput = atlasesDir.child(StudioFs.DIR_INPUT).child(tag);
            boolean inputsCurrent = artifact.inputs != null
                    ? inputService.isCurrent(artifact.inputs.request) && artifact.inputs.filesCurrent()
                    : artifact.validation.input().sameFiles(SceneAtlasCoverage.snapshot(currentInput));
            if (!inputsCurrent) {
                Gdx.app.log(TAG, "Discarding obsolete atlas inputs scene=" + tag + " gen=" + generation);
                requestAsyncPack(tag, AsyncAtlasRepackCoordinator.RepackReason.GENERIC);
                return;
            }
            if (preparedPublisher != null) {
                if (artifact.inputs != null) {
                    inputPublication = artifact.inputs.publish();
                }
                replacementRoot = atlasesDir;
                preparedPublisher.publish(artifact, atlasesDir);
                completePublishedPack(tag, generation, artifact, publishedValidation(artifact, currentInput,
                        atlasesDir.child(tag + ".atlas")), projectDir);
                if (inputPublication != null) {
                    inputPublication.commit();
                    inputService.published(artifact.inputs.request);
                }
                inputService.accept(projectDir, tag, artifact.validation.packing());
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
            uploadedNormals = uploaded.takeNormals();

            long phaseStarted = System.nanoTime();
            replacementRoot = atlasesDir;
            previousPageFiles = ProjectFileCleanupService.snapshotAtlasPages(atlasesDir, tag);
            replacingFiles = true;
            if (artifact.inputs != null) {
                inputPublication = artifact.inputs.publish();
            }
            ProjectFileCleanupService.deleteSceneAtlasFiles(projectDir, tag);
            moveAtlasArtifactToFinalDir(artifact, atlasesDir);
            deleteAndCopyNs = System.nanoTime() - phaseStarted;
            SceneAtlasCoverage.Validation publishedValidation = publishedValidation(artifact, currentInput,
                    atlasesDir.child(tag + ".atlas"));

            phaseStarted = System.nanoTime();
            // The option may have been re-enabled since the worker prepared color pages.
            if (uploadedNormals == null && usesNormalMaps(tag)) {
                FileHandle normals = atlasesDir.child(tag + games.pixscape.runtime.service.NormalMapAtlas.SUFFIX + ".atlas");
                if (!normals.exists())
                    uploadedNormals = games.pixscape.runtime.service.NormalMapAtlas.embedded(tag, uploaded.atlas());
                else
                    uploadedNormals = new games.pixscape.runtime.service.NormalMapAtlas(tag, normals, uploaded.atlas());
            }
            publishPreparedAtlas(tag, uploaded.takeAtlas(), uploadedNormals);
            uploadedNormals = null;
            runtimePublished = true;
            if (inputPublication != null) {
                inputPublication.commit();
                inputService.published(artifact.inputs.request);
            }
            atlasPublicationNs = System.nanoTime() - phaseStarted;

            phaseStarted = System.nanoTime();
            boolean published = snapshotManager.publishPreparedSnapshot(
                    tag,
                    generation,
                    repackCoordinator.currentGeneration(),
                    uploaded
            );
            publishNs = System.nanoTime() - phaseStarted;
            uploaded = null;
            if (!published) {
                throw new IllegalStateException("Prepared GPU snapshot became stale during publication.");
            }

            // Inactive owners catch up during attach, before their first render. Never touch
            // the World currently displayed merely because it shares this render surface.
            canvas.synchronizeAtlasPublication(artifact.contextOwner);
            completePublishedPack(tag, generation, artifact, publishedValidation, projectDir);
            inputService.accept(projectDir, tag, artifact.validation.packing());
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
            validatedAtlases.remove(tag);
            lastCompletion = new PackCompletion(tag, generation, failure);
            if (Gdx.app != null) Gdx.app.error(TAG,
                    "Atlas publication failed scene=" + tag + " gen=" + generation, failure);
        } finally {
            if (inputPublication != null) {
                inputPublication.close();
            }
            if (uploaded != null) uploaded.close();
            if (uploadedNormals != null) uploadedNormals.dispose();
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

    private static SceneAtlasCoverage.Validation publishedValidation(ScenePrepared artifact,
                                                                     FileHandle input, FileHandle atlas) {
        var validation = artifact.validation.at(atlas);
        return artifact.inputs == null ? validation : new SceneAtlasCoverage.Validation(
                SceneAtlasCoverage.snapshot(input), validation.atlas(), validation.pages());
    }

    private void completePublishedPack(String tag, long generation, ScenePrepared artifact,
                                       SceneAtlasCoverage.Validation validation,
                                       FileHandle projectDir) {
        if (generation != repackCoordinator.currentGeneration()
                || (artifact.inputs != null && !inputService.isCurrent(artifact.inputs.request))) {
            throw new IllegalStateException("Superseded WORLD publication: " + tag);
        }
        clearRepackRequired(projectDir, tag);
        validatedAtlases.put(tag, validation);
        lastCompletion = new PackCompletion(tag, generation, null);
    }

    /** Load-only publication of an existing atlas; no packing or file replacement. */
    public void publishLoadedAtlas(PreparedAtlasPublication.Uploaded uploaded) {
        String tag = uploaded.sceneTag();
        validatedAtlases.remove(tag);
        publishPreparedAtlas(tag, uploaded.takeAtlas(), uploaded.takeNormals());
        requestTiledFallbackValidation();
    }

    private void publishPreparedAtlas(String tag, TextureAtlas atlas, games.pixscape.runtime.service.NormalMapAtlas normals) {
        // The owner has been checked. A settings save may precede its queued GL refresh.
        if (canvas != null) {
            setSceneFilters(ProjectConfig.getInstance().sceneFilters());
        }
        publishOwnedAtlas(tag, atlas, normals);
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
        for (var page : artifact.validation.pages()) {
            moveAtlasFile(artifact, atlasesDir, page);
        }
        moveAtlasFile(artifact, atlasesDir, artifact.validation.atlas());
    }

    private static void moveAtlasFile(ScenePrepared artifact, FileHandle root, SceneAtlasCoverage.FileStamp file) {
        var source = java.nio.file.Path.of(file.path());
        String name = source.getFileName().toString();
        if (!source.getParent().equals(artifact.outputDir().file().toPath())
                || !ProjectFileCleanupService.isSceneAtlasFile(artifact.sceneTag(), name)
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
        validatedAtlases.remove(tag);
        super.load(tag, atlasFile, usesNormalMaps(tag));
        if (assetVisualResolver != null) {
            assetVisualResolver.invalidateAtlasTag(tag);
        }
        requestTiledFallbackValidation();
    }

    @Override
    public void unload(String tag) {
        validatedAtlases.remove(tag);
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
        validatedAtlases.clear();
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
