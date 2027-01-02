package games.pixscape.studio.service.asset;

import com.artemis.Aspect;
import com.artemis.World;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.IntSet;
import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;
import com.badlogic.gdx.utils.SerializationException;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.ParticleEmitterComponent;
import games.pixscape.runtime.component.TiledAnimationComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.hud.HudScreenAsset;
import games.pixscape.runtime.hud.document.HudDocumentCodec;
import games.pixscape.runtime.hud.document.HudDocumentValidator;
import games.pixscape.runtime.hud.document.HudFontReferences;
import games.pixscape.runtime.hud.document.HudNode;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.document.HudScreenEditorDocument;
import games.pixscape.studio.io.SceneAssetIds;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.io.TiledLayerTileIds;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.tiled.TileCatalogEditRejectedException;

import java.io.File;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

public final class AssetUsageScanner {

    public static final class AssetDeletionRejectedException extends IllegalStateException {
        public AssetDeletionRejectedException(String message) {
            super(message);
        }

        private AssetDeletionRejectedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final World world;
    private final ProjectConfig projectConfig;
    private final AssetMetaDatabase assetMetaDatabase;
    private final List<HudScreenEditorDocument> openHudDocuments;

    public AssetUsageScanner(World world,
                             ProjectConfig projectConfig,
                             AssetMetaDatabase assetMetaDatabase) {
        this(world, projectConfig, assetMetaDatabase, List.of());
    }

    public AssetUsageScanner(World world, ProjectConfig projectConfig,
                             AssetMetaDatabase assetMetaDatabase,
                             List<HudScreenEditorDocument> openHudDocuments) {
        this.world = world;
        this.projectConfig = Objects.requireNonNull(projectConfig, "projectConfig");
        this.assetMetaDatabase = Objects.requireNonNull(assetMetaDatabase, "assetMetaDatabase");
        this.openHudDocuments = List.copyOf(openHudDocuments != null ? openHudDocuments : List.of());
    }

    public AssetUsageReport scanAsset(int assetId) {
        var asset = assetId > 0 ? assetMetaDatabase.findById(assetId) : null;
        return asset == null ? AssetUsageReport.empty() : scanAssets(List.of(asset), List.of()).get(asset);
    }

    public Map<AssetMeta, AssetUsageReport> scanAssets(Iterable<AssetMeta> selection,
                                                               Collection<SceneEditorContext> openScenes) {
        var reports = new LinkedHashMap<AssetMeta, AssetUsageReport>();
        var targets = new LinkedHashMap<AssetMeta, UsageAccumulator>();
        for (var asset : selection) {
            var acc = new UsageAccumulator();
            switch (asset.type()) {
                case FONT -> scanBitmapFontHudDocuments(asset.id(), acc);
                case SKIN -> scanSkinHudDocuments(asset.sourceRelPath(), acc);
                default -> {
                    targets.put(asset, acc);
                    continue;
                }
            }
            reports.put(asset, acc.toReport());
        }
        if (!targets.isEmpty()) {
            if (world == null) {
                throw new IllegalStateException("A live Scene is required to inspect this Asset type.");
            }
            String current = projectConfig.getCurrentSceneName();
            scanWorld(world, current, targets);
            for (var acc : targets.values()) {
                acc.referencedInCurrentLoadedScene = acc.occurrenceCount > 0;
            }
            for (var context : openScenes) {
                if (context.world() != world) {
                    scanWorld(context.world(), context.sceneMeta().getName(), targets);
                }
            }
            scanSavedScenes(targets, openScenes.isEmpty() ? current : null);
            targets.forEach((asset, acc) -> reports.put(asset, acc.toReport()));
        }
        return reports;
    }

    /**
     * Cold, project-wide deletion proof. Tileset membership is deliberately not a reference.
     */
    public java.util.Map<Integer, String> tileRetentionReasons(java.util.Set<Integer> candidates,
                                                               Map<World, String> openWorlds) {
        java.util.Map<Integer, String> retained = new java.util.LinkedHashMap<>();
        if (candidates.isEmpty()) return retained;
        FileHandle root = resolveProjectDir();
        java.util.Set<String> scanned = new java.util.HashSet<>();
        for (String sceneName : projectConfig.getSceneNames()) {
            SceneMeta meta = projectConfig.getSceneMeta(sceneName);
            if (meta == null || meta.getFile() == null) {
                retainUnknown(candidates, retained, "Scene metadata is incomplete: " + sceneName);
                continue;
            }
            scanRetentionFile(root.child(StudioFs.DIR_SCENES).child(meta.getFile()), candidates, retained, scanned);
            scanRetentionJson(new com.badlogic.gdx.utils.Json().toJson(meta), candidates, retained,
                    "Scene availability: " + sceneName);
        }
        scanRetentionDirectory(root.child(StudioFs.DIR_GAME_OBJECTS), candidates, retained, scanned);
        scanRetentionDirectory(root.child("prefabs"), candidates, retained, scanned);
        // Other authored JSON resources (animations, HUD documents, properties and dependency declarations).
        scanAuthoredJson(root, root, candidates, retained, scanned);
        JsonValue catalog = new JsonReader().parse(assetMetaDatabase.toSnapshotJson());
        JsonValue assets = catalog.get("assets");
        for (JsonValue asset = assets.child; asset != null; asset = asset.next) {
            String type = asset.getString("type", "");
            if (!"tile".equalsIgnoreCase(type) && !"tileset".equalsIgnoreCase(type))
                collectRetentionReferences(asset, false, candidates, retained, "Asset dependency");
        }
        for (var entry : openWorlds.entrySet()) {
            World open = entry.getKey();
            String label = "Open unsaved document: " + entry.getValue();
            // The serializer sees subscribed entities and sparse cells. Live dense data is transient.
            visitTileIds(open, indexedEntities(open), false, id -> {
                if (candidates.contains(id)) {
                    retained.putIfAbsent(id, label);
                }
            });
            try {
                var manager = open.getSystem(com.artemis.managers.WorldSerializationManager.class);
                if (manager == null) throw new IllegalStateException("No World serializer");
                java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                manager.save(bytes, new com.artemis.io.SaveFileFormat(open.getAspectSubscriptionManager()
                        .get(Aspect.all()).getEntities()));
                scanRetentionJson(bytes.toString(java.nio.charset.StandardCharsets.UTF_8), candidates,
                        retained, label);
            } catch (RuntimeException failure) {
                retainUnknown(candidates, retained, "Cannot inspect " + label + ": " + failure.getMessage());
            }
        }
        for (HudScreenEditorDocument open : openHudDocuments) {
            try {
                scanRetentionJson(new com.badlogic.gdx.utils.Json().toJson(open.document()), candidates,
                        retained, "Open HUD document: " + open.screenId());
            } catch (RuntimeException failure) {
                retainUnknown(candidates, retained, "Cannot inspect an open HUD document");
            }
        }
        return retained;
    }

    private void scanAuthoredJson(FileHandle root, FileHandle directory, java.util.Set<Integer> ids,
                                  java.util.Map<Integer, String> retained, java.util.Set<String> scanned) {
        for (FileHandle file : retentionFiles(directory, ids, retained)) {
            if (file.isDirectory()) {
                String name = file.name();
                if (!name.equals("orig") && !name.equals("atlases") && !name.startsWith(".")
                        && !name.equals("runtime") && !name.equals("build")
                        && !name.equals(games.pixscape.studio.configuration.RuntimeExport.RUNTIME_DIR_NAME))
                    scanAuthoredJson(root, file, ids, retained, scanned);
            } else if (file.extension().equalsIgnoreCase("json")
                    && !file.equals(root.child(StudioFs.FILE_ASSETS_JSON))) {
                scanRetentionFile(file, ids, retained, scanned);
            }
        }
    }

    private void scanRetentionDirectory(FileHandle directory, java.util.Set<Integer> ids,
                                        java.util.Map<Integer, String> retained, java.util.Set<String> scanned) {
        if (!directory.exists()) return;
        for (FileHandle file : retentionFiles(directory, ids, retained)) {
            if (games.pixscape.studio.service.ProjectFileCleanupService.shouldSkipRuntimeExportFile(file)) continue;
            if (StudioFs.isImageFile(file.name())) continue;
            if (file.isDirectory()) scanRetentionDirectory(file, ids, retained, scanned);
            else scanRetentionFile(file, ids, retained, scanned);
        }
    }

    private FileHandle[] retentionFiles(FileHandle directory, java.util.Set<Integer> ids,
                                        java.util.Map<Integer, String> retained) {
        if (java.nio.file.Files.isSymbolicLink(directory.file().toPath())) {
            retainUnknown(ids, retained, "Cannot inspect linked authored directory: " + directory.name());
            return new FileHandle[0];
        }
        java.util.List<FileHandle> files = new java.util.ArrayList<>();
        try (var entries = java.nio.file.Files.newDirectoryStream(directory.file().toPath())) {
            for (var path : entries) files.add(new FileHandle(path.toFile()));
        } catch (java.io.IOException | RuntimeException failure) {
            retainUnknown(ids, retained, "Cannot inspect authored directory: " + directory.name());
        }
        return files.toArray(FileHandle[]::new);
    }

    private void scanRetentionFile(FileHandle file, java.util.Set<Integer> ids,
                                   java.util.Map<Integer, String> retained, java.util.Set<String> scanned) {
        if (!scanned.add(file.file().toPath().toAbsolutePath().normalize().toString())) return;
        if (!file.exists() || file.isDirectory()) {
            retainUnknown(ids, retained, "Missing authored resource: " + file.name());
            return;
        }
        try {
            scanRetentionJson(file.readString("UTF-8"), ids, retained, file.name());
        } catch (RuntimeException failure) {
            retainUnknown(ids, retained, "Cannot read authored resource: " + file.name());
        }
    }

    private void scanRetentionJson(String content, java.util.Set<Integer> ids,
                                   java.util.Map<Integer, String> retained, String label) {
        try {
            JsonValue root = new JsonReader().parse(content);
            if (!root.isObject() && !root.isArray()) throw new IllegalArgumentException("Invalid authored JSON root");
            collectRetentionReferences(root, false, ids, retained, label);
            verifyGameObjectReferences(root, false, ids, retained, label);
        } catch (RuntimeException failure) {
            retainUnknown(ids, retained, "Cannot inspect " + label + ": " + failure.getMessage());
        }
    }

    private void verifyGameObjectReferences(JsonValue node, boolean gameObjects, java.util.Set<Integer> ids,
                                            java.util.Map<Integer, String> retained, String label) {
        String name = node.name == null ? "" : node.name.toLowerCase(java.util.Locale.ROOT);
        gameObjects = name.equals("gameobjectids") || name.equals("runtimegameobjectids")
                || (gameObjects && node.name == null);
        if (node.isString() && (gameObjects || name.equals("gameobjectid")
                || (name.equals("assetid") && (node.asString().endsWith(".gameobject")
                || node.asString().startsWith("gameobjects/"))))) {
            String value = node.asString();
            if (!value.isBlank()) {
                try {
                    String id = games.pixscape.runtime.gameobject.GameObjectAssetId.normalize(value);
                    if (!resolveProjectDir().child(id).exists())
                        retainUnknown(ids, retained, "Missing Game Object dependency in " + label + ": " + id);
                } catch (RuntimeException failure) {
                    retainUnknown(ids, retained, "Cannot resolve Game Object dependency in " + label);
                }
            }
        }
        for (JsonValue child = node.child; child != null; child = child.next)
            verifyGameObjectReferences(child, gameObjects, ids, retained, label);
    }

    private static void retainUnknown(java.util.Set<Integer> ids, java.util.Map<Integer, String> retained,
                                      String reason) {
        for (int id : ids) retained.putIfAbsent(id, reason);
    }

    private static void collectRetentionReferences(JsonValue node, boolean reference,
                                                   java.util.Set<Integer> ids,
                                                   java.util.Map<Integer, String> retained, String label) {
        collectRetentionReferences(node, reference, false, ids, retained, label);
    }

    private static void collectRetentionReferences(JsonValue node, boolean reference, boolean uncertain,
                                                   java.util.Set<Integer> ids,
                                                   java.util.Map<Integer, String> retained, String label) {
        String name = node.name == null ? "" : node.name.toLowerCase(java.util.Locale.ROOT);
        reference |= name.contains("asset") || name.endsWith("tileid") || name.endsWith("tileids");
        uncertain |= name.equals("properties") || name.equals("customproperties");
        if (reference && node.isObject() && node.has("items")) {
            JsonValue items = node.get("items");
            int size = node.getInt("size", items.size);
            if (!items.isArray() || size < 0 || size > items.size) {
                retainUnknown(ids, retained, "Invalid asset reference bag in " + label);
                return;
            }
            int index = 0;
            for (JsonValue item = items.child; item != null && index < size; item = item.next, index++)
                collectRetentionReferences(item, true, uncertain, ids, retained, label);
            return;
        }
        if (node.isNumber() && (reference || uncertain) && ids.contains(node.asInt()))
            retained.putIfAbsent(node.asInt(), reference ? "Referenced by " + label
                    : "Cannot exclude a tile reference in authored properties: " + label);
        for (JsonValue child = node.child; child != null; child = child.next)
            collectRetentionReferences(child, reference, uncertain, ids, retained, label);
    }

    public static AssetUsageReport scanTileset(ProjectConfig cfg, AssetMetaDatabase assets, int tilesetId,
                                               Collection<SceneEditorContext> openScenes) {
        var tiles = collectTileAssetIdsForTileset(assets, tilesetId);
        requireUnusedByModels(cfg, assets, tiles);
        return scanProjectTiles(cfg, tiles, false, openScenes);
    }

    public static AssetUsageReport scanTileAnimation(ProjectConfig cfg, int animationId,
                                                     Collection<SceneEditorContext> openScenes) {
        return scanProjectTiles(cfg, IntSet.with(animationId), true, openScenes);
    }

    private static AssetUsageReport scanProjectTiles(ProjectConfig cfg, IntSet ids, boolean animation,
                                                     Collection<SceneEditorContext> openScenes) {
        UsageAccumulator acc = new UsageAccumulator();
        FileHandle scenesDir = StudioFs.requireScenesDir(cfg);
        for (String name : cfg.getSceneNames()) {
            SceneMeta meta = cfg.getSceneMeta(name);
            if (meta == null || meta.getFile() == null || meta.getFile().isBlank()) {
                throw new TileCatalogEditRejectedException("Scene '" + name + "' has no file name. "
                        + "Check the project configuration and try again.");
            }
            FileHandle file = scenesDir.child(meta.getFile());
            JsonValue scene = readSceneForTileUsage(file, name);
            try {
                scanSavedTiles(scene, name, ids, animation, acc);
            } catch (IllegalArgumentException invalid) {
                throw new TileCatalogEditRejectedException("Check scene '" + name + "' in " + file.path()
                        + " and try again.\n" + invalid.getMessage(), invalid);
            }
        }
        // An open tab and its last save can each contain references absent from the other.
        for (SceneEditorContext context : openScenes) {
            String name = context.sceneMeta().getName();
            var indexed = indexedEntities(context.world());
            if (scanWorldTiles(context.world(), indexed, ids, animation, acc, name)
                    && Objects.equals(name, cfg.getCurrentSceneName())) {
                acc.referencedInCurrentLoadedScene = true;
            }
        }
        return acc.toReport();
    }

    private static JsonValue readSceneForTileUsage(FileHandle file, String name) {
        try (var reader = Files.newBufferedReader(file.file().toPath())) {
            return new JsonReader().parse(reader);
        } catch (NoSuchFileException missing) {
            throw new TileCatalogEditRejectedException("Scene file missing for '" + name + "'. Restore "
                    + file.path() + " and try again.", missing);
        } catch (AccessDeniedException | SecurityException denied) {
            throw new TileCatalogEditRejectedException("Access denied for scene '" + name + "'. Check access to "
                    + file.path() + " and try again.", denied);
        } catch (IOException | SerializationException failure) {
            // JsonReader wraps errors raised while reading the stream as well as JSON syntax errors.
            Throwable detail = failure.getCause() instanceof IOException io ? io : failure;
            throw new TileCatalogEditRejectedException("Cannot read scene '" + name
                    + "' to check tile references. Check " + file.path() + " and try again.\n" + detail, failure);
        }
    }

    public static void requireUnusedByModels(ProjectConfig cfg, AssetMetaDatabase assets, IntSet selection) {
        var loader = new games.pixscape.runtime.gameobject.GameObjectAssetLoader();
        var checked = new java.util.HashSet<String>();
        for (String name : cfg.getSceneNames()) {
            var data = cfg.getSceneMeta(name).runtimeAvailability;
            if (data == null || data.gameObjectIds == null) {
                continue;
            }
            for (String id : data.gameObjectIds) {
                if (checked.add(id)) {
                    var model = loader.load(StudioFs.requireGameObjectFile(cfg, id));
                    java.util.function.IntConsumer check = asset -> {
                        if (selection.contains(asset)) {
                            throw new AssetDeletionRejectedException("Cannot delete asset "
                                    + assets.findById(asset).logicalPath() + " used by Game Object "
                                    + id + " available in scene " + name);
                        }
                    };
                    games.pixscape.studio.service.atlas.SceneAtlasInputService.collectModelAssets(model, check, check);
                }
            }
        }
    }

    private static IntArray indexedEntities(World world) {
        var indexed = new IntArray();
        var identities = IdentityRegistry.boundTo(world);
        if (identities != null) {
            identities.collectIndexedEntityIds(indexed);
        }
        return indexed;
    }

    private static void scanWorld(World world, String name, Map<AssetMeta, UsageAccumulator> targets) {
        if (name == null || name.isBlank()) {
            return;
        }
        var indexed = indexedEntities(world);
        targets.forEach((asset, acc) -> {
            int before = acc.occurrenceCount;
            switch (asset.type()) {
                case IMAGE -> count(world, indexed, AssetRefComponent.class, ref -> ref.assetId == asset.id(), acc);
                case ANIMATION -> count(world, indexed, AnimationComponent.class, animation ->
                        animation.animationAssetIds != null && animation.animationAssetIds.contains(asset.id()), acc);
                case PARTICLE -> count(world, indexed, ParticleEmitterComponent.class,
                        particle -> matchesParticleEffectPath(asset, particle.effectPath), acc);
                case TILE -> scanWorldTiles(world, indexed, IntSet.with(asset.id()), false, acc, name);
            }
            if (acc.occurrenceCount > before) {
                acc.addScene(name);
            }
        });
    }

    private static <C extends com.artemis.Component> void count(World world, IntArray indexed, Class<C> type,
                                                               java.util.function.Predicate<C> matches, UsageAccumulator acc) {
        visitComponents(world, indexed, type, component -> {
            if (matches.test(component)) {
                acc.occurrenceCount++;
            }
        });
    }

    private static <C extends com.artemis.Component> void visitComponents(World world, IntArray indexed,
                                                                         Class<C> type, Consumer<C> visit) {
        var mapper = world.getMapper(type);
        var subscription = world.getAspectSubscriptionManager().get(Aspect.all(type));
        var entities = subscription.getEntities();
        for (int i = 0; i < entities.size(); i++) {
            C component = mapper.getSafe(entities.get(i), null);
            if (component != null) {
                visit.accept(component);
            }
        }
        // Undo indexes restored entities immediately. An inactive tab may not publish them for many frames.
        var published = subscription.getActiveEntityIds();
        for (int i = 0; i < indexed.size; i++) {
            int entity = indexed.get(i);
            if (!published.get(entity)) {
                C component = mapper.getSafe(entity, null);
                if (component != null) {
                    visit.accept(component);
                }
            }
        }
    }

    private void scanSavedScenes(Map<AssetMeta, UsageAccumulator> targets, String skip) {
        var dir = resolveScenesDir();
        IntSet clips = targets.keySet().stream().anyMatch(asset -> asset.type() == AssetType.ANIMATION)
                ? new IntSet() : null;
        for (String name : projectConfig.getSceneNames()) {
            if (name == null || name.isBlank() || name.equals(skip)) {
                continue;
            }
            var scene = projectConfig.getSceneMeta(name);
            if (scene == null || scene.getFile() == null || scene.getFile().isBlank()) {
                if (clips != null) {
                    throw new AssetDeletionRejectedException("Cannot check animationAssetIds. Scene '" + name + "' has no file.");
                }
                continue;
            }
            FileHandle file = dir.child(scene.getFile());
            if (clips == null && !file.exists()) {
                continue;
            }
            try (var reader = Files.newBufferedReader(file.file().toPath())) {
                scanSaved(new JsonReader().parse(reader), name, targets, clips);
            } catch (IOException | SecurityException | SerializationException | SceneAssetIds.InvalidData failure) {
                String field = clips != null ? "animationAssetIds" : "asset references";
                throw new AssetDeletionRejectedException("Cannot check " + field + " in scene '" + name
                        + "'. " + failure.getMessage(), failure);
            }
        }
    }

    private void scanSkinHudDocuments(String skinId, UsageAccumulator acc) {
        if (skinId == null || skinId.isBlank()) return;
        FileHandle projectDir = resolveProjectDir();
        java.util.HashSet<String> openIds = new java.util.HashSet<>();
        for (HudScreenEditorDocument open : openHudDocuments) {
            openIds.add(open.screenId());
            if (sameProjectPath(projectDir, skinId, open.asset().skinId)) {
                acc.occurrenceCount++;
                acc.addDocument(open.screenId());
            }
        }
        FileHandle hudDir = projectDir
                .child(games.pixscape.runtime.hud.HudScreenAssetId.DIRECTORY);
        if (!hudDir.exists()) return;
        for (FileHandle assetFile : hudDir.list("." + HudScreenAsset.EXTENSION.substring(1))) {
            String documentLabel = assetFile.nameWithoutExtension();
            if (openIds.contains(documentLabel)) continue;
            try {
                JsonValue assetJson = new JsonReader().parse(assetFile);
                if (sameProjectPath(projectDir, skinId, assetJson.getString("skinId", null))) {
                    acc.occurrenceCount++;
                    acc.addDocument(documentLabel);
                }
            } catch (RuntimeException failure) {
                throw new IllegalStateException("Cannot verify Skin usage in HUD asset '"
                        + documentLabel + "'.", failure);
            }
        }
    }

    private static boolean sameProjectPath(FileHandle projectDir, String first, String second) {
        if (first == null || first.isBlank() || second == null || second.isBlank()) return false;
        return resolveProjectPath(projectDir, first).equals(resolveProjectPath(projectDir, second));
    }

    private static Path resolveProjectPath(FileHandle projectDir, String reference) {
        Path root = projectDir.file().toPath().toAbsolutePath().normalize();
        try {
            String systemPath = reference.trim()
                    .replace('\\', File.separatorChar)
                    .replace('/', File.separatorChar);
            Path relative = Path.of(systemPath);
            if (relative.isAbsolute() || relative.getRoot() != null) {
                throw new IllegalStateException("Skin reference must be project-relative: " + reference);
            }
            Path resolved = root.resolve(relative).normalize();
            if (!resolved.startsWith(root)) {
                throw new IllegalStateException("Skin reference escapes the Studio project directory: "
                        + reference);
            }
            return resolved;
        } catch (InvalidPathException failure) {
            throw new IllegalStateException("Skin reference is not a valid project path: "
                    + reference, failure);
        }
    }

    private void scanBitmapFontHudDocuments(int assetId, UsageAccumulator acc) {
        java.util.HashSet<String> openIds = new java.util.HashSet<>();
        for (HudScreenEditorDocument open : openHudDocuments) {
            openIds.add(open.screenId());
            scanBitmapFontDocument(assetId, open.screenId(), open.document(), acc);
        }
        FileHandle projectDir = resolveProjectDir();
        FileHandle hudDir = projectDir.child(games.pixscape.runtime.hud.HudScreenAssetId.DIRECTORY);
        if (!hudDir.exists()) return;
        for (FileHandle assetFile : hudDir.list("." + HudScreenAsset.EXTENSION.substring(1))) {
            String documentLabel = assetFile.nameWithoutExtension();
            try {
                JsonValue assetJson = new JsonReader().parse(assetFile);
                String documentId = assetJson.getString("documentId", null);
                if (documentId == null || documentId.isBlank()) {
                    throw new IllegalStateException("HUD asset has no documentId.");
                }
                if (openIds.contains(documentLabel)) continue;
                var document = new HudDocumentCodec().read(projectDir.child(documentId));
                scanBitmapFontDocument(assetId, documentLabel, document, acc);
            } catch (RuntimeException failure) {
                throw new IllegalStateException("Cannot verify bitmap-font usage in HUD document '"
                        + documentLabel + "'.", failure);
            }
        }
    }

    private static void scanBitmapFontDocument(int assetId, String documentName,
                                               games.pixscape.runtime.hud.document.HudDocumentV1 document,
                                               UsageAccumulator acc) {
        var validation = new HudDocumentValidator().validate(document);
        if (!validation.isValid()) {
            throw new IllegalStateException("Cannot verify bitmap-font usage in invalid HUD document '"
                    + documentName + "'.");
        }
        boolean found = false;
        for (HudNode node : validation.validatedDocument().nodeIndex().values()) {
            Integer fontAssetId = HudFontReferences.assetId(node);
            if (fontAssetId != null && fontAssetId == assetId) {
                acc.occurrenceCount++;
                found = true;
            }
            Integer tooltipFontAssetId = HudFontReferences.tooltipAssetId(node);
            if (tooltipFontAssetId != null && tooltipFontAssetId == assetId) {
                acc.occurrenceCount++;
                found = true;
            }
        }
        if (found) acc.addDocument(documentName);
    }

    private static void visitTileIds(World world, IntArray indexed, boolean animation, IntConsumer visit) {
        if (animation) {
            visitComponents(world, indexed, TiledAnimationComponent.class, ref -> visit.accept(ref.animationId));
        } else {
            visitComponents(world, indexed, AssetRefComponent.class, ref -> visit.accept(ref.assetId));
        }
        visitComponents(world, indexed, TiledLayerComponent.class, layer -> TiledLayerTileIds.forEach(layer, visit));
    }

    private static boolean scanWorldTiles(World world, IntArray indexed, IntSet ids, boolean animation,
                                          UsageAccumulator acc, String sceneName) {
        int before = acc.occurrenceCount;
        visitTileIds(world, indexed, animation, id -> {
            if (id > 0 && ids.contains(id)) {
                acc.occurrenceCount++;
            }
        });
        if (acc.occurrenceCount == before) {
            return false;
        }
        acc.addScene(sceneName);
        return true;
    }

    private static void scanSaved(JsonValue root, String name, Map<AssetMeta, UsageAccumulator> targets, IntSet clips) {
        boolean scanEntities = false;
        for (var entry : targets.entrySet()) {
            var asset = entry.getKey();
            if (asset.type() == AssetType.TILE) {
                scanSavedTiles(root, name, IntSet.with(asset.id()), false, entry.getValue());
            } else {
                scanEntities = true;
            }
        }
        if (!scanEntities) {
            return;
        }
        SceneAssetIds.forEachComponents(root, components -> {
            if (clips != null) {
                clips.clear();
                SceneAssetIds.forEachClip(components, name, clips::add);
            }
            var ref = components.get("AssetRefComponent");
            var particle = components.get("ParticleEmitterComponent");
            for (var entry : targets.entrySet()) {
                var asset = entry.getKey();
                boolean used = switch (asset.type()) {
                    case IMAGE -> ref != null && ref.getInt("assetId", -1) == asset.id();
                    case ANIMATION -> clips.contains(asset.id());
                    case PARTICLE -> particle != null && matchesParticleEffectPath(asset, particle.getString("effectPath", null));
                    default -> false;
                };
                if (used) {
                    var acc = entry.getValue();
                    acc.occurrenceCount++;
                    acc.addScene(name);
                }
            }
        });
    }

    private static void scanSavedTiles(JsonValue root, String sceneName, IntSet ids, boolean animation,
                                       UsageAccumulator acc) {
        int before = acc.occurrenceCount;
        TiledLayerTileIds.forEach(root, id -> {
            if (ids.contains(id)) {
                acc.occurrenceCount++;
            }
        }, components -> {
            // Animated objects carry both their base tile and a separate definition ID.
            var ref = components.get(animation ? "TiledAnimationComponent" : "AssetRefComponent");
            if (ref != null && ids.contains(ref.getInt(animation ? "animationId" : "assetId", -1))) {
                acc.occurrenceCount++;
            }
        });
        if (acc.occurrenceCount > before) {
            acc.addScene(sceneName);
        }
    }

    private static IntSet collectTileAssetIdsForTileset(AssetMetaDatabase assetMetaDatabase, int tilesetId) {
        IntSet ids = new IntSet();

        for (int i = 0; i < assetMetaDatabase.size(); i++) {
            AssetMeta meta = assetMetaDatabase.assetAt(i);
            if (!(meta instanceof TileAssetMeta tileMeta)) continue;
            if (tileMeta.tilesetId != tilesetId) continue;
            ids.add(tileMeta.id());
        }

        return ids;
    }

    private FileHandle resolveScenesDir() {
        FileHandle projectDir = resolveProjectDir();
        return projectDir.child(StudioFs.DIR_SCENES);
    }

    private FileHandle resolveProjectDir() {
        if (projectConfig.projectDirectoryPath != null && !projectConfig.projectDirectoryPath.isBlank()) {
            return new FileHandle(new File(projectConfig.projectDirectoryPath));
        }
        return StudioFs.requireStudioProjectDir(projectConfig);
    }

    private static boolean matchesParticleEffectPath(AssetMeta assetMeta, String effectPath) {
        if (assetMeta == null || assetMeta.sourceRelPath() == null || effectPath == null) {
            return false;
        }

        String source = normalizePath(assetMeta.sourceRelPath());
        String effect = normalizePath(effectPath);
        if (source.equals(effect)) {
            return true;
        }

        String prefix = StudioFs.DIR_ORIG_EFFECTS + "/";
        return source.startsWith(prefix)
                && source.substring(prefix.length()).equals(effect);
    }

    private static String normalizePath(String path) {
        return path != null ? path.trim().replace('\\', '/') : "";
    }

    private static final class UsageAccumulator {
        int occurrenceCount = 0;
        boolean referencedInCurrentLoadedScene = false;
        final Array<String> sceneNames = new Array<>();
        final Array<String> documentNames = new Array<>();

        void addScene(String sceneName) {
            if (sceneName == null || sceneName.isBlank()) return;
            if (!sceneNames.contains(sceneName, false)) {
                sceneNames.add(sceneName);
            }
        }

        void addDocument(String documentName) {
            if (documentName != null && !documentName.isBlank()
                    && !documentNames.contains(documentName, false)) documentNames.add(documentName);
        }

        AssetUsageReport toReport() {
            return new AssetUsageReport(
                    occurrenceCount > 0,
                    occurrenceCount,
                    sceneNames,
                    referencedInCurrentLoadedScene, documentNames
            );
        }
    }

    public record AssetUsageReport(boolean used, int occurrenceCount, Array<String> sceneNames,
                                   boolean referencedInCurrentLoadedScene,
                                   Array<String> documentNames) {
        public AssetUsageReport(boolean used,
                                int occurrenceCount,
                                Array<String> sceneNames,
                                boolean referencedInCurrentLoadedScene) {
            this(used, occurrenceCount, sceneNames, referencedInCurrentLoadedScene, new Array<>());
        }

        public AssetUsageReport(boolean used, int occurrenceCount, Array<String> sceneNames,
                                boolean referencedInCurrentLoadedScene,
                                Array<String> documentNames) {
            this.used = used;
            this.occurrenceCount = occurrenceCount;
            this.sceneNames = sceneNames != null ? new Array<>(sceneNames) : new Array<>();
            this.referencedInCurrentLoadedScene = referencedInCurrentLoadedScene;
            this.documentNames = documentNames != null ? new Array<>(documentNames) : new Array<>();
        }

        public static AssetUsageReport empty() {
            return new AssetUsageReport(false, 0, new Array<>(), false, new Array<>());
        }
    }
}
