package games.pixscape.studio.configuration;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.*;
import games.pixscape.runtime.animation.AnimationClipDefData;
import games.pixscape.runtime.animation.AnimationDef;
import games.pixscape.runtime.animation.AnimationDefData;
import games.pixscape.runtime.configuration.RuntimeConfig;
import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.runtime.gameobject.GameObjectAssetLoader;
import games.pixscape.runtime.helper.RuntimeFs;
import games.pixscape.runtime.loading.ContentLayerValidator;
import games.pixscape.runtime.loading.SceneMetaRuntime;
import games.pixscape.runtime.tiled.TiledProjection;
import games.pixscape.studio.asset.*;
import games.pixscape.studio.helper.RuntimeShaderResources;
import games.pixscape.studio.io.*;
import games.pixscape.studio.service.ProjectFileCleanupService;
import games.pixscape.studio.service.asset.StudioAnimationAssets;
import games.pixscape.studio.service.runtimeavailability.SceneHudRuntimeExport;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class RuntimeExport {
    public static final String RUNTIME_PROJECT_KIND = "pixscape-runtime-project";

    public static final String RUNTIME_DIR_NAME = "pixscape-project";
    public static final String PROJECT_JSON = "project.json";
    private static final String ANIMATIONS_JSON = "animations.json";
    private static final String TILESET_PROFILES_JSON = "tileset-profiles.json";
    private static final String TILESET_PROFILES_FORMAT = "pixscape.tileset-profiles";

    // Components to exclude from the runtime (noms "courts" Artemis)
    private static final ObjectSet<String> RUNTIME_EXCLUDED_COMPONENTS = new ObjectSet<>();

    static {
        RUNTIME_EXCLUDED_COMPONENTS.add("EntityMetaComponent");
        RUNTIME_EXCLUDED_COMPONENTS.add("LayerMetaComponent");
        RUNTIME_EXCLUDED_COMPONENTS.add("CameraMetaComponent");
        RUNTIME_EXCLUDED_COMPONENTS.add("PhysicsRuntimeBodyComponent");
        RUNTIME_EXCLUDED_COMPONENTS.add("PhysicsRuntimeJointComponent");
        RUNTIME_EXCLUDED_COMPONENTS.add("PhysicsCompiledFixturesComponent");
    }

    private static final Json JSON = new Json();

    static {
        JSON.setUsePrototypes(false);
        JSON.setOutputType(JsonWriter.OutputType.json);
        JSON.setIgnoreUnknownFields(true);
    }

    private RuntimeExport() {
    }

    /**
     * Export runtime to: <userProjectDir>/<RUNTIME_DIR_NAME>/
     *
     * @param studioCfg        Studio config (source of truth for scenes/options)
     * @param studioProjectDir Studio project directory selected by the user
     * @param userProjectDir   chosen export parent directory
     */
    public static RuntimeConfig exportRuntime(ProjectConfig studioCfg,
                                              FileHandle studioProjectDir,
                                              FileHandle userProjectDir) {
        if (studioCfg == null) throw new GdxRuntimeException("studioCfg is null");
        if (studioProjectDir == null) throw new GdxRuntimeException("studioProjectDir is null");
        if (userProjectDir == null) throw new GdxRuntimeException("userProjectDir is null");

        if (studioCfg.projectFileName == null || studioCfg.projectFileName.isBlank()) {
            throw new GdxRuntimeException("studioCfg.projectFileName is blank");
        }

        validateContentLayerInputs(studioCfg, studioProjectDir);
        FileHandle target = userProjectDir.child(RUNTIME_DIR_NAME);
        try (var hud = new SceneHudRuntimeExport().prepare(studioProjectDir, studioCfg)) {
            FileHandle candidate = AtomicDirectoryPublication.createCandidate(target);
            try {
                RuntimeConfig config = exportPrepared(studioCfg, studioProjectDir, candidate, target, hud);
                try (var publication = AtomicDirectoryPublication.publish(candidate, target)) {
                    publication.commit();
                }
                return config;
            } finally {
                AtomicDirectoryPublication.discardCandidate(candidate);
            }
        }
    }

    /** Preview can reuse an existing export without saving. Check the files the player will actually read. */
    public static void validatePreviewGraphs(FileHandle runtimeDir) {
        RuntimeConfig config = games.pixscape.runtime.loading.RuntimeProjectIO.loadProject(runtimeDir);
        ObjectSet<String> objects = new ObjectSet<>();
        for (SceneMetaRuntime scene : config.scenes.values()) {
            var file = config.scenesRoot(runtimeDir).child(RuntimeFs.filenameOnly(scene.file));
            new games.pixscape.runtime.loading.SceneLoader(file, scene);
            for (String id : scene.runtimeGameObjectIds) {
                objects.add(RuntimeFs.filenameOnly(games.pixscape.runtime.gameobject.GameObjectAssetId.normalize(id)));
            }
        }
        GameObjectAssetLoader loader = new GameObjectAssetLoader();
        for (String name : objects) loader.load(config.gameObjectsRoot(runtimeDir).child(name));
    }

    private static void validateContentLayerInputs(ProjectConfig cfg, FileHandle studioProjectDir) {
        ObjectMap<String, SceneMeta> scenes = cfg.getScenesMap();
        if (scenes != null) {
            for (ObjectMap.Entry<String, SceneMeta> entry : scenes) {
                SceneMeta scene = entry.value;
                if (scene == null || scene.file == null) continue;
                FileHandle file = studioProjectDir.child(StudioFs.DIR_SCENES)
                        .child(RuntimeFs.filenameOnly(scene.file));
                if (file.exists()) {
                    String serialized = file.readString("UTF-8");
                    games.pixscape.runtime.loading.SceneLoader.validateMapLightingConvention(serialized, file.path());
                    ContentLayerValidator.validateSerializedScene(serialized,
                            "Scene '" + file.path() + "'");
                }
            }
        }
        GameObjectAssetLoader loader = new GameObjectAssetLoader();
        FileHandle gameObjects = studioProjectDir.child(StudioFs.DIR_GAME_OBJECTS);
        for (String name : runtimeGameObjectNames(cfg)) {
            FileHandle file = gameObjects.child(name);
            if (!file.exists()) {
                throw new GdxRuntimeException("Missing runtime available Game Object: " + file.path());
            }
            loader.load(file);
        }
    }

    /** Matches scene atlas availability. Authored instances carry their visual dependencies inline;
     * sourceAssetId is editor provenance, not a request to retain an unspawnable definition. */
    private static Array<String> runtimeGameObjectNames(ProjectConfig cfg) {
        ObjectSet<String> unique = new ObjectSet<>();
        if (cfg.getScenesMap() != null) {
            for (ObjectMap.Entry<String, SceneMeta> entry : cfg.getScenesMap()) {
                SceneRuntimeAvailabilityData availability = entry.value == null ? null : entry.value.runtimeAvailability;
                if (availability == null || availability.gameObjectIds == null) {
                    continue;
                }
                for (String id : availability.gameObjectIds) {
                    String canonical = games.pixscape.runtime.gameobject.GameObjectAssetId.normalize(id);
                    unique.add(RuntimeFs.filenameOnly(canonical));
                }
            }
        }
        Array<String> names = new Array<>();
        for (String name : unique) {
            names.add(name);
        }
        names.sort();
        return names;
    }

    private static RuntimeConfig exportPrepared(ProjectConfig studioCfg, FileHandle studioProjectDir,
                                                FileHandle runtimeDir, FileHandle target,
                                                SceneHudRuntimeExport.PreparedExport hud) {

        // 1) RuntimeConfig
        RuntimeConfig out = new RuntimeConfig();
        out.version = (studioCfg.version != null && !studioCfg.version.isBlank())
                ? studioCfg.version
                : RuntimeConfig.DEFAULT_VERSION;

        out.projectFileName = studioCfg.projectFileName;

        // Optional/informational: it can be filled here once during export
        out.runtimeRootDir = target.path();

        out.scenesDir = RuntimeFs.DIR_SCENES;
        out.atlasesDir = RuntimeFs.DIR_ATLASES;
        out.effectsDir = RuntimeFs.DIR_EFFECTS;
        out.animationsDir = RuntimeFs.DIR_ANIMATIONS;
        out.shadersDir = RuntimeFs.DIR_SHADERS;
        out.audioDir = RuntimeFs.DIR_AUDIO;
        out.gameObjectsDir = RuntimeFs.DIR_GAME_OBJECTS;
        out.glSamples = studioCfg.glSamples;
        out.sceneAtlasMinFilter = studioCfg.sceneAtlasMinFilter;
        out.sceneAtlasMagFilter = studioCfg.sceneAtlasMagFilter;
        out.hudAtlasMinFilter = studioCfg.hudAtlasMinFilter;
        out.hudAtlasMagFilter = studioCfg.hudAtlasMagFilter;

        // 2) Studio scenes -> runtime (deterministic order)
        ObjectMap<String, SceneMeta> studioScenes = studioCfg.getScenesMap();
        if (studioScenes == null || studioScenes.size == 0) {
            throw new GdxRuntimeException("No scenes to export (studio config has empty scenes map).");
        }

        Array<String> sceneNames = new Array<>();
        for (ObjectMap.Entry<String, SceneMeta> e : studioScenes) {
            if (e.key != null) {
                sceneNames.add(e.key);
            }
        }
        sceneNames.sort(String::compareTo);

        for (String sceneName : sceneNames) {
            if (sceneName == null || sceneName.isBlank()) continue;

            SceneMeta studioMeta = studioScenes.get(sceneName);
            if (studioMeta == null) continue;

            String file = RuntimeFs.filenameOnly(studioMeta.file);
            if (file == null || file.isBlank()) {
                throw new GdxRuntimeException("Scene '" + sceneName + "' has no file; cannot export.");
            }

            SceneMetaRuntime runtimeMeta = new SceneMetaRuntime(studioMeta);
            // Ambient derivation used to mutate authored Scene metadata during export.
            SceneMeta lighting = new SceneMeta();
            lighting.ambientMulR = studioMeta.ambientMulR;
            lighting.ambientMulG = studioMeta.ambientMulG;
            lighting.ambientMulB = studioMeta.ambientMulB;
            lighting.ambientColorR = studioMeta.ambientColorR;
            lighting.ambientColorG = studioMeta.ambientColorG;
            lighting.ambientColorB = studioMeta.ambientColorB;
            lighting.ambientIntensity = studioMeta.ambientIntensity;
            SceneAmbientLighting.applyDefaultsAndDerive(lighting);
            runtimeMeta.ambientMulR = lighting.ambientMulR;
            runtimeMeta.ambientMulG = lighting.ambientMulG;
            runtimeMeta.ambientMulB = lighting.ambientMulB;
            runtimeMeta.name = (studioMeta.name != null && !studioMeta.name.isBlank())
                    ? studioMeta.name
                    : sceneName;
            runtimeMeta.file = file;

            if (runtimeMeta.pixelsPerMeter <= 0f) {
                runtimeMeta.pixelsPerMeter = 100f;
            }

            out.scenes.put(sceneName, runtimeMeta);
        }

        // 3) safe current scene
        out.currentSceneName = studioCfg.getCurrentSceneName();
        if (out.currentSceneName == null || !out.scenes.containsKey(out.currentSceneName)) {
            out.currentSceneName = out.firstSceneNameSorted();
        }

        // 4) Validation AVANT export physique
        out.applyDefaultsAndValidate(runtimeDir.child(PROJECT_JSON).path());

        // 5) Export runtime scenes
        FileHandle studioScenesDir = studioProjectDir.child(StudioFs.DIR_SCENES);
        FileHandle runtimeScenesDir = runtimeDir.child(out.scenesDir);
        runtimeScenesDir.mkdirs();

        for (ObjectMap.Entry<String, SceneMetaRuntime> e : out.scenes) {
            SceneMetaRuntime sm = e.value;
            if (sm == null) continue;

            FileHandle in = studioScenesDir.child(sm.file);
            if (!in.exists()) {
                throw new GdxRuntimeException("Missing studio scene file: " + in.path());
            }

            FileHandle outScene = runtimeScenesDir.child(sm.file);
            sanitizeArtemisSceneJson(in, outScene, RUNTIME_EXCLUDED_COMPONENTS);
            // Validate the final serialized graph in the Runtime's isolated World before publication.
            new games.pixscape.runtime.loading.SceneLoader(outScene, sm);
        }

        // 6) Copier les ressources runtime
        // Do not export Studio animation source frames.
        // Runtime sprite animations are atlas-backed.
        copySceneAtlases(studioCfg,
                studioProjectDir.child(StudioFs.DIR_ATLASES),
                runtimeDir.child(out.atlasesDir)
        );
        prepareExportNormals(studioCfg, studioProjectDir, runtimeDir);
        copyDirIfExists(
                studioProjectDir.child(StudioFs.DIR_ORIG_EFFECTS),
                runtimeDir.child(out.effectsDir)
        );
        copyRuntimeShaderResources(runtimeDir.child(out.shadersDir));
        copyDirIfExists(
                studioProjectDir.child(StudioFs.DIR_ORIG_SHADERS),
                runtimeDir.child(out.shadersDir)
        );
        copyDirIfExists(
                studioProjectDir.child(StudioFs.DIR_ORIG_AUDIO),
                runtimeDir.child(out.audioDir)
        );
        copyGameObjectFiles(
                studioCfg, studioProjectDir.child(StudioFs.DIR_GAME_OBJECTS),
                runtimeDir.child(out.gameObjectsDir)
        );

        FileHandle tileAnimationsFile = studioProjectDir.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON);
        TileAnimationsMetaDatabase tileAnimationsDb = tileAnimationsFile.exists()
                ? TileAnimationsIO.load(tileAnimationsFile)
                : TileAnimationsIO.createEmpty();
        IntSet runtimeTileAnimationIds = collectRuntimeTileAnimationIds(
                studioCfg, runtimeScenesDir, out, tileAnimationsDb);
        IntSet runtimeAnimationAssetIds = collectRuntimeAnimationAssetIds(
                studioCfg, runtimeScenesDir, runtimeDir.child(out.gameObjectsDir));

        // 6b) Export only animations reachable from runtime scenes, availability, or Game Objects.
        exportTileAnimations(
                tileAnimationsDb,
                runtimeTileAnimationIds,
                runtimeDir.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON)
        );
        exportAnimations(
                studioProjectDir.child(StudioFs.FILE_ASSETS_JSON),
                runtimeDir.child(ANIMATIONS_JSON),
                runtimeAnimationAssetIds
        );
        exportTilesetProfiles(
                studioProjectDir.child(StudioFs.FILE_ASSETS_JSON),
                runtimeDir.child(TILESET_PROFILES_JSON),
                studioCfg,
                tileAnimationsDb,
                runtimeScenesDir,
                out
        );

        // 7) Final project.json write
        hud.copyTo(runtimeDir);
        saveProject(out, runtimeDir, studioCfg);

        return out;
    }

    private static void copyRuntimeShaderResources(FileHandle shadersDir) {
        if (shadersDir == null) {
            return;
        }

        try {
            RuntimeShaderResources.copyTo(shadersDir.file().toPath());
        } catch (IOException e) {
            throw new GdxRuntimeException("Failed to export Pixscape runtime shaders: " + shadersDir.path(), e);
        }
    }

    private static void copyGameObjectFiles(ProjectConfig config, FileHandle sourceDir, FileHandle targetDir) {
        for (String name : runtimeGameObjectNames(config)) {
            FileHandle file = sourceDir.child(name);
            if (!file.exists() || file.isDirectory()) {
                throw new GdxRuntimeException("Missing runtime available Game Object: " + file.path());
            }
            // Preserve authored dormant spatial parameters. Absence of a footprint cannot prove
            // that API activation will never occur. This is a copy into the unpublished candidate.
            file.copyTo(targetDir.child(name));
        }
    }

    private static void prepareExportNormals(ProjectConfig config, FileHandle sourceProject, FileHandle runtimeDir) {
        FileHandle catalog = sourceProject.child(StudioFs.FILE_ASSETS_JSON);
        if (!catalog.exists()) {
            return;
        }
        AssetMetaDatabase db = AssetMetaDatabase.load(catalog);
        FileHandle output = runtimeDir.child(RuntimeFs.DIR_ATLASES);
        for (ObjectMap.Entry<String, SceneMeta> entry : config.getScenesMap()) {
            String tag = config.canonicalSceneTag(entry.key);
            if (tag == null || !output.child(tag + ".atlas").exists()) {
                continue;
            }
            java.util.Set<String> required = new java.util.HashSet<>();
            var descriptor = new com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData(output.child(tag + ".atlas"), output, false);
            FileHandle sourceColors = sourceProject.child(StudioFs.DIR_ATLASES).child(StudioFs.DIR_INPUT).child(tag);
            boolean embedded = false;
            for (var region : descriptor.getRegions()) {
                if (games.pixscape.runtime.service.NormalMapAtlas.isEmbedded(region.name)) {
                    embedded = true;
                    continue;
                }
                int marker = region.name.lastIndexOf("__a");
                if (marker < 0) continue;
                var asset = db.findById(Integer.parseInt(region.name.substring(marker + 3)));
                if (asset instanceof TileAssetMeta tile && tile.normalSourceRelPath != null)
                    required.add(tile.sourceRelPath());
            }
            if (!embedded && required.isEmpty()) continue;
            // Rebuild only this scene's published membership, including indexed animation frames.
            FileHandle scratch = AtomicDirectoryPublication.createCandidate(runtimeDir.child("normal-input"));
            try {
                FileHandle colors = scratch.child("colors");
                java.util.Set<String> names = new java.util.HashSet<>();
                for (var region : descriptor.getRegions()) {
                    if (!games.pixscape.runtime.service.NormalMapAtlas.isEmbedded(region.name))
                        names.add(region.name + "#" + region.index);
                }
                for (var input : games.pixscape.studio.service.atlas.SceneAtlasCoverage.snapshot(sourceColors).files()) {
                    String relative = input.relativePath();
                    String name = relative.substring(0, relative.length() - 4);
                    int index = -1;
                    int separator = name.lastIndexOf('_');
                    if (separator >= 0 && name.substring(separator + 1).matches("[0-9]+")) {
                        index = Integer.parseInt(name.substring(separator + 1));
                        name = name.substring(0, separator);
                    }
                    if (names.remove(name + "#" + index))
                        sourceColors.child(relative).copyTo(colors.child(relative));
                }
                if (!names.isEmpty())
                    throw new IllegalStateException("Repack scene " + tag + " before export. Missing inputs " + names);
                games.pixscape.studio.service.atlas.NormalAtlasPackingService.sync(sourceProject, colors, db, required);
                games.pixscape.studio.service.atlas.AtlasPackingService.packScene(colors, output, tag);
                games.pixscape.studio.service.atlas.SceneAtlasCoverage.validate(
                        games.pixscape.studio.service.atlas.SceneAtlasCoverage.snapshot(colors), output.child(tag + ".atlas"));
            } finally {
                AtomicDirectoryPublication.discardCandidate(scratch);
            }
        }
    }

    private static void exportTileAnimations(TileAnimationsMetaDatabase studioDb,
                                             IntSet runtimeTileAnimationIds,
                                             FileHandle runtimeFile) {
        if (runtimeFile == null) {
            return;
        }

        TileAnimationsMetaDatabase runtimeDb = TileAnimationsIO.createEmpty();
        runtimeDb.version = studioDb != null ? studioDb.version : null;

        if (studioDb == null || studioDb.animations == null || runtimeTileAnimationIds == null) {
            TileAnimationsIO.save(runtimeDb, runtimeFile);
            return;
        }

        for (TileAnimationProjectDefData def : studioDb.animations) {
            if (def == null || !runtimeTileAnimationIds.contains(def.id)) {
                continue;
            }
            if (!TileAnimationsIO.isExportable(def)) {
                continue;
            }

            TileAnimationProjectDefData exported = new TileAnimationProjectDefData();
            exported.id = def.id;
            exported.name = def.name;
            exported.frameAssetIds = def.frameAssetIds != null
                    ? java.util.Arrays.copyOf(def.frameAssetIds, def.frameAssetIds.length)
                    : new int[0];
            exported.baseTileAssetId = def.baseTileAssetId;
            exported.frameDurationsMs = def.frameDurationsMs != null
                    ? java.util.Arrays.copyOf(def.frameDurationsMs, def.frameDurationsMs.length)
                    : new int[0];

            runtimeDb.animations.add(exported);
        }

        TileAnimationsIO.save(runtimeDb, runtimeFile);
    }

    private static void exportAnimations(FileHandle assetsFile,
                                         FileHandle runtimeFile,
                                         IntSet runtimeAnimationAssetIds) {
        if (runtimeFile == null) {
            return;
        }

        AssetMetaDatabase assetDb = AssetMetaDatabase.load(assetsFile);
        JsonValue root = new JsonValue(JsonValue.ValueType.object);
        JsonValue animations = new JsonValue(JsonValue.ValueType.array);

        for (int i = 0; i < assetDb.size(); i++) {
            AssetMeta meta = assetDb.assetAt(i);
            if (!(meta instanceof AnimationAssetMeta animation)) {
                continue;
            }
            if (animation.id() <= 0) {
                continue;
            }
            if (runtimeAnimationAssetIds == null || !runtimeAnimationAssetIds.contains(animation.id())) {
                continue;
            }

            animations.addChild(animationJson(animation));
        }

        root.addChild("animations", animations);
        runtimeFile.parent().mkdirs();
        String pretty = root.prettyPrint(JsonWriter.OutputType.json, 120);
        StudioIO.writeAtomic(runtimeFile, out -> out.write(pretty.getBytes(StandardCharsets.UTF_8)));
    }

    private static void exportTilesetProfiles(FileHandle assetsFile,
                                              FileHandle runtimeFile,
                                              ProjectConfig studioCfg,
                                              TileAnimationsMetaDatabase tileAnimationsDb,
                                              FileHandle runtimeScenesDir,
                                              RuntimeConfig runtimeCfg) {
        if (runtimeFile == null) {
            return;
        }

        AssetMetaDatabase assetDb = AssetMetaDatabase.load(assetsFile);
        IntSet runtimeTileAssetIds = new IntSet();
        collectRuntimeAvailabilityTileAssetIds(studioCfg, runtimeTileAssetIds, tileAnimationsDb);
        collectRuntimeSceneTileAssetIds(runtimeScenesDir, runtimeCfg, runtimeTileAssetIds, tileAnimationsDb, assetDb);
        FileHandle exportedGameObjects = runtimeFile.parent().child(StudioFs.DIR_GAME_OBJECTS);
        if (exportedGameObjects.exists()) for (FileHandle file : exportedGameObjects.list()) {
            if (!file.name().endsWith(GameObjectAsset.EXTENSION)) continue;
            GameObjectAsset asset = new GameObjectAssetLoader().load(file);
            for (GameObjectAsset.GameObjectEntityData entity : asset.entities)
                if (entity.assetRef != null && assetDb.findById(entity.assetRef.assetId) instanceof TileAssetMeta)
                    runtimeTileAssetIds.add(entity.assetRef.assetId);
        }
        IntMap<IntArray> tileIdsByTilesetId = collectRuntimeTileIdsByTileset(assetDb, runtimeTileAssetIds);

        JsonValue root = new JsonValue(JsonValue.ValueType.object);
        root.addChild("format", new JsonValue(TILESET_PROFILES_FORMAT));
        root.addChild("version", new JsonValue(games.pixscape.runtime.tiled.profile.RuntimeTilesetProfiles.VERSION));

        JsonValue tilesets = new JsonValue(JsonValue.ValueType.array);
        if (tileIdsByTilesetId.size > 0) {
            Array<TilesetAssetMeta> exportableTilesets = new Array<>();
            for (int i = 0; i < assetDb.size(); i++) {
                AssetMeta meta = assetDb.assetAt(i);
                if (meta instanceof TilesetAssetMeta tileset
                        && tileset.id() > 0
                        && tileIdsByTilesetId.containsKey(tileset.id())) {
                    exportableTilesets.add(tileset);
                }
            }
            exportableTilesets.sort(RuntimeExport::compareTilesets);

            for (TilesetAssetMeta tileset : exportableTilesets) {
                IntArray tileIds = tileIdsByTilesetId.get(tileset.id());
                if (tileIds == null || tileIds.size == 0) {
                    continue;
                }
                tileIds.sort();
                JsonValue profile = tilesetProfileJson(tileset, tileIds);
                JsonValue definitions = new JsonValue(JsonValue.ValueType.array);
                com.badlogic.gdx.utils.Json definitionJson = new com.badlogic.gdx.utils.Json();
                definitionJson.setOutputType(JsonWriter.OutputType.json);
                for (int i = 0; i < tileIds.size; i++) {
                    TileAssetMeta tile = (TileAssetMeta) assetDb.findById(tileIds.get(i));
                    // Legacy assets without a local ID remain renderable; never invent an identity.
                    if (tile.sheetIndex < 0) continue;
                    games.pixscape.runtime.tiled.profile.TileDefinitionData definition =
                            new games.pixscape.runtime.tiled.profile.TileDefinitionData();
                    definition.assetId = tile.id();
                    definition.localId = tile.sheetIndex;
                    definition.properties = tile.properties.copy();
                    definitions.addChild(new com.badlogic.gdx.utils.JsonReader().parse(definitionJson.toJson(definition)));
                }
                profile.addChild("tiles", definitions);
                JsonValue normals = new JsonValue(JsonValue.ValueType.array);
                for (int i = 0; i < tileIds.size; i++) {
                    TileAssetMeta tile = (TileAssetMeta) assetDb.findById(tileIds.get(i));
                    if (tile.normalSourceRelPath == null) continue;
                    FileHandle source = assetsFile.parent().child(tile.normalSourceRelPath);
                    FileHandle color = assetsFile.parent().child(tile.sourceRelPath());
                    if (!source.exists())
                        throw new GdxRuntimeException("Tile normal resource is missing: " + tile.id());
                    // Exact source dimensions remain independent of atlas trim, rotation, padding and aliases.
                    try {
                        var normalPixels = javax.imageio.ImageIO.read(source.file());
                        var colorPixels = javax.imageio.ImageIO.read(color.file());
                        if (normalPixels == null || colorPixels == null
                                || normalPixels.getWidth() != colorPixels.getWidth()
                                || normalPixels.getHeight() != colorPixels.getHeight())
                            throw new GdxRuntimeException("Tile normal dimensions are invalid: " + tile.id());
                    } catch (java.io.IOException failure) {
                        throw new GdxRuntimeException("Cannot validate tile normal", failure);
                    }
                    String relative = "normals/" + tile.id() + ".png";
                    source.copyTo(runtimeFile.parent().child(relative));
                    JsonValue normal = new JsonValue(JsonValue.ValueType.object);
                    normal.addChild("tileAssetId", new JsonValue(tile.id()));
                    normal.addChild("source", new JsonValue(relative));
                    normals.addChild(normal);
                }
                profile.addChild("normalMaps", normals);
                tilesets.addChild(profile);
            }
        }
        root.addChild("tilesets", tilesets);

        runtimeFile.parent().mkdirs();
        String pretty = root.prettyPrint(JsonWriter.OutputType.json, 120);
        StudioIO.writeAtomic(runtimeFile, out -> out.write(pretty.getBytes(StandardCharsets.UTF_8)));
    }

    private static IntSet collectRuntimeTileAnimationIds(ProjectConfig studioCfg,
                                                         FileHandle runtimeScenesDir,
                                                         RuntimeConfig runtimeCfg,
                                                         TileAnimationsMetaDatabase tileAnimationsDb) {
        IntSet out = new IntSet();
        collectRuntimeAvailabilityTileAnimationIds(studioCfg, out);
        collectRuntimeSceneTileAnimationIds(runtimeScenesDir, runtimeCfg, tileAnimationsDb, out);
        return out;
    }

    private static void collectRuntimeAvailabilityTileAnimationIds(ProjectConfig studioCfg, IntSet out) {
        if (studioCfg == null || out == null || studioCfg.getScenesMap() == null) {
            return;
        }

        for (ObjectMap.Entry<String, SceneMeta> entry : studioCfg.getScenesMap()) {
            SceneRuntimeAvailabilityData availability = entry.value != null
                    ? entry.value.runtimeAvailability
                    : null;
            if (availability == null || availability.tiledAnimationIds == null) {
                continue;
            }
            for (Integer animationId : availability.tiledAnimationIds) {
                if (animationId != null && animationId > 0) {
                    out.add(animationId);
                }
            }
        }
    }

    private static void collectRuntimeSceneTileAnimationIds(FileHandle runtimeScenesDir,
                                                            RuntimeConfig runtimeCfg,
                                                            TileAnimationsMetaDatabase tileAnimationsDb,
                                                            IntSet out) {
        if (runtimeScenesDir == null || runtimeCfg == null || runtimeCfg.scenes == null || out == null) {
            return;
        }

        for (ObjectMap.Entry<String, SceneMetaRuntime> entry : runtimeCfg.scenes) {
            SceneMetaRuntime scene = entry.value;
            String file = scene != null ? RuntimeFs.filenameOnly(scene.file) : null;
            if (file == null || file.isBlank()) {
                continue;
            }
            FileHandle sceneFile = runtimeScenesDir.child(file);
            if (!sceneFile.exists()) {
                throw new GdxRuntimeException("Runtime export missing exported scene file while collecting tiled animations: "
                        + sceneFile.path());
            }
            TiledLayerTileIds.forEach(new JsonReader().parse(sceneFile), id -> {
                if (isTileAnimationId(tileAnimationsDb, id)) out.add(id);
            });
        }
    }

    private static boolean isTileAnimationId(TileAnimationsMetaDatabase db, int animationId) {
        if (db == null || db.animations == null || animationId <= 0) {
            return false;
        }
        for (TileAnimationProjectDefData def : db.animations) {
            if (def != null && def.id == animationId) {
                return true;
            }
        }
        return false;
    }

    private static IntSet collectRuntimeAnimationAssetIds(ProjectConfig studioCfg,
                                                          FileHandle runtimeScenesDir,
                                                          FileHandle runtimeGameObjectsDir) {
        IntSet out = new IntSet();
        collectRuntimeAvailabilityAnimationAssetIds(studioCfg, out);
        collectRuntimeSceneAnimationAssetIds(runtimeScenesDir, out);
        collectRuntimeAvailableGameObjectAnimationAssetIds(studioCfg, runtimeGameObjectsDir, out);
        return out;
    }

    private static void collectRuntimeAvailabilityAnimationAssetIds(ProjectConfig studioCfg, IntSet out) {
        if (studioCfg == null || out == null || studioCfg.getScenesMap() == null) {
            return;
        }

        for (ObjectMap.Entry<String, SceneMeta> entry : studioCfg.getScenesMap()) {
            SceneRuntimeAvailabilityData availability = entry.value != null
                    ? entry.value.runtimeAvailability
                    : null;
            if (availability == null || availability.animationAssetIds == null) {
                continue;
            }
            for (Integer assetId : availability.animationAssetIds) {
                if (assetId != null && assetId > 0) {
                    out.add(assetId);
                }
            }
        }
    }

    private static void collectRuntimeSceneAnimationAssetIds(FileHandle runtimeScenesDir, IntSet out) {
        if (runtimeScenesDir == null || !runtimeScenesDir.exists() || out == null) {
            return;
        }

        for (FileHandle sceneFile : runtimeScenesDir.list()) {
            if (sceneFile.isDirectory() || !sceneFile.name().endsWith(".json")) {
                continue;
            }
            JsonValue entities = new JsonReader().parse(sceneFile).get("entities");
            if (entities == null || !entities.isObject()) {
                continue;
            }
            for (JsonValue entity = entities.child; entity != null; entity = entity.next) {
                JsonValue components = entity.get("components");
                JsonValue animation = components != null ? components.get("AnimationComponent") : null;
                if (animation != null && animation.isObject()) {
                    collectIntBagAssetIds(animation.get("animationAssetIds"), out);
                }
            }
        }
    }

    private static void collectRuntimeAvailableGameObjectAnimationAssetIds(ProjectConfig studioCfg,
                                                                           FileHandle runtimeGameObjectsDir,
                                                                           IntSet out) {
        if (studioCfg == null || runtimeGameObjectsDir == null || !runtimeGameObjectsDir.exists()
                || out == null || studioCfg.getScenesMap() == null) {
            return;
        }

        GameObjectAssetLoader loader = new GameObjectAssetLoader();
        for (String fileName : runtimeGameObjectNames(studioCfg)) {
            FileHandle file = runtimeGameObjectsDir.child(fileName);
            if (!file.exists()) {
                throw new GdxRuntimeException("Missing exported Game Object: " + file.path());
            }
            GameObjectAsset asset = loader.load(file);
            for (GameObjectAsset.GameObjectEntityData entity : asset.entities) {
                if (entity.animation == null || entity.animation.animationAssetIds == null) {
                    continue;
                }
                for (int index = 0; index < entity.animation.animationAssetIds.size; index++) {
                    int animationAssetId = entity.animation.animationAssetIds.get(index);
                    if (animationAssetId > 0) {
                        out.add(animationAssetId);
                    }
                }
            }
        }
    }

    private static void collectIntBagAssetIds(JsonValue bag, IntSet out) {
        JsonValue items = bag != null ? bag.get("items") : null;
        if (items == null || !items.isArray() || out == null) {
            return;
        }

        int size = bag.getInt("size", items.size);
        int index = 0;
        for (JsonValue item = items.child; item != null && index < size; item = item.next, index++) {
            int assetId = item.asInt();
            if (assetId > 0) {
                out.add(assetId);
            }
        }
    }

    private static void collectRuntimeAvailabilityTileAssetIds(ProjectConfig studioCfg,
                                                               IntSet out,
                                                               TileAnimationsMetaDatabase tileAnimationsDb) {
        if (studioCfg == null) {
            return;
        }

        ObjectMap<String, SceneMeta> scenes = studioCfg.getScenesMap();
        if (scenes == null || scenes.size == 0) {
            return;
        }

        for (ObjectMap.Entry<String, SceneMeta> entry : scenes) {
            SceneMeta scene = entry != null ? entry.value : null;
            SceneRuntimeAvailabilityData availability = scene != null ? scene.runtimeAvailability : null;
            if (availability == null || availability.tiledTileAssetIds == null) {
                continue;
            }
            for (Integer assetId : availability.tiledTileAssetIds) {
                if (assetId != null && assetId > 0) {
                    out.add(assetId);
                }
            }
            if (availability.tiledAnimationIds != null) {
                for (Integer animationId : availability.tiledAnimationIds) {
                    addTiledAnimationFrameAssetIds(tileAnimationsDb, animationId, out);
                }
            }
        }
    }

    private static void collectRuntimeSceneTileAssetIds(FileHandle runtimeScenesDir,
                                                        RuntimeConfig runtimeCfg,
                                                        IntSet out,
                                                        TileAnimationsMetaDatabase tileAnimationsDb,
                                                        AssetMetaDatabase assetDb) {
        if (runtimeScenesDir == null || runtimeCfg == null || runtimeCfg.scenes == null || runtimeCfg.scenes.size == 0) {
            return;
        }

        for (ObjectMap.Entry<String, SceneMetaRuntime> entry : runtimeCfg.scenes) {
            SceneMetaRuntime scene = entry != null ? entry.value : null;
            String file = scene != null ? RuntimeFs.filenameOnly(scene.file) : null;
            if (file == null || file.isBlank()) {
                continue;
            }

            FileHandle sceneFile = runtimeScenesDir.child(file);
            if (!sceneFile.exists()) {
                throw new GdxRuntimeException("Runtime export missing exported scene file while collecting tiled profiles: "
                        + sceneFile.path());
            }

            IntSet sceneTileIds = new IntSet();
            TiledLayerTileIds.forEach(new JsonReader().parse(sceneFile), id -> {
                if (!addTiledAnimationFrameAssetIds(tileAnimationsDb, id, sceneTileIds)) sceneTileIds.add(id);
            });
            for (IntSet.IntSetIterator it = sceneTileIds.iterator(); it.hasNext; ) {
                int id = it.next();
                AssetMeta asset = assetDb.findById(id);
                if (!(asset instanceof TileAssetMeta)) {
                    String reason = asset == null ? "which is missing from the asset catalog"
                            : "which has type " + asset.type() + " in the asset catalog";
                    throw new GdxRuntimeException("Scene '" + entry.key + "' references tile ID " + id + ", " + reason + ".");
                }
                out.add(id);
            }
        }
    }

    private static boolean addTiledAnimationFrameAssetIds(TileAnimationsMetaDatabase db,
                                                          Integer tileAnimationId,
                                                          IntSet out) {
        if (db == null || db.animations == null || tileAnimationId == null || tileAnimationId <= 0 || out == null) {
            return false;
        }
        for (TileAnimationProjectDefData def : db.animations) {
            if (def == null || def.id != tileAnimationId) continue;
            if (def.frameAssetIds != null) {
                if (def.baseTileAssetId > 0) out.add(def.baseTileAssetId);
                for (int frameAssetId : def.frameAssetIds) {
                    if (frameAssetId > 0) {
                        out.add(frameAssetId);
                    }
                }
            }
            return true;
        }
        return false;
    }

    private static IntMap<IntArray> collectRuntimeTileIdsByTileset(AssetMetaDatabase assetDb,
                                                                   IntSet runtimeTileAssetIds) {
        IntMap<IntArray> out = new IntMap<>();
        if (assetDb == null || runtimeTileAssetIds == null || runtimeTileAssetIds.size == 0) {
            return out;
        }

        for (IntSet.IntSetIterator it = runtimeTileAssetIds.iterator(); it.hasNext; ) {
            int tileAssetId = it.next();
            AssetMeta tileMeta = assetDb.findById(tileAssetId);
            if (!(tileMeta instanceof TileAssetMeta tile)) {
                throw new GdxRuntimeException("Runtime export requires a tile asset profile, but asset "
                        + tileAssetId + " is not a tile asset.");
            }
            if (tile.tilesetId <= 0) {
                throw new GdxRuntimeException("Runtime export requires a tileset profile for tile asset "
                        + tileAssetId + ", but the tile has no tileset id.");
            }
            AssetMeta tilesetMeta = assetDb.findById(tile.tilesetId);
            if (!(tilesetMeta instanceof TilesetAssetMeta)) {
                throw new GdxRuntimeException("Runtime export requires a tileset profile for tile asset "
                        + tileAssetId + ", but tileset " + tile.tilesetId + " is missing.");
            }

            IntArray tileIds = out.get(tile.tilesetId);
            if (tileIds == null) {
                tileIds = new IntArray();
                out.put(tile.tilesetId, tileIds);
            }
            if (!tileIds.contains(tile.id())) {
                tileIds.add(tile.id());
            }
        }

        return out;
    }

    private static JsonValue tilesetProfileJson(TilesetAssetMeta tileset, IntArray tileIds) {
        tileset.normalizeProfileDefaults();

        JsonValue node = new JsonValue(JsonValue.ValueType.object);
        node.addChild("tilesetId", new JsonValue(tileset.id()));
        node.addChild("properties", new JsonReader().parse(new Json().toJson(tileset.properties)));
        node.addChild("logicalPath", new JsonValue(tileset.logicalPath()));
        node.addChild("tileWidth", new JsonValue(tileset.tileWidth));
        node.addChild("tileHeight", new JsonValue(tileset.tileHeight));
        node.addChild("referenceCellWidth", new JsonValue(tileset.referenceCellWidth));
        node.addChild("referenceCellHeight", new JsonValue(tileset.referenceCellHeight));
        node.addChild("projection", new JsonValue(tiledProjectionWireName(tileset.projection)));
        node.addChild("anchor", new JsonValue(tileset.anchor != null ? tileset.anchor.wireName() : null));
        node.addChild("offsetX", new JsonValue(tileset.offsetX));
        node.addChild("offsetY", new JsonValue(tileset.offsetY));
        node.addChild("renderSize", new JsonValue(tileset.renderSize != null ? tileset.renderSize.wireName() : null));

        JsonValue tileAssetIds = new JsonValue(JsonValue.ValueType.array);
        for (int i = 0; i < tileIds.size; i++) {
            tileAssetIds.addChild(new JsonValue(tileIds.get(i)));
        }
        node.addChild("tileAssetIds", tileAssetIds);
        return node;
    }

    private static int compareTilesets(TilesetAssetMeta left, TilesetAssetMeta right) {
        String leftPath = left != null && left.logicalPath() != null ? left.logicalPath() : "";
        String rightPath = right != null && right.logicalPath() != null ? right.logicalPath() : "";
        int byPath = leftPath.compareTo(rightPath);
        if (byPath != 0) {
            return byPath;
        }
        int leftId = left != null ? left.id() : 0;
        int rightId = right != null ? right.id() : 0;
        return Integer.compare(leftId, rightId);
    }

    private static String tiledProjectionWireName(TiledProjection projection) {
        if (projection == TiledProjection.ISO) return "isometric";
        return "orthogonal";
    }

    private static JsonValue animationJson(AnimationAssetMeta animation) {
        AnimationDefData definition = StudioAnimationAssets.toRuntimeData(animation);
        new AnimationDef(definition);
        JsonValue node = new JsonValue(JsonValue.ValueType.object);
        node.addChild("assetId", new JsonValue(definition.assetId));
        node.addChild("name", new JsonValue(definition.name));
        node.addChild("fps", new JsonValue(definition.fps));
        node.addChild("currentClip", new JsonValue(definition.currentClip));
        node.addChild("frameCount", new JsonValue(definition.frameCount));

        JsonValue clips = new JsonValue(JsonValue.ValueType.array);
        for (AnimationClipDefData clip : definition.clips) {
            clips.addChild(animationClipJson(clip));
        }
        node.addChild("clips", clips);
        return node;
    }

    private static JsonValue animationClipJson(AnimationClipDefData clip) {
        JsonValue node = new JsonValue(JsonValue.ValueType.object);
        node.addChild("name", new JsonValue(clip.name));
        node.addChild("start", new JsonValue(clip.start));
        node.addChild("end", new JsonValue(clip.end));
        node.addChild("flipX", new JsonValue(clip.flipX));
        return node;
    }

    public static void saveProject(RuntimeConfig cfg, FileHandle projectDir) {
        saveProject(cfg, projectDir, null);
    }

    private static void saveProject(RuntimeConfig cfg, FileHandle projectDir, ProjectConfig studioCfg) {
        if (cfg == null) throw new GdxRuntimeException("cfg is null");
        if (projectDir == null) throw new GdxRuntimeException("projectDir is null");

        projectDir.mkdirs();
        FileHandle file = projectDir.child(PROJECT_JSON);

        // Do not rewrite runtimeRootDir here.
        cfg.applyDefaultsAndValidate(file.path());

        final byte[] bytes;
        try {
            String pretty = JSON.prettyPrint(cfg);
            JsonValue root = new JsonReader().parse(pretty);
            root.remove("projectKind");
            root.addChild("projectKind", new JsonValue(RUNTIME_PROJECT_KIND));
            injectRuntimeAvailability(root, studioCfg);
            pretty = root.prettyPrint(JsonWriter.OutputType.json, 1);
            bytes = pretty.getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new GdxRuntimeException("Failed to serialize runtime project json: " + file.path(), e);
        }

        StudioIO.writeAtomic(file, out -> out.write(bytes));
    }

    private static void injectRuntimeAvailability(JsonValue runtimeProjectRoot, ProjectConfig studioCfg) {
        if (runtimeProjectRoot == null || studioCfg == null) return;

        JsonValue scenes = runtimeProjectRoot.get("scenes");
        if (scenes == null || !scenes.isObject()) return;

        for (JsonValue sceneValue = scenes.child; sceneValue != null; sceneValue = sceneValue.next) {
            String sceneName = sceneValue.name;
            SceneMeta studioMeta = studioCfg.getSceneMeta(sceneName);
            SceneRuntimeAvailabilityData data = studioMeta != null ? studioMeta.runtimeAvailability : null;
            if (data == null) {
                data = new SceneRuntimeAvailabilityData();
            }

            sceneValue.remove("runtimeAvailability");
            sceneValue.addChild("runtimeAvailability", runtimeAvailabilityJson(data));
        }
    }

    private static JsonValue runtimeAvailabilityJson(SceneRuntimeAvailabilityData data) {
        JsonValue root = new JsonValue(JsonValue.ValueType.object);

        JsonValue sprites = new JsonValue(JsonValue.ValueType.array);
        if (data.spriteAssetIds != null) {
            for (Integer assetId : data.spriteAssetIds) {
                if (assetId != null && assetId > 0) {
                    sprites.addChild(new JsonValue(assetId));
                }
            }
        }
        root.addChild("sprites", sprites);

        JsonValue animations = new JsonValue(JsonValue.ValueType.array);
        if (data.animationAssetIds != null) {
            for (Integer assetId : data.animationAssetIds) {
                if (assetId != null && assetId > 0) {
                    animations.addChild(new JsonValue(assetId));
                }
            }
        }
        root.addChild("animations", animations);

        JsonValue particles = new JsonValue(JsonValue.ValueType.array);
        if (data.particleEffectPaths != null) {
            for (String effectPath : data.particleEffectPaths) {
                if (effectPath != null && !effectPath.isBlank()) {
                    particles.addChild(new JsonValue(effectPath));
                }
            }
        }
        root.addChild("particles", particles);

        JsonValue gameObjects = new JsonValue(JsonValue.ValueType.array);
        if (data.gameObjectIds != null) {
            for (String gameObjectId : data.gameObjectIds) {
                if (gameObjectId != null && !gameObjectId.isBlank()) {
                    gameObjects.addChild(new JsonValue(gameObjectId));
                }
            }
        }
        root.addChild("gameObjects", gameObjects);

        JsonValue tiledTiles = new JsonValue(JsonValue.ValueType.array);
        if (data.tiledTileAssetIds != null) {
            for (Integer assetId : data.tiledTileAssetIds) {
                if (assetId != null && assetId > 0) {
                    tiledTiles.addChild(new JsonValue(assetId));
                }
            }
        }
        root.addChild("tiledTiles", tiledTiles);

        JsonValue tiledAnimations = new JsonValue(JsonValue.ValueType.array);
        if (data.tiledAnimationIds != null) {
            for (Integer animationId : data.tiledAnimationIds) {
                if (animationId != null && animationId > 0) {
                    tiledAnimations.addChild(new JsonValue(animationId));
                }
            }
        }
        root.addChild("tiledAnimations", tiledAnimations);

        return root;
    }

    // ---------------------------------------------------------------------
    // Artemis JSON sanitizing
    // ---------------------------------------------------------------------

    private static void sanitizeArtemisSceneJson(FileHandle inFile,
                                                 FileHandle outFile,
                                                 ObjectSet<String> studioOnlyComponents) {
        JsonValue root;
        try {
            root = new JsonReader().parse(inFile);
        } catch (Exception e) {
            throw new GdxRuntimeException("Failed to parse scene json: " + inFile.path(), e);
        }

        if (root == null) {
            throw new GdxRuntimeException("Invalid scene json (null): " + inFile.path());
        }

        exportLayerNames(root);
        removeStudioOnlyArtemisComponents(root, studioOnlyComponents);

        outFile.parent().mkdirs();
        try {
            String pretty = root.prettyPrint(JsonWriter.OutputType.json, 120);
            StudioIO.writeAtomic(outFile, out -> {
                byte[] bytes = pretty.getBytes(StandardCharsets.UTF_8);
                out.write(bytes);
            });
        } catch (Exception e) {
            throw new GdxRuntimeException("Failed to write runtime scene json: " + outFile.path(), e);
        }
    }

    private static void exportLayerNames(JsonValue root) {
        // Keep the authored name only; editor description/locking never enter Runtime.
        JsonValue identifiers = root.get("componentIdentifiers");
        if (identifiers != null) {
            for (JsonValue entry = identifiers.child; entry != null; entry = entry.next) {
                if ("LayerMetaComponent".equals(entry.asString())) {
                    identifiers.addChild("games.pixscape.runtime.component.LayerNameComponent",
                            new JsonValue("LayerNameComponent"));
                    break;
                }
            }
        }
        JsonValue archetypes = root.get("archetypes");
        if (archetypes != null) {
            for (JsonValue archetype = archetypes.child; archetype != null; archetype = archetype.next) {
                for (JsonValue component = archetype.child; component != null; component = component.next) {
                    if ("LayerMetaComponent".equals(component.asString())) component.set("LayerNameComponent");
                }
            }
        }
        JsonValue entities = root.get("entities");
        if (entities == null) return;
        for (JsonValue entity = entities.child; entity != null; entity = entity.next) {
            JsonValue components = entity.get("components");
            JsonValue metadata = components != null ? components.get("LayerMetaComponent") : null;
            if (metadata == null) continue;
            JsonValue name = new JsonValue(JsonValue.ValueType.object);
            name.addChild("name", new JsonValue(metadata.getString("name", "unnamed")));
            components.addChild("LayerNameComponent", name);
        }
    }

    private static void removeStudioOnlyArtemisComponents(JsonValue root,
                                                          ObjectSet<String> studioOnlyComponents) {
        if (root == null || studioOnlyComponents == null) return;

        // componentIdentifiers: object { "fqcn":"ShortName", ... }
        JsonValue compIds = root.get("componentIdentifiers");
        if (compIds != null && compIds.isObject()) {
            for (JsonValue entry = compIds.child; entry != null; ) {
                JsonValue next = entry.next;

                String fqcn = entry.name;
                String shortName = entry.asString();

                boolean remove = shortName != null && studioOnlyComponents.contains(shortName);
                if (!remove && fqcn != null && fqcn.contains(".studio.")) {
                    remove = true;
                }

                if (remove) {
                    compIds.remove(fqcn);
                }
                entry = next;
            }
        }

        // archetypes: object { "1":[ "CompA","CompB"... ], ... }
        JsonValue archetypes = root.get("archetypes");
        if (archetypes != null && archetypes.isObject()) {
            for (JsonValue entry = archetypes.child; entry != null; entry = entry.next) {
                if (entry.isArray()) {
                    removeFromStringArray(entry, studioOnlyComponents);
                }
            }
        }

        JsonValue entities = root.get("entities");
        if (entities != null && entities.isObject()) {
            for (JsonValue ent = entities.child; ent != null; ent = ent.next) {
                JsonValue comps = ent.get("components");
                if (comps == null || !comps.isObject()) continue;

                for (String compName : studioOnlyComponents) {
                    if (compName != null && comps.has(compName)) {
                        comps.remove(compName);
                    }
                }
            }
        }
    }

    /** Scene packs already contain authored usage plus that scene's runtime availability.
     * Copy only their manifests/pages; orphan packs and authoring inputs are not runtime resources.
     * HUD resources are published separately by SceneHudRuntimeExport. */
    private static void copySceneAtlases(ProjectConfig config, FileHandle source, FileHandle destination) {
        if (!source.exists()) {
            return;
        }
        for (ObjectMap.Entry<String, SceneMeta> entry : config.getScenesMap()) {
            String tag = config.canonicalSceneTag(entry.key);
            copyAtlas(source, destination, tag);
        }
    }

    private static void copyAtlas(FileHandle source, FileHandle destination, String tag) {
        FileHandle descriptor = source.child(tag + ".atlas");
        if (!descriptor.exists()) {
            return;
        }
        var data = new com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData(descriptor, source, false);
        java.nio.file.Path root = source.file().toPath().toAbsolutePath().normalize();
        for (var page : data.getPages()) {
            java.nio.file.Path path = page.textureFile.file().toPath().toAbsolutePath().normalize();
            if (!path.startsWith(root)) {
                throw new IllegalArgumentException("Atlas page escapes its resource directory: " + path);
            }
            page.textureFile.copyTo(destination.child(root.relativize(path).toString()));
        }
        descriptor.copyTo(destination.child(descriptor.name()));
    }

    private static void removeFromStringArray(JsonValue array, ObjectSet<String> toRemove) {
        if (array == null || !array.isArray() || toRemove == null) return;

        for (JsonValue item = array.child; item != null; ) {
            JsonValue next = item.next;
            String compName = item.asString();
            if (compName != null && toRemove.contains(compName)) {
                int idx = indexOfChild(array, item);
                if (idx >= 0) {
                    array.remove(idx);
                }
            }
            item = next;
        }
    }

    private static int indexOfChild(JsonValue array, JsonValue target) {
        int i = 0;
        for (JsonValue it = array.child; it != null; it = it.next, i++) {
            if (it == target) return i;
        }
        return -1;
    }

    static void copyDirIfExists(FileHandle srcDir, FileHandle dstDir) {
        if (srcDir == null || !srcDir.exists()) return;
        if (dstDir == null) return;

        if (ProjectFileCleanupService.shouldSkipRuntimeExportDirectory(srcDir)) {
            return;
        }

        dstDir.mkdirs();

        FileHandle[] list = srcDir.list();
        if (list == null) return;

        for (FileHandle f : list) {
            if (f == null) continue;

            if (f.isDirectory()) {
                if (ProjectFileCleanupService.shouldSkipRuntimeExportDirectory(f)) {
                    continue;
                }

                copyDirIfExists(f, dstDir.child(f.name()));
                continue;
            }

            if (ProjectFileCleanupService.shouldSkipRuntimeExportFile(f)) {
                continue;
            }

            f.copyTo(dstDir.child(f.name()));
        }
    }

}
