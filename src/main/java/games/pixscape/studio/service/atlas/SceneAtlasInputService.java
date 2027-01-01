package games.pixscape.studio.service.atlas;

import com.artemis.Aspect;
import com.artemis.ComponentMapper;
import com.artemis.World;
import com.artemis.utils.IntBag;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.ParticleEffect;
import com.badlogic.gdx.graphics.g2d.ParticleEmitter;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.ParticleEmitterComponent;
import games.pixscape.runtime.component.TiledAnimationComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.tiled.TileChunk;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.TileAnimationsMetaDatabase;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.configuration.SceneRuntimeAvailabilityData;
import games.pixscape.studio.history.initializer.GenericEntitySnapshotData;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphEntry;
import games.pixscape.studio.service.gameobject.GameObjectAssetService;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

public final class SceneAtlasInputService {

    private static final String TAG = "SceneAtlasInputService";

    // Save/Preview retains deferred inputs covered by a compatible candidate. Authoritative
    // membership still removes requests whose entities have been undone or deleted.
    private final java.util.Map<String, Set<String>> deferredAnimations = new java.util.HashMap<>();
    private final java.util.Map<String, SceneInputs> inputs = new java.util.HashMap<>();

    private static final class SceneInputs {
        long revision;
        final Set<Path> changed = new HashSet<>();
        WorldAtlasPacker.Result accepted;

        void replacingColor(String name) {
            if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".png")) {
                replacing(AtlasPackingService.colorSource(name));
            }
        }

        void replacing(WorldAtlasPacker.Source source) {
            // New regions are always read at worker start, including additions during debounce.
            if (accepted == null) {
                // A copy before installation must not be trusted as part of the old publication.
                changed.add(source.path());
            } else if (accepted.plan().regions().containsKey(source.key())) {
                changed.add(source.path());
                revision++;
            }
        }
    }

    private SceneInputs inputs(String key) {
        return inputs.computeIfAbsent(key, ignored -> new SceneInputs());
    }

    void clearProject() {
        deferredAnimations.clear();
        inputs.clear();
    }

    private static String scope(FileHandle project, String tag) {
        return project.file().toPath().toAbsolutePath().normalize() + "::" + tag;
    }

    public boolean deferAnimationInput(FileHandle project, String tag, String relativeDirectory) {
        if (tag == null || tag.isBlank() || relativeDirectory == null || relativeDirectory.isBlank()) {
            return false;
        }
        String key = scope(project, tag);
        if (!deferredAnimations.computeIfAbsent(key, ignored -> new HashSet<>()).add(relativeDirectory)) {
            return false;
        }
        inputs(key).revision++;
        return true;
    }

    record InputRequest(FileHandle project, String tag, Set<String> animations, long revision,
                        WorldAtlasPacker.Result accepted, Set<Path> changed) {
    }

    InputRequest capture(FileHandle project, String tag) {
        String key = scope(project, tag);
        var state = inputs(key);
        return new InputRequest(project, tag, Set.copyOf(deferredAnimations.getOrDefault(key, Set.of())),
                state.revision, state.accepted, Set.copyOf(state.changed));
    }

    boolean isCurrent(InputRequest request) {
        var state = inputs.get(scope(request.project(), request.tag()));
        return state != null && request.revision() == state.revision && request.accepted() == state.accepted;
    }

    public void resumeInstalled(FileHandle project, String tag, TextureAtlas atlas) {
        String key = scope(project, tag);
        var state = inputs(key);
        // Never replace a live plan, including one whose page files were explicitly forgotten.
        if (state.accepted != null) {
            return;
        }
        var descriptor = project.child(StudioFs.DIR_ATLASES).child(tag + ".atlas");
        if (atlas == null || !descriptor.exists()) {
            Gdx.app.log(TAG, "No installed WORLD atlas for " + tag);
        } else if (!state.changed.isEmpty() || deferredAnimations.containsKey(key)
                || AtlasStudioService.isRepackRequired(inputDir(project, tag))) {
            Gdx.app.log(TAG, "WORLD inputs pending before opening " + tag);
        } else {
            try {
                state.accepted = AtlasPackingService.worldProducer(tag).resume(
                        descriptor.file().toPath().toAbsolutePath().normalize(), atlas);
            } catch (IllegalArgumentException incompatible) {
                Gdx.app.log(TAG, "Cannot resume WORLD " + tag + ": " + incompatible.getMessage());
            }
        }
    }

    /** Only the last accepted publication can establish which pixels its descriptor names. */
    public WorldAtlasPacker.Plan publishedPlan(FileHandle project, String tag) {
        String key = scope(project, tag);
        var state = inputs.get(key);
        if (state == null || state.accepted == null || !state.changed.isEmpty()
                || deferredAnimations.containsKey(key) || AtlasStudioService.isRepackRequired(inputDir(project, tag))) {
            return null;
        }
        var plan = state.accepted.plan();
        return plan.descriptor() == null ? null : plan;
    }

    void accept(FileHandle project, String tag, WorldAtlasPacker.Result result) {
        if (result == null) {
            return;
        }
        var state = inputs(scope(project, tag));
        state.accepted = result.withFilesAt(project.child(StudioFs.DIR_ATLASES).file().toPath().toAbsolutePath().normalize());
        state.changed.clear();
    }

    void forgetReplacedPages(FileHandle project, String tag) {
        var state = inputs.get(scope(project, tag));
        if (state != null && state.accepted != null) {
            state.accepted = state.accepted.withFilesAt(null);
        }
    }

    void published(InputRequest request) {
        String key = scope(request.project(), request.tag());
        Set<String> pending = deferredAnimations.get(key);
        if (isCurrent(request) && pending != null) {
            pending.removeAll(request.animations());
            if (pending.isEmpty()) {
                deferredAnimations.remove(key);
            }
        }
    }

    /** Worker-only preparation. No World, mutable ProjectConfig, GL, or live input writes. */
    static PreparedInputs prepare(InputRequest request) {
        FileHandle live = inputDir(request.project(), request.tag());
        FileHandle candidate = games.pixscape.studio.io.AtomicDirectoryPublication.createCandidate(live);
        PreparedInputs prepared = new PreparedInputs(request, candidate);
        try {
            prepared.baseline = SceneAtlasCoverage.snapshot(live);
            copyDirectory(live, candidate);
            FileHandle normals = NormalAtlasPackingService.input(live);
            if (normals.exists()) {
                copyDirectory(normals, NormalAtlasPackingService.input(candidate));
            }
            Set<String> frameNames = new HashSet<>();
            for (String relative : request.animations()) {
                FileHandle directory = request.project().child(relative);
                SceneAtlasCoverage.InputSnapshot sources = animationSnapshot(directory);
                prepared.sources.add(sources);
                for (SceneAtlasCoverage.InputFile frame : sources.files()) {
                    checkInterrupted();
                    if (!frameNames.add(frame.relativePath())) {
                        throw new IllegalStateException("Duplicate animation frame: " + frame.relativePath());
                    }
                    directory.child(frame.relativePath()).copyTo(candidate.child(frame.relativePath()));
                }
            }
            AtlasInputFileSync.ensureInternalWhitePixel(candidate);
            if (!prepared.filesCurrent()) {
                throw new SceneAtlasLoaderService.InputsChangedDuringPackException(request.tag());
            }
            return prepared;
        } catch (RuntimeException | Error failure) {
            prepared.close();
            throw failure;
        }
    }

    /** Animation playback and Save/Preview use direct PNG children, never nested backup frames. */
    private static SceneAtlasCoverage.InputSnapshot animationSnapshot(FileHandle directory) {
        if (!directory.exists() || !directory.isDirectory()) {
            throw new IllegalStateException("Animation directory is missing: " + directory.path());
        }
        var frames = new java.util.ArrayList<SceneAtlasCoverage.InputFile>();
        for (FileHandle frame : directory.list()) {
            if (!frame.isDirectory() && "png".equalsIgnoreCase(frame.extension())) {
                frames.add(new SceneAtlasCoverage.InputFile(frame.name(), SceneAtlasCoverage.FileStamp.of(frame)));
            }
        }
        frames.sort(java.util.Comparator.comparing(SceneAtlasCoverage.InputFile::relativePath));
        return new SceneAtlasCoverage.InputSnapshot(directory, java.util.List.copyOf(frames));
    }

    private static void copyDirectory(FileHandle source, FileHandle target) {
        target.mkdirs();
        for (FileHandle child : source.list()) {
            checkInterrupted();
            if (child.isDirectory()) {
                copyDirectory(child, target.child(child.name()));
            } else {
                child.copyTo(target.child(child.name()));
            }
        }
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Atlas input preparation interrupted");
        }
    }

    static final class PreparedInputs implements AutoCloseable {
        final InputRequest request;
        final FileHandle candidate;
        SceneAtlasCoverage.InputSnapshot baseline;
        final java.util.List<SceneAtlasCoverage.InputSnapshot> sources = new java.util.ArrayList<>();

        PreparedInputs(InputRequest request, FileHandle candidate) {
            this.request = request;
            this.candidate = candidate;
        }

        boolean filesCurrent() {
            if (!baseline.sameFiles(SceneAtlasCoverage.snapshot(baseline.directory()))) {
                return false;
            }
            for (var source : sources) {
                if (!source.sameFiles(animationSnapshot(source.directory()))) {
                    return false;
                }
                // A deferred frame can still be absent from live inputs at Save. Check
                // its bytes too, including replacements preserving length and timestamp.
                for (var frame : source.files()) {
                    try {
                        if (java.nio.file.Files.mismatch(source.directory().child(frame.relativePath()).file().toPath(),
                                candidate.child(frame.relativePath()).file().toPath()) != -1) {
                            return false;
                        }
                    } catch (java.io.IOException failure) {
                        throw new IllegalStateException("Cannot verify animation frame " + frame.relativePath(), failure);
                    }
                }
            }
            return true;
        }

        games.pixscape.studio.io.AtomicDirectoryPublication.Published publish() {
            return games.pixscape.studio.io.AtomicDirectoryPublication.publish(candidate,
                    inputDir(request.project(), request.tag()));
        }

        @Override
        public void close() {
            games.pixscape.studio.io.AtomicDirectoryPublication.discardCandidate(NormalAtlasPackingService.input(candidate));
            games.pixscape.studio.io.AtomicDirectoryPublication.discardCandidate(candidate);
        }
    }

    public boolean containsImportedColorInput(FileHandle project, String tag, java.util.Set<String> previousPaths) {
        FileHandle input = inputDir(project, tag);
        for (String path : previousPaths) if (input.child(new FileHandle(path).name()).exists()) return true;
        return false;
    }

    /**
     * Refreshes an already materialized closed Scene's color inputs, without changing its membership.
     */
    public void refreshImportedColorInputs(FileHandle project, String tag, java.util.Map<String, String> replacements) {
        FileHandle input = inputDir(project, tag);
        for (var entry : replacements.entrySet()) {
            FileHandle oldInput = input.child(new FileHandle(entry.getKey()).name());
            if (!oldInput.exists()) continue;
            if (entry.getValue() == null) {
                if (!oldInput.delete())
                    throw new IllegalStateException("Cannot remove obsolete atlas input: " + oldInput);
            } else {
                FileHandle source = project.child(entry.getValue());
                if (!source.exists())
                    throw new IllegalArgumentException("Imported color resource is missing: " + source);
                FileHandle dest = input.child(source.name());
                inputs(scope(project, tag)).replacingColor(dest.name());
                source.copyTo(dest);
                if (!dest.equals(oldInput) && !oldInput.delete())
                    throw new IllegalStateException("Cannot retire changed atlas input: " + oldInput);
            }
        }
    }

    public AtlasInputSyncResult syncNormals(FileHandle project, String tag, AssetMetaDatabase db, Set<String> required) {
        var state = inputs(scope(project, tag));
        return NormalAtlasPackingService.sync(project, inputDir(project, tag), db, required,
                id -> state.replacing(AtlasPackingService.normalSource(id)));
    }

    public AtlasInputSyncResult syncSceneAtlasInput(ProjectConfig cfg,
                                                    String sceneTag,
                                                    FileHandle projectDir,
                                                    Set<String> requiredProjectRelativePaths) {
        return syncSceneAtlasInput(cfg, sceneTag, projectDir, requiredProjectRelativePaths,
                projectDir != null && projectDir.child(StudioFs.FILE_ASSETS_JSON).exists() ? AssetMetaDatabase.load(projectDir.child(StudioFs.FILE_ASSETS_JSON)) : null);
    }

    public AtlasInputSyncResult syncSceneAtlasInput(ProjectConfig cfg, String sceneTag, FileHandle projectDir,
                                                    Set<String> requiredProjectRelativePaths, AssetMetaDatabase assetDb) {
        return syncSceneAtlasInput(cfg, sceneTag, projectDir, requiredProjectRelativePaths, assetDb, null);
    }

    AtlasInputSyncResult syncSceneAtlasInput(ProjectConfig cfg, String sceneTag, FileHandle projectDir,
                                              Set<String> requiredProjectRelativePaths, AssetMetaDatabase assetDb,
                                              InputRequest pending) {
        if (cfg == null) throw new IllegalArgumentException("cfg is null");
        if (sceneTag == null || sceneTag.isBlank()) throw new IllegalArgumentException("sceneTag is blank");
        if (projectDir == null) throw new IllegalArgumentException("projectDir is null");

        Set<String> required = requiredProjectRelativePaths != null
                ? requiredProjectRelativePaths
                : Set.of();

        String key = scope(projectDir, sceneTag);
        FileHandle live = inputDir(projectDir, sceneTag);
        Set<String> deferred = new HashSet<>();
        boolean retain = pending != null && !pending.animations().isEmpty()
                && pending.equals(capture(projectDir, sceneTag))
                && collectDeferredFrames(pending, required, live, deferred);
        Set<String> materialized = required;
        if (retain && !deferred.isEmpty()) {
            materialized = new HashSet<>(required);
            materialized.removeAll(deferred);
        }
        AtlasInputSyncResult colors = AtlasInputFileSync.sync(projectDir, live, materialized, false, true,
                inputs(key)::replacingColor);
        AtlasInputSyncResult normals = syncNormals(projectDir, sceneTag, assetDb, required);
        // Rechecking membership is not a mutation. Keep the captured revision through
        // publication, including frames already owned by the generation's private inputs.
        boolean superseded = !retain && deferredAnimations.remove(key) != null;
        var result = new AtlasInputSyncResult(colors.changed() || normals.changed() || superseded,
                colors.copiedCount() + normals.copiedCount(), colors.deletedCount() + normals.deletedCount());
        if (result.changed()) {
            inputs(key).revision++;
        }
        Gdx.app.log(TAG,
                "Atlas input synced: scene=" + sceneTag
                        + " changed=" + result.changed()
                        + " copied=" + result.copiedCount()
                        + " deleted=" + result.deletedCount());
        return result;
    }

    // A worker overlays every direct frame. Only leave missing frames to it if all
    // are still reachable. Undo/deletion must instead reconcile the entire live set.
    private static boolean collectDeferredFrames(InputRequest request, Set<String> required,
                                                 FileHandle live, Set<String> deferred) {
        for (String relative : request.animations()) {
            boolean found = false;
            for (FileHandle frame : request.project().child(relative).list()) {
                if (frame.isDirectory() || !"png".equalsIgnoreCase(frame.extension())) {
                    continue;
                }
                String path = relative + "/" + frame.name();
                if (!required.contains(path)) {
                    return false;
                }
                found = true;
                if (!live.child(frame.name()).exists()) {
                    deferred.add(path);
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    public AtlasInputSyncResult syncSceneAtlasInputForSave(ProjectConfig cfg,
                                                           World world,
                                                           AssetMetaDatabase assetDb,
                                                           TileAnimationsMetaDatabase tileAnimationsDb) {
        return syncSceneAtlasInputForSave(cfg, world, assetDb, tileAnimationsDb, null);
    }

    AtlasInputSyncResult syncSceneAtlasInputForSave(ProjectConfig cfg, World world, AssetMetaDatabase assetDb,
                                                    TileAnimationsMetaDatabase tileAnimationsDb, InputRequest pending) {
        if (cfg == null || world == null || assetDb == null) {
            return new AtlasInputSyncResult(false, 0, 0);
        }
        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        Set<String> required = collectRequiredAtlasInputPathsForScene(cfg, world, cfg.getCurrentSceneMeta(), assetDb, tileAnimationsDb);
        return syncSceneAtlasInput(cfg, cfg.canonicalSceneTagCurrent(), projectDir, required, assetDb, pending);
    }

    /** Validate detached references against the live project catalog before allocating any IDs. */
    public void validateClipboard(EntityGraph graph, FileHandle project, String tag, AssetMetaDatabase catalog,
                                  TileAnimationsMetaDatabase animations) {
        var dependencies = new TiledSceneDependencies(tag, TiledSceneDependencies.index(animations), catalog);
        var effects = new HashSet<String>();
        var assets = new IntSet();
        for (var entry : graph.entries()) {
            var data = entry.initializer().toSnapshotData(entry.sourceEntityId());
            if (data.tileAnimationId != null) {
                dependencies.entityAnimation(data.tileAnimationId, Integer.toString(entry.sourceEntityId()));
            }
            if (data.tiledEntity != null && data.tiledEntity.tiles != null) {
                var ids = data.tiledEntity.tiles.tileAssetIds;
                for (int i = 0; i < ids.size; i++) {
                    dependencies.cell(ids.get(i));
                }
            }
            if (data.hasAssetRef && data.assetRefAssetId > 0) {
                assets.add(data.assetRefAssetId);
            }
            if (data.hasAnimation) {
                assets.addAll(data.animationAssetIds);
            }
            String effect = entry.initializer().particleEffectPath();
            if (effect != null && effects.add(effect)) {
                var file = project.child(StudioFs.DIR_ORIG_EFFECTS).child(effect);
                if (!file.exists() || file.isDirectory()) {
                    throw new IllegalArgumentException("Missing particle effect " + effect);
                }
                var particle = new ParticleEffect();
                particle.loadEmitters(file);
                for (var emitter : particle.getEmitters()) {
                    for (String image : emitter.getImagePaths()) {
                        String path = resolveParticleImageProjectRelativePath(project, image);
                        if (path == null || !project.child(path).exists()) {
                            throw new IllegalArgumentException("Missing particle image " + image);
                        }
                    }
                }
            }
        }
        assets.addAll(dependencies.tiles());
        for (var it = assets.iterator(); it.hasNext; ) {
            int id = it.next();
            var asset = catalog.findById(id);
            if (asset == null || asset.sourceRelPath() == null || !project.child(asset.sourceRelPath()).exists()) {
                throw new IllegalArgumentException("Cannot paste missing project asset #" + id + ".");
            }
            if (asset instanceof TileAssetMeta tile) {
                if (!(catalog.findById(tile.tilesetId) instanceof games.pixscape.studio.asset.TilesetAssetMeta)) {
                    throw new IllegalArgumentException("Missing tileset for tile #" + id + ".");
                }
                if (tile.normalSourceRelPath != null && !project.child(tile.normalSourceRelPath).file().isFile()) {
                    throw new IllegalArgumentException("Missing normal for tile #" + id + ".");
                }
            }
        }
    }

    public IntSet collectUsedTiledRenderableAssetIds(World world,
                                                     TileAnimationsMetaDatabase tileAnimationsDb) {
        var dependencies = new TiledSceneDependencies("active", TiledSceneDependencies.index(tileAnimationsDb), null);
        collectTiledReferences(world, dependencies);
        return dependencies.tiles();
    }

    private void collectTiledReferences(World world, TiledSceneDependencies dependencies) {
        if (world == null) return;
        var animations = world.getMapper(TiledAnimationComponent.class);
        IntBag entities = world.getAspectSubscriptionManager().get(Aspect.all(TiledAnimationComponent.class)).getEntities();
        for (int i = 0; i < entities.size(); i++) {
            int entity = entities.get(i);
            dependencies.entityAnimation(animations.get(entity).animationId, Integer.toString(entity));
        }

        ComponentMapper<TiledLayerComponent> mTiled = world.getMapper(TiledLayerComponent.class);
        IntBag tiledLayers = world.getAspectSubscriptionManager().get(Aspect.all(TiledLayerComponent.class)).getEntities();
        int[] tiledData = tiledLayers.getData();
        for (int i = 0; i < tiledLayers.size(); i++) {
            TiledLayerComponent tiled = mTiled.get(tiledData[i]);
            if (tiled == null) continue;
            if (tiled.data == null) {
                for (int j = 0; j < tiled.tileAssetIds.size; j++) {
                    dependencies.cell(tiled.tileAssetIds.get(j));
                }
                continue;
            }
            for (TileChunk chunk : tiled.data.getChunks()) {
                for (int ly = 0; ly < chunk.chunkHeight; ly++) {
                    for (int lx = 0; lx < chunk.chunkWidth; lx++) {
                        dependencies.cell(chunk.get(lx, ly));
                    }
                }
            }
        }
    }

    public Set<String> collectRequiredAtlasInputPathsForScene(ProjectConfig cfg,
                                                              World world,
                                                              SceneMeta scene,
                                                              AssetMetaDatabase assetDb,
                                                              TileAnimationsMetaDatabase tileAnimationsDb) {
        Set<String> required = new HashSet<>();
        ComponentMapper<AssetRefComponent> mAssetRef = world.getMapper(AssetRefComponent.class);
        IntBag assetRefs = world.getAspectSubscriptionManager().get(Aspect.all(AssetRefComponent.class)).getEntities();
        int[] data = assetRefs.getData();
        for (int i = 0; i < assetRefs.size(); i++) {
            AssetRefComponent ref = mAssetRef.getSafe(data[i], null);
            if (ref != null && ref.assetId > 0) addAssetMetaSourcePath(cfg, assetDb, required, ref.assetId);
        }
        ComponentMapper<AnimationComponent> mAnimation = world.getMapper(AnimationComponent.class);
        IntBag animations = world.getAspectSubscriptionManager()
                .get(Aspect.all(AnimationComponent.class)).getEntities();
        int[] animationData = animations.getData();
        for (int i = 0; i < animations.size(); i++) {
            AnimationComponent animation = mAnimation.getSafe(animationData[i], null);
            if (animation == null || animation.animationAssetIds == null) continue;
            for (int j = 0; j < animation.animationAssetIds.size; j++) {
                addAssetMetaSourcePath(cfg, assetDb, required, animation.animationAssetIds.get(j));
            }
        }
        var dependencies = new TiledSceneDependencies(scene != null ? scene.getName() : "active",
                TiledSceneDependencies.index(tileAnimationsDb), null);
        collectTiledReferences(world, dependencies);
        if (scene != null) dependencies.availability(scene.runtimeAvailability);
        IntSet tiledAssetIds = dependencies.tiles();
        IntSet.IntSetIterator it = tiledAssetIds.iterator();
        while (it.hasNext) addAssetMetaSourcePath(cfg, assetDb, required, it.next());
        addRuntimeAvailabilitySourcePaths(cfg, world, scene, assetDb, required);
        addParticleImageSourcePaths(cfg, world, required);
        return required;
    }

    private void addRuntimeAvailabilitySourcePaths(ProjectConfig cfg,
                                                   World world,
                                                   SceneMeta scene,
                                                   AssetMetaDatabase assetDb,
                                                   Set<String> required) {
        SceneRuntimeAvailabilityData availability = scene != null ? scene.runtimeAvailability : null;
        if (availability == null || required == null) return;

        if (availability.spriteAssetIds != null) {
            for (Integer assetId : availability.spriteAssetIds) {
                if (assetId != null) {
                    addAssetMetaSourcePath(cfg, assetDb, required, assetId);
                }
            }
        }

        if (availability.animationAssetIds != null) {
            for (Integer assetId : availability.animationAssetIds) {
                if (assetId != null) {
                    addAssetMetaSourcePath(cfg, assetDb, required, assetId);
                }
            }
        }

        if (availability.particleEffectPaths != null) {
            for (String effectPath : availability.particleEffectPaths) {
                addParticleEffectImageSourcePaths(cfg, effectPath, required);
            }
        }

        if (availability.gameObjectIds != null && !availability.gameObjectIds.isEmpty()) {
            addRuntimeAvailableGameObjectSources(cfg, world, assetDb, availability, required);
        }
    }

    private void addRuntimeAvailableGameObjectSources(ProjectConfig cfg,
                                                      World world,
                                                      AssetMetaDatabase assetDb,
                                                      SceneRuntimeAvailabilityData availability,
                                                      Set<String> required) {
        if (cfg == null || world == null || assetDb == null) return;

        GameObjectAssetService gameObjectAssetService = new GameObjectAssetService(world);
        for (String gameObjectId : availability.gameObjectIds) {
            if (gameObjectId == null || gameObjectId.isBlank()) continue;

            FileHandle gameObjectFile = StudioFs.requireGameObjectFile(cfg, gameObjectId);
            if (!gameObjectFile.exists()) {
                Gdx.app.error(TAG, "Missing runtime availability gameObject: " + gameObjectFile.path());
                continue;
            }

            EntityGraph graph;
            try {
                graph = gameObjectAssetService.loadGameObject(gameObjectFile);
            } catch (RuntimeException ex) {
                Gdx.app.error(TAG, "Failed to collect runtime availability gameObject: " + gameObjectFile.path(), ex);
                continue;
            }

            if (graph == null || graph.isEmpty()) continue;
            for (EntityGraphEntry entry : graph.entries()) {
                if (entry == null || entry.initializer() == null) continue;
                GenericEntitySnapshotData snapshot = entry.initializer().toSnapshotData(entry.sourceEntityId());
                if (snapshot == null) continue;
                if (snapshot.hasAssetRef && snapshot.assetRefAssetId > 0) {
                    addAssetMetaSourcePath(cfg, assetDb, required, snapshot.assetRefAssetId);
                }
                if (snapshot.hasAnimation && snapshot.animationAssetIds != null) {
                    for (int i = 0; i < snapshot.animationAssetIds.size; i++) {
                        addAssetMetaSourcePath(cfg, assetDb, required, snapshot.animationAssetIds.get(i));
                    }
                }
            }
        }
    }

    private void addAssetMetaSourcePath(ProjectConfig cfg,
                                        AssetMetaDatabase assetDb,
                                        Set<String> required,
                                        int assetId) {
        if (cfg == null || assetDb == null || required == null || assetId <= 0) return;

        AssetMeta meta = assetDb.findById(assetId);
        if (meta == null || meta.sourceRelPath() == null || meta.sourceRelPath().isBlank()) return;

        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle source = projectDir.child(meta.sourceRelPath());

        if (!source.exists()) return;

        if (source.isDirectory()) {
            for (FileHandle child : source.list()) {
                if (child == null || child.isDirectory()) continue;
                if (!"png".equalsIgnoreCase(child.extension())) continue;

                required.add(meta.sourceRelPath() + "/" + child.name());
            }
        } else {
            required.add(meta.sourceRelPath());
        }
    }

    private void addParticleImageSourcePaths(ProjectConfig cfg, World world, Set<String> required) {
        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle effectsRoot = projectDir.child(StudioFs.DIR_ORIG_EFFECTS);
        ComponentMapper<ParticleEmitterComponent> mParticle = world.getMapper(ParticleEmitterComponent.class);
        IntBag particles = world.getAspectSubscriptionManager().get(Aspect.all(ParticleEmitterComponent.class)).getEntities();
        int[] data = particles.getData();
        for (int i = 0; i < particles.size(); i++) {
            ParticleEmitterComponent particle = mParticle.getSafe(data[i], null);
            if (particle == null || particle.effectPath == null || particle.effectPath.isBlank()) continue;
            addParticleEffectImageSourcePaths(projectDir, effectsRoot.child(particle.effectPath), required);
        }
    }

    private void addParticleEffectImageSourcePaths(ProjectConfig cfg, String effectPath, Set<String> required) {
        if (cfg == null || effectPath == null || effectPath.isBlank()) return;
        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle effectFile = projectDir.child(StudioFs.DIR_ORIG_EFFECTS).child(effectPath);
        addParticleEffectImageSourcePaths(projectDir, effectFile, required);
    }

    private void addParticleEffectImageSourcePaths(FileHandle projectDir, FileHandle effectFile, Set<String> required) {
        if (projectDir == null || effectFile == null || required == null || !effectFile.exists()) return;

        ParticleEffect effect = new ParticleEffect();
        try {
            effect.loadEmitters(effectFile);
            for (ParticleEmitter emitter : effect.getEmitters()) {
                if (emitter == null || emitter.getImagePaths() == null) continue;
                for (String rawPath : emitter.getImagePaths()) {
                    String rel = resolveParticleImageProjectRelativePath(projectDir, rawPath);
                    if (rel != null && !rel.isBlank()) required.add(rel);
                }
            }
        } catch (Exception ex) {
            Gdx.app.error(TAG, "Failed to collect particle images for atlas input: " + effectFile.path(), ex);
        }
    }

    private String resolveParticleImageProjectRelativePath(FileHandle projectDir, String rawPath) {
        if (projectDir == null || rawPath == null || rawPath.isBlank()) return null;
        String normalized = rawPath.replace("\\", "/");
        if (normalized.startsWith(StudioFs.DIR_ORIG_IMAGES + "/")) return normalized;
        FileHandle direct = projectDir.child(normalized);
        if (direct.exists() && !direct.isDirectory()) return normalized;
        String fileName = fileNameFromPath(normalized);
        FileHandle inOrigImages = projectDir.child(StudioFs.DIR_ORIG_IMAGES).child(fileName);
        if (inOrigImages.exists() && !inOrigImages.isDirectory())
            return StudioFs.DIR_ORIG_IMAGES + "/" + inOrigImages.name();
        return null;
    }

    private static String fileNameFromPath(String path) {
        if (path == null || path.isEmpty()) return "";
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return (slash >= 0 && slash + 1 < path.length()) ? path.substring(slash + 1) : path;
    }

    public boolean ensureImageInInput(ProjectConfig cfg,
                                      String sceneTag,
                                      String projectRelativePath) {
        if (cfg == null) return false;
        if (sceneTag == null || sceneTag.isBlank()) return false;
        if (projectRelativePath == null || projectRelativePath.isBlank()) return false;

        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle source = projectDir.child(projectRelativePath);

        if (!source.exists() || source.isDirectory()) {
            Gdx.app.error(TAG, "Missing image for atlas input: " + source.path());
            return false;
        }

        FileHandle inputDir = inputDir(projectDir, sceneTag);
        inputDir.mkdirs();
        AtlasInputFileSync.ensureInternalWhitePixel(inputDir);

        FileHandle dest = inputDir.child(source.name());
        if (!AtlasInputFileSync.copyIfDifferent(source, dest)) {
            return false;
        }
        inputs(scope(projectDir, sceneTag)).replacingColor(dest.name());
        return true;
    }

    public boolean ensureAnimationDirInInput(ProjectConfig cfg,
                                             String sceneTag,
                                             String animationProjectRelativeDir) {
        if (cfg == null) return false;
        if (sceneTag == null || sceneTag.isBlank()) return false;
        if (animationProjectRelativeDir == null || animationProjectRelativeDir.isBlank()) return false;

        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle animDir = projectDir.child(animationProjectRelativeDir);

        if (!animDir.exists() || !animDir.isDirectory()) {
            Gdx.app.error(TAG, "Missing animation dir for atlas input: " + animDir.path());
            return false;
        }

        FileHandle inputDir = inputDir(projectDir, sceneTag);
        inputDir.mkdirs();
        AtlasInputFileSync.ensureInternalWhitePixel(inputDir);

        int copied = 0;

        for (FileHandle child : animDir.list()) {
            if (child == null || child.isDirectory()) continue;
            if (!"png".equalsIgnoreCase(child.extension())) continue;

            FileHandle dest = inputDir.child(child.name());
            if (AtlasInputFileSync.copyIfDifferent(child, dest)) {
                inputs(scope(projectDir, sceneTag)).replacingColor(dest.name());
                copied++;
            }
        }

        Gdx.app.log(TAG,
                "Animation atlas input synced: scene=" + sceneTag + " copied=" + copied);
        return copied > 0;
    }

    public boolean ensureAssetInInput(ProjectConfig cfg,
                                      String sceneTag,
                                      String assetProjectRelativePath) {
        return ensureImageInInput(cfg, sceneTag, assetProjectRelativePath);
    }

    private static FileHandle inputDir(FileHandle projectDir, String sceneTag) {
        return projectDir
                .child(StudioFs.DIR_ATLASES)
                .child(StudioFs.DIR_INPUT)
                .child(sceneTag);
    }

}
