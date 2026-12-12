package games.pixscape.studio.service.atlas;

import com.artemis.Aspect;
import com.artemis.ComponentMapper;
import com.artemis.World;
import com.artemis.utils.IntBag;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.ParticleEffect;
import com.badlogic.gdx.graphics.g2d.ParticleEmitter;
import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.ParticleEmitterComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.tiled.TileChunk;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.TileAnimationProjectDefData;
import games.pixscape.studio.asset.TileAnimationsMetaDatabase;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.configuration.SceneRuntimeAvailabilityData;
import games.pixscape.studio.history.initializer.GenericEntitySnapshotData;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphEntry;
import games.pixscape.studio.service.gameobject.GameObjectAssetService;

import java.util.HashSet;
import java.util.Set;

public final class SceneAtlasInputService {

    private static final String TAG = "SceneAtlasInputService";

    // Caller-thread requests, not a second membership registry. An authoritative Save/Preview sync
    // supersedes them, including requests whose entities have since been undone or deleted.
    private final java.util.Map<String, Set<String>> deferredAnimations = new java.util.HashMap<>();
    private final java.util.Map<String, Long> inputRevisions = new java.util.HashMap<>();

    void clearProject() {
        deferredAnimations.clear();
        inputRevisions.clear();
    }

    private static String scope(FileHandle project, String tag) {
        return project.file().toPath().toAbsolutePath().normalize() + "::" + tag;
    }

    public boolean deferAnimationInput(FileHandle project, String tag, String relativeDirectory) {
        if (tag == null || tag.isBlank() || relativeDirectory == null || relativeDirectory.isBlank()) {
            return false;
        }
        return deferredAnimations.computeIfAbsent(scope(project, tag), ignored -> new HashSet<>())
                .add(relativeDirectory);
    }

    record InputRequest(FileHandle project, String tag, Set<String> animations, long revision) {
    }

    InputRequest capture(FileHandle project, String tag) {
        String key = scope(project, tag);
        return new InputRequest(project, tag, Set.copyOf(deferredAnimations.getOrDefault(key, Set.of())),
                inputRevisions.getOrDefault(key, 0L));
    }

    boolean isCurrent(InputRequest request) {
        return request.revision() == inputRevisions.getOrDefault(scope(request.project(), request.tag()), 0L);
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
            for (String relative : request.animations()) {
                FileHandle directory = request.project().child(relative);
                SceneAtlasCoverage.InputSnapshot sources = animationSnapshot(directory);
                prepared.sources.add(sources);
                for (SceneAtlasCoverage.InputFile frame : sources.files()) {
                    checkInterrupted();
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
                source.copyTo(dest);
                if (!dest.equals(oldInput) && !oldInput.delete())
                    throw new IllegalStateException("Cannot retire changed atlas input: " + oldInput);
            }
        }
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
        if (cfg == null) throw new IllegalArgumentException("cfg is null");
        if (sceneTag == null || sceneTag.isBlank()) throw new IllegalArgumentException("sceneTag is blank");
        if (projectDir == null) throw new IllegalArgumentException("projectDir is null");

        Set<String> required = requiredProjectRelativePaths != null
                ? requiredProjectRelativePaths
                : Set.of();

        AtlasInputSyncResult result = AtlasInputFileSync.sync(
                projectDir, inputDir(projectDir, sceneTag), required, false, true);
        AtlasInputSyncResult normals = NormalAtlasPackingService.sync(projectDir, inputDir(projectDir, sceneTag), assetDb, required);
        result = new AtlasInputSyncResult(result.changed() || normals.changed(), result.copiedCount() + normals.copiedCount(), result.deletedCount() + normals.deletedCount());
        String key = scope(projectDir, sceneTag);
        inputRevisions.merge(key, 1L, Long::sum);
        Set<String> superseded = deferredAnimations.remove(key);
        if (superseded != null && !superseded.isEmpty()) {
            result = new AtlasInputSyncResult(true, result.copiedCount(), result.deletedCount());
        }
        Gdx.app.log(TAG,
                "Atlas input synced: scene=" + sceneTag
                        + " changed=" + result.changed()
                        + " copied=" + result.copiedCount()
                        + " deleted=" + result.deletedCount());
        return result;
    }

    public AtlasInputSyncResult syncSceneAtlasInputForSave(ProjectConfig cfg,
                                                           World world,
                                                           AssetMetaDatabase assetDb,
                                                           TileAnimationsMetaDatabase tileAnimationsDb) {
        if (cfg == null || world == null || assetDb == null) {
            return new AtlasInputSyncResult(false, 0, 0);
        }
        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        Set<String> required = collectRequiredAtlasInputPathsForScene(cfg, world, cfg.getCurrentSceneMeta(), assetDb, tileAnimationsDb);
        return syncSceneAtlasInput(cfg, cfg.canonicalSceneTagCurrent(), projectDir, required, assetDb);
    }

    public IntSet collectUsedTiledRenderableAssetIds(World world,
                                                     TileAnimationsMetaDatabase tileAnimationsDb) {
        IntSet used = new IntSet();
        if (world == null) return used;
        ComponentMapper<TiledLayerComponent> mTiled = world.getMapper(TiledLayerComponent.class);
        IntBag tiledLayers = world.getAspectSubscriptionManager().get(Aspect.all(TiledLayerComponent.class)).getEntities();
        int[] tiledData = tiledLayers.getData();
        for (int i = 0; i < tiledLayers.size(); i++) {
            TiledLayerComponent tiled = mTiled.get(tiledData[i]);
            if (tiled == null || tiled.data == null) continue;
            for (TileChunk chunk : tiled.data.getChunks()) {
                for (int ly = 0; ly < chunk.chunkHeight; ly++)
                    for (int lx = 0; lx < chunk.chunkWidth; lx++) {
                        int logicalId = chunk.get(lx, ly);
                        if (logicalId <= 0) continue;
                        TileAnimationProjectDefData animDef = findTileAnimationProjectDef(tileAnimationsDb, logicalId);
                        if (animDef != null && animDef.frameAssetIds != null) {
                            if (animDef.baseTileAssetId > 0) used.add(animDef.baseTileAssetId);
                            for (int frameAssetId : animDef.frameAssetIds) if (frameAssetId > 0) used.add(frameAssetId);
                        } else {
                            used.add(logicalId);
                        }
                    }
            }
        }
        return used;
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
        IntSet tiledAssetIds = collectUsedTiledRenderableAssetIds(world, tileAnimationsDb);
        IntSet.IntSetIterator it = tiledAssetIds.iterator();
        while (it.hasNext) addAssetMetaSourcePath(cfg, assetDb, required, it.next());
        addRuntimeAvailabilitySourcePaths(cfg, world, scene, assetDb, tileAnimationsDb, required);
        addParticleImageSourcePaths(cfg, world, required);
        return required;
    }

    private void addRuntimeAvailabilitySourcePaths(ProjectConfig cfg,
                                                   World world,
                                                   SceneMeta scene,
                                                   AssetMetaDatabase assetDb,
                                                   TileAnimationsMetaDatabase tileAnimationsDb,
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

        if (availability.tiledTileAssetIds != null) {
            for (Integer assetId : availability.tiledTileAssetIds) {
                if (assetId != null) {
                    addAssetMetaSourcePath(cfg, assetDb, required, assetId);
                }
            }
        }

        if (availability.tiledAnimationIds != null) {
            for (Integer tileAnimationId : availability.tiledAnimationIds) {
                if (tileAnimationId == null || tileAnimationId <= 0) continue;
                TileAnimationProjectDefData def = findTileAnimationProjectDef(tileAnimationsDb, tileAnimationId);
                if (def == null || def.frameAssetIds == null) continue;
                if (def.baseTileAssetId > 0) addAssetMetaSourcePath(cfg, assetDb, required, def.baseTileAssetId);
                for (int frameAssetId : def.frameAssetIds) {
                    addAssetMetaSourcePath(cfg, assetDb, required, frameAssetId);
                }
            }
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

    private static TileAnimationProjectDefData findTileAnimationProjectDef(TileAnimationsMetaDatabase db, int tileAnimationId) {
        if (db == null || db.animations == null) return null;
        for (TileAnimationProjectDefData def : db.animations) if (def != null && def.id == tileAnimationId) return def;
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
        return AtlasInputFileSync.copyIfDifferent(source, dest);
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
