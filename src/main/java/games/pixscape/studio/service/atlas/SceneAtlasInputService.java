package games.pixscape.studio.service.atlas;

import com.artemis.Aspect;
import com.artemis.ComponentMapper;
import com.artemis.World;
import com.artemis.utils.IntBag;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.ParticleEffect;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import com.badlogic.gdx.utils.GdxRuntimeException;
import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.ParticleEmitterComponent;
import games.pixscape.runtime.component.TiledAnimationComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.runtime.gameobject.GameObjectAssetId;
import games.pixscape.runtime.gameobject.GameObjectAssetLoader;
import games.pixscape.runtime.particle.MissingParticleAtlasRegionException;
import games.pixscape.runtime.particle.ParticleEffectPath;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.TileAnimationsMetaDatabase;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.io.TiledLayerTileIds;
import games.pixscape.studio.service.asset.StudioAssetVisualResolver;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Source;
import games.pixscape.studio.service.entitygraph.EntityGraph;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;

public final class SceneAtlasInputService {

    private static final String TAG = "SceneAtlasInputService";

    private final Map<String, SceneInputs> inputs = new java.util.HashMap<>();

    private static final class SceneInputs {
        long revision;
        Set<Source> required;
        final Set<Path> changed = new HashSet<>();
        WorldAtlasPacker.Result accepted;
        // A CPU publication alone does not establish which pixels are currently installed.
        java.lang.ref.WeakReference<TextureAtlas> installed;
    }

    private SceneInputs inputs(FileHandle project, String tag) {
        return inputs.computeIfAbsent(scope(project, tag), ignored -> new SceneInputs());
    }

    void clearProject() {
        inputs.clear();
    }

    private static String scope(FileHandle project, String tag) {
        return project.file().toPath().toAbsolutePath().normalize() + "::" + tag;
    }

    record InputRequest(FileHandle project, String tag, Set<Source> sources, long revision,
                        WorldAtlasPacker.Result accepted, Set<Path> changed) {
    }

    InputRequest capture(FileHandle project, String tag) {
        var state = inputs(project, tag);
        return new InputRequest(project, tag, state.required == null ? Set.of() : Set.copyOf(state.required),
                state.revision, state.accepted, Set.copyOf(state.changed));
    }

    boolean isCurrent(InputRequest request) {
        var state = inputs.get(scope(request.project(), request.tag()));
        return state != null && request.revision() == state.revision && request.accepted() == state.accepted;
    }

    public void resumeInstalled(FileHandle project, String tag, TextureAtlas atlas) {
        var state = inputs(project, tag);
        if (state.accepted != null || atlas == null || AtlasStudioService.isRepackRequired(project, tag)) {
            return;
        }
        var descriptor = project.child(StudioFs.DIR_ATLASES).child(tag + ".atlas");
        try {
            state.accepted = AtlasPackingService.worldProducer(tag).resume(
                    descriptor.file().toPath().toAbsolutePath().normalize(), atlas);
            state.installed = new java.lang.ref.WeakReference<>(atlas);
        } catch (IllegalArgumentException incompatible) {
            Gdx.app.log(TAG, "Cannot resume WORLD " + tag + ": " + incompatible.getMessage());
        }
    }

    /** Last accepted layout, even while changed sources await replacement. No export freshness checks. */
    public WorldAtlasPacker.Plan installedPlan(FileHandle project, String tag) {
        return installedPlan(inputs.get(scope(project, tag)));
    }

    private static WorldAtlasPacker.Plan installedPlan(SceneInputs state) {
        if (state == null || state.accepted == null) return null;
        var plan = state.accepted.plan();
        return plan.descriptor() == null ? null : plan;
    }

    public WorldAtlasPacker.Plan publishedPlan(FileHandle project, String tag) {
        var state = inputs.get(scope(project, tag));
        if (state == null || state.accepted == null || !state.changed.isEmpty()
                || AtlasStudioService.isRepackRequired(project, tag)) {
            return null;
        }
        return installedPlan(state);
    }

    boolean installed(InputRequest request, TextureAtlas atlas) {
        var state = inputs.get(scope(request.project(), request.tag()));
        return atlas != null && state != null && state.accepted == request.accepted()
                && state.installed != null && state.installed.get() == atlas;
    }

    void accept(FileHandle project, String tag, WorldAtlasPacker.Result result) {
        accept(project, tag, result, null);
    }

    void accept(FileHandle project, String tag, WorldAtlasPacker.Result result, TextureAtlas atlas) {
        var state = inputs(project, tag);
        state.accepted = result.withFilesAt(project.child(StudioFs.DIR_ATLASES).file().toPath().toAbsolutePath().normalize());
        state.installed = atlas == null ? null : new java.lang.ref.WeakReference<>(atlas);
        state.changed.clear();
    }

    void forgetReplacedPages(FileHandle project, String tag) {
        var state = inputs.get(scope(project, tag));
        if (state != null && state.accepted != null) {
            state.installed = null;
            state.accepted = state.accepted.withFilesAt(null);
        }
    }

    /** Mark before changing originals. Only a successful publication retires the changed paths. */
    public void invalidate(FileHandle project, String tag, Set<Path> paths) {
        AtlasStudioService.requireRepack(project, tag);
        var state = inputs.get(scope(project, tag));
        if (state != null) {
            state.changed.addAll(paths);
            state.required = null;
            state.revision++;
        }
    }

    public void invalidateSources(ProjectConfig cfg, FileHandle project, Set<String> previousPaths) {
        invalidateSources(cfg, project, previousPaths, Set.of(), Set.of());
    }

    public void invalidateSources(ProjectConfig cfg, FileHandle project, Set<String> previousPaths,
                                  Set<String> openOwners, Set<Integer> assetIds) {
        if (previousPaths.isEmpty() && assetIds.isEmpty()) {
            return;
        }
        var paths = new HashSet<Path>();
        var keys = new HashSet<WorldAtlasPacker.Key>();
        for (String relative : previousPaths) {
            Path path = Path.of(relative);
            paths.add(path);
            keys.add(WorldAtlasPacker.colorKey(path.getFileName().toString()));
        }
        java.util.function.Predicate<WorldAtlasPacker.Key> affected = key -> keys.contains(key)
                || (!assetIds.isEmpty() && assetIds.contains(WorldAtlasPacker.assetId(key.name())));
        for (String name : cfg.getSceneNames()) {
            String tag = cfg.canonicalSceneTag(name);
            var state = inputs.get(scope(project, tag));
            if (openOwners.contains(tag) || (state != null && state.required != null
                    && state.required.stream().anyMatch(source -> paths.contains(source.path()) || affected.test(source.key())))) {
                invalidate(project, tag, paths);
            } else if (state != null && state.accepted != null) {
                if (state.accepted.plan().regions().keySet().stream().anyMatch(affected)) {
                    invalidate(project, tag, paths);
                }
            } else {
                var atlas = project.child(StudioFs.DIR_ATLASES).child(tag + ".atlas");
                if (atlas.exists()) {
                    for (var region : new TextureAtlas.TextureAtlasData(atlas, atlas.parent(), false).getRegions()) {
                        if (affected.test(new WorldAtlasPacker.Key(region.name, region.index))) {
                            invalidate(project, tag, paths);
                            break;
                        }
                    }
                }
            }
        }
    }

    public boolean hasProjection(FileHandle project, String tag) {
        return inputs(project, tag).required != null;
    }

    /** Cold check for a validated addition. A missing promised image is always an error. */
    public boolean particleImagesReady(FileHandle project, String tag, AtlasStudioService atlas,
                                       WorldAtlasPacker.Plan applying, Set<String> images, boolean beforeProjection) {
        var state = inputs.get(scope(project, tag));
        var plan = applying;
        if (plan == null && state != null && state.installed != null
                && atlas.getAtlas(tag) != null && state.installed.get() == atlas.getAtlas(tag)) {
            plan = installedPlan(state);
        }
        boolean ready = true;
        for (String image : images) {
            // Emitters reference exact basenames, including a possible numeric suffix.
            var key = new WorldAtlasPacker.Key(StudioFs.baseName(StudioFs.fileNameFromPath(image)), -1);
            if (atlas.particleImage(tag, key.name()) != null) {
                continue;
            }
            boolean promised = plan != null && plan.regions().containsKey(key);
            boolean later = applying == null && atlas.isPublicationPending(tag)
                    && state != null && state.required != null
                    && state.required.contains(new Source(key, Path.of(image), null));
            if (promised || (!beforeProjection && !later)) {
                throw new MissingParticleAtlasRegionException(key.name());
            }
            ready = false;
        }
        return ready;
    }

    /** Register a drop before Artemis has flushed its subscriptions. */
    public boolean include(FileHandle project, String tag, Set<String> paths, AssetMetaDatabase catalog) {
        return include(project, tag, WorldAtlasPacker.sources(paths, catalog));
    }

    public boolean include(FileHandle project, String tag, java.util.List<Source> extra) {
        var state = inputs(project, tag);
        if (state.required.containsAll(extra)) {
            return false;
        }
        AtlasStudioService.requireRepack(project, tag);
        state.required.addAll(extra);
        state.revision++;
        return true;
    }

    /** Replace membership at a complete graph boundary (Save, restoration or import). */
    public boolean select(FileHandle project, String tag, Set<String> required, AssetMetaDatabase catalog) {
        return select(project, tag, new HashSet<>(WorldAtlasPacker.sources(required, catalog)));
    }

    private boolean select(FileHandle project, String tag, Set<Source> sources) {
        var state = inputs(project, tag);
        if (sources.equals(state.required)) {
            return false;
        }
        if (state.accepted == null || !state.accepted.plan().covers(sources)) {
            AtlasStudioService.requireRepack(project, tag);
        }
        state.required = sources;
        state.revision++;
        return true;
    }

    /** Normal-only edits still belong to the tile, even when its color did not change. */
    public boolean usesTiles(ProjectConfig cfg, World world, SceneMeta scene, AssetMetaDatabase assets,
                             TileAnimationsMetaDatabase animations, Set<Integer> ids, Set<String> paths) {
        var tiles = new IntSet();
        var other = collect(cfg, world, scene, assets, animations, tiles);
        return ids.stream().anyMatch(tiles::contains) || !java.util.Collections.disjoint(other, paths);
    }

    public boolean selectScene(ProjectConfig cfg, World world, SceneMeta scene, AssetMetaDatabase assets,
                               TileAnimationsMetaDatabase animations) {
        var tiles = new IntSet();
        var paths = collect(cfg, world, scene, assets, animations, tiles);
        return select(StudioFs.requireStudioProjectDir(cfg), cfg.canonicalSceneTagFor(scene),
                new HashSet<>(WorldAtlasPacker.sources(paths, assets, tiles)));
    }

    /** Validate detached references against the live project catalog before allocating any IDs. */
    public Map<String, Set<String>> validateClipboard(EntityGraph graph, FileHandle project, String tag,
                                                       AssetMetaDatabase catalog, TileAnimationsMetaDatabase animations) {
        var dependencies = new TiledSceneDependencies(tag, TiledSceneDependencies.index(animations), catalog);
        var effects = new java.util.HashMap<String, Set<String>>();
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
            if (effect != null) {
                String path = ParticleEffectPath.normalize(effect);
                if (!effects.containsKey(path)) {
                    var images = new HashSet<String>();
                    collectParticleImages(project, path, images::add, true);
                    effects.put(path, images);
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
        return effects;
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
        IntConsumer cell = dependencies::cell;
        for (int i = 0; i < tiledLayers.size(); i++) {
            TiledLayerComponent tiled = mTiled.get(tiledLayers.get(i));
            if (tiled != null) {
                TiledLayerTileIds.forEach(tiled, cell);
            }
        }
    }

    public Set<String> collectRequiredAtlasInputPathsForScene(ProjectConfig cfg,
                                                              World world,
                                                              SceneMeta scene,
                                                              AssetMetaDatabase assetDb,
                                                              TileAnimationsMetaDatabase tileAnimationsDb) {
        return collect(cfg, world, scene, assetDb, tileAnimationsDb, null);
    }

    private Set<String> collect(ProjectConfig cfg, World world, SceneMeta scene, AssetMetaDatabase assetDb,
                                TileAnimationsMetaDatabase tileAnimationsDb, IntSet separateTiles) {
        FileHandle project = StudioFs.requireStudioProjectDir(cfg);
        Set<String> required = new HashSet<>();
        var ids = new IntSet();
        ComponentMapper<AssetRefComponent> mAssetRef = world.getMapper(AssetRefComponent.class);
        IntBag assetRefs = world.getAspectSubscriptionManager().get(Aspect.all(AssetRefComponent.class)).getEntities();
        int[] data = assetRefs.getData();
        for (int i = 0; i < assetRefs.size(); i++) {
            AssetRefComponent ref = mAssetRef.getSafe(data[i], null);
            if (ref != null && ref.assetId > 0) {
                ids.add(ref.assetId);
            }
        }
        ComponentMapper<AnimationComponent> mAnimation = world.getMapper(AnimationComponent.class);
        IntBag animations = world.getAspectSubscriptionManager()
                .get(Aspect.all(AnimationComponent.class)).getEntities();
        int[] animationData = animations.getData();
        for (int i = 0; i < animations.size(); i++) {
            AnimationComponent animation = mAnimation.getSafe(animationData[i], null);
            if (animation != null && animation.animationAssetIds != null) {
                ids.addAll(animation.animationAssetIds);
            }
        }
        var dependencies = new TiledSceneDependencies(scene != null ? scene.getName() : "active",
                TiledSceneDependencies.index(tileAnimationsDb), null);
        collectTiledReferences(world, dependencies);
        if (scene != null) {
            dependencies.availability(scene.runtimeAvailability);
            var loader = new GameObjectAssetLoader();
            collectAvailableAssets(scene, assetDb, name -> loader.load(StudioFs.requireGameObjectFile(cfg, name)),
                    ids::add, ids::add);
        }
        ids.addAll(dependencies.tiles());
        for (var it = ids.iterator(); it.hasNext; ) {
            int id = it.next();
            var meta = assetDb.findById(id);
            if (separateTiles != null && meta instanceof TileAssetMeta) {
                separateTiles.add(id);
            } else {
                addSource(project, meta, required, id);
            }
        }
        ComponentMapper<ParticleEmitterComponent> emitters = world.getMapper(ParticleEmitterComponent.class);
        IntBag particles = world.getAspectSubscriptionManager().get(Aspect.all(ParticleEmitterComponent.class)).getEntities();
        for (int i = 0; i < particles.size(); i++) {
            var particle = emitters.getSafe(particles.get(i), null);
            if (particle != null) {
                dependencies.effect(particle.effectPath);
            }
        }
        dependencies.collectParticleImages(project, required::add);
        return required;
    }

    /** Placed instances carry their own components. Only available definitions add model dependencies. */
    public static void collectAvailableAssets(SceneMeta scene, AssetMetaDatabase catalog,
                                              Function<String, GameObjectAsset> resolve,
                                              IntConsumer visual, IntConsumer animation) {
        var data = scene.runtimeAvailability;
        if (data == null) {
            return;
        }
        String source = "Scene '" + scene.getName() + "' Runtime Availability";
        if (data.spriteAssetIds != null) {
            for (Integer id : data.spriteAssetIds) {
                if (id != null && id > 0) {
                    visual.accept(requireAvailableAsset(catalog, id, source, false));
                }
            }
        }
        if (data.animationAssetIds != null) {
            for (Integer id : data.animationAssetIds) {
                if (id != null && id > 0) {
                    animation.accept(requireAvailableAsset(catalog, id, source, true));
                }
            }
        }
        if (data.gameObjectIds == null) {
            return;
        }
        for (String id : data.gameObjectIds) {
            String origin = "Scene '" + scene.getName() + "' Game Object " + id;
            GameObjectAsset model;
            try {
                model = resolve.apply(GameObjectAssetId.normalize(id));
            } catch (RuntimeException failure) {
                throw new GdxRuntimeException(origin + ": " + failure.getMessage(), failure);
            }
            collectModelAssets(model, asset -> visual.accept(requireAvailableAsset(catalog, asset, origin, false)),
                    asset -> animation.accept(requireAvailableAsset(catalog, asset, origin, true)));
        }
    }

    public static void collectModelAssets(GameObjectAsset model, IntConsumer visual, IntConsumer animation) {
        for (var entity : model.entities) {
            if (entity.assetRef != null) {
                visual.accept(entity.assetRef.assetId);
            }
            if (entity.animation != null && entity.animation.animationAssetIds != null) {
                var ids = entity.animation.animationAssetIds;
                for (int i = 0; i < ids.size; i++) {
                    animation.accept(ids.get(i));
                }
            }
        }
    }

    private static int requireAvailableAsset(AssetMetaDatabase catalog, int id, String origin, boolean animation) {
        var asset = catalog.findById(id);
        if (asset == null || (animation && !(asset instanceof AnimationAssetMeta))) {
            throw new GdxRuntimeException(origin + " references missing or invalid "
                    + (animation ? "animation " : "asset ") + id);
        }
        return id;
    }

    public static void addSource(FileHandle project, AssetMeta meta, Set<String> required, int id) {
        if (meta == null || meta.sourceRelPath() == null || meta.sourceRelPath().isBlank()) {
            throw new IllegalArgumentException("Invalid WORLD source for asset " + id);
        }
        String path = meta.sourceRelPath();
        WorldAtlasPacker.requireRelative(Path.of(path));
        if (meta instanceof AnimationAssetMeta animation) {
            var directory = project.child(path).file().toPath();
            games.pixscape.studio.io.AtomicDirectoryPublication.rejectSymlinks(directory);
            try {
                String[] frames = StudioAssetVisualResolver.scanFrames(directory, path);
                if (frames.length != animation.frameCount || frames.length == 0) {
                    throw new IllegalArgumentException("Expected " + animation.frameCount + " frames for animation ID "
                            + id + " in " + path + ", found " + frames.length);
                }
                java.util.Collections.addAll(required, frames);
            } catch (java.io.IOException | java.io.UncheckedIOException failure) {
                throw new IllegalArgumentException("Cannot list animation asset " + id + " in " + path, failure);
            }
        } else {
            required.add(path);
        }
    }

    static void collectParticleImages(FileHandle project, String effect, Consumer<String> add, boolean requireImages) {
        WorldAtlasPacker.requireRelative(Path.of(effect));
        var file = project.child(StudioFs.DIR_ORIG_EFFECTS).child(effect);
        games.pixscape.studio.io.AtomicDirectoryPublication.rejectSymlinks(file.file().toPath());
        if (!file.exists() || file.isDirectory()) {
            throw new IllegalArgumentException("Missing particle effect " + effect);
        }
        var particle = new ParticleEffect();
        particle.loadEmitters(file);
        for (var emitter : particle.getEmitters()) {
            for (String image : emitter.getImagePaths()) {
                if (!requireImages) {
                    // Preview needs the delivered region name, even if the original PNG is offline.
                    add.accept(StudioFs.DIR_ORIG_IMAGES + "/" + fileNameFromPath(image));
                    continue;
                }
                String path = resolveParticleImageProjectRelativePath(project, image);
                if (path == null || !project.child(path).exists()) {
                    throw new IllegalArgumentException("Missing particle image " + image);
                }
                add.accept(path);
            }
        }
    }

    private static String resolveParticleImageProjectRelativePath(FileHandle projectDir, String rawPath) {
        if (projectDir == null || rawPath == null || rawPath.isBlank()) return null;
        String normalized = rawPath.replace("\\", "/");
        if (normalized.startsWith(StudioFs.DIR_ORIG_IMAGES + "/")) {
            WorldAtlasPacker.requireRelative(Path.of(normalized));
            return normalized;
        }
        if (normalized.startsWith("orig/")) {
            WorldAtlasPacker.requireRelative(Path.of(normalized));
            if (projectDir.child(normalized).exists()) {
                return normalized;
            }
        }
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

}
