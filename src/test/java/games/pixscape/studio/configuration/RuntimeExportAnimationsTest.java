package games.pixscape.studio.configuration;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;
import games.pixscape.studio.asset.*;
import games.pixscape.studio.helper.InternalAssets;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.io.TileAnimationsIO;
import games.pixscape.runtime.helper.RuntimeFs;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class RuntimeExportAnimationsTest {

    static void publishWorld(Path studio, AssetMeta... assets) throws Exception {
        var pixel = new java.awt.image.BufferedImage(128, 96, java.awt.image.BufferedImage.TYPE_INT_RGB);
        for (var asset : assets) {
            int count = asset instanceof AnimationAssetMeta animation ? animation.frameCount : 1;
            for (int i = 0; i < count; i++) {
                String name = "test__a" + asset.id() + (asset instanceof AnimationAssetMeta ? "_" + i : "") + ".png";
                var path = studio.resolve(asset.sourceRelPath());
                if (asset instanceof AnimationAssetMeta) {
                    path = path.resolve(name);
                }
                Files.createDirectories(path.getParent());
                javax.imageio.ImageIO.write(pixel, "png", path.toFile());
            }
        }
    }

    @Test
    public void exportRuntimeWritesAnimationMetadataJsonMatchingRuntimeContract() throws Exception {
        Path studioDir = Files.createTempDirectory("pixscape-studio-export-animations-studio");
        Path userDir = Files.createTempDirectory("pixscape-studio-export-animations-user");

        ProjectConfig cfg = new ProjectConfig();
        cfg.projectTitle = "Animation Export";
        cfg.projectFileName = "animation-export";
        cfg.exportRootPathDir = userDir.toString();
        cfg.createSceneMeta("Main");

        Files.createDirectories(studioDir.resolve(StudioFs.DIR_SCENES));
        Files.writeString(studioDir.resolve(StudioFs.DIR_SCENES).resolve("scene1.json"), "{}", StandardCharsets.UTF_8);

        AssetMetaDatabase db = new AssetMetaDatabase();
        AssetMeta meta = db.registerIfAbsent(
                AssetType.ANIMATION,
                "animations/hero",
                "orig/animations/hero",
                AssetMeta.AssetScope.USER
        );
        AnimationAssetMeta animation = (AnimationAssetMeta) meta;
        animation.frameCount = 8;
        animation.fps = 10f;
        animation.currentClip = "run";
        animation.clips.put("idle", new AnimationClipMeta(0, 1));
        AnimationClipMeta run = new AnimationClipMeta(2, 7);
        run.flipX = true;
        run.anchorX = 0f;
        run.anchorY = 0f;
        animation.clips.put("run", run);
        db.save(new FileHandle(studioDir.resolve(StudioFs.FILE_ASSETS_JSON).toFile()));
        cfg.getCurrentSceneMeta().runtimeAvailability.animationAssetIds.add(animation.id());

        publishWorld(studioDir, animation);
        RuntimeExport.exportRuntime(cfg, new FileHandle(studioDir.toFile()), new FileHandle(userDir.toFile()));

        FileHandle out = new FileHandle(userDir.resolve(RuntimeExport.RUNTIME_DIR_NAME).resolve("animations.json").toFile());
        assertTrue(out.exists());

        JsonValue root = new JsonReader().parse(out);
        JsonValue exported = root.get("animations").get(0);
        assertEquals(animation.id(), exported.getInt("assetId"));
        assertEquals("hero", exported.getString("name"));
        assertEquals(10f, exported.getFloat("fps"), 0.0001f);
        assertEquals("run", exported.getString("currentClip"));
        assertEquals(8, exported.getInt("frameCount"));

        JsonValue clips = exported.get("clips");
        assertTrue(clips.isArray());
        assertEquals(2, clips.size);
        assertEquals("idle", clips.get(0).getString("name"));
        assertEquals(0, clips.get(0).getInt("start"));
        assertEquals(1, clips.get(0).getInt("end"));
        assertFalse(clips.get(0).getBoolean("flipX"));
        assertEquals("run", clips.get(1).getString("name"));
        assertEquals(2, clips.get(1).getInt("start"));
        assertEquals(7, clips.get(1).getInt("end"));
        assertTrue(clips.get(1).getBoolean("flipX"));
        var registry = new games.pixscape.runtime.service.AnimationRegistry();
        games.pixscape.runtime.loading.RuntimeProjectIO.loadAnimations(out.parent(), registry);
        var definition = registry.getByAssetId(animation.id());
        assertNull(definition.clip("idle").anchorX());
        assertNull(definition.clip("idle").anchorY());
        assertEquals(0f, definition.clip("run").anchorX(), 0f);
        assertEquals(0f, definition.clip("run").anchorY(), 0f);

        // A restart before publication must not replace the good delivery with a white-only atlas.
        var valid = out.parent().child("atlases/scene1.atlas").readBytes();
        var source = new FileHandle(studioDir.toFile());
        Files.delete(studioDir.resolve(animation.sourceRelPath()).resolve("test__a" + animation.id() + "_0.png"));
        source.child("atlases/scene1.repack-required").writeString("", false);
        var failure = assertThrows(RuntimeException.class, () -> RuntimeExport.exportRuntime(cfg, source,
                new FileHandle(userDir.toFile())));
        assertTrue(failure.getMessage(), failure.getMessage().contains("Main") && failure.getMessage().contains("animation ID"));
        assertArrayEquals(valid, out.parent().child("atlases/scene1.atlas").readBytes());
    }

    @Test
    public void exportRuntimeOmitsAnimationNotUsedBySceneOrRuntimeAvailability() throws Exception {
        Path studioDir = Files.createTempDirectory("pixscape-studio-export-unused-animation-studio");
        Path userDir = Files.createTempDirectory("pixscape-studio-export-unused-animation-user");

        ProjectConfig cfg = new ProjectConfig();
        cfg.projectTitle = "Unused Animation Export";
        cfg.projectFileName = "unused-animation-export";
        cfg.exportRootPathDir = userDir.toString();
        cfg.createSceneMeta("Main");

        Files.createDirectories(studioDir.resolve(StudioFs.DIR_SCENES));
        Files.writeString(studioDir.resolve(StudioFs.DIR_SCENES).resolve("scene1.json"), "{}", StandardCharsets.UTF_8);

        AssetMetaDatabase db = new AssetMetaDatabase();
        AnimationAssetMeta animation = (AnimationAssetMeta) db.registerIfAbsent(
                AssetType.ANIMATION,
                "animations/unused",
                "orig/animations/unused",
                AssetMeta.AssetScope.USER
        );
        animation.frameCount = 2;
        animation.clips.put("default", new AnimationClipMeta(0, 1));
        db.save(new FileHandle(studioDir.resolve(StudioFs.FILE_ASSETS_JSON).toFile()));

        RuntimeExport.exportRuntime(cfg, new FileHandle(studioDir.toFile()), new FileHandle(userDir.toFile()));

        FileHandle out = new FileHandle(userDir.resolve(RuntimeExport.RUNTIME_DIR_NAME).resolve("animations.json").toFile());
        assertEquals(0, new JsonReader().parse(out).get("animations").size);
    }

    @Test
    public void exportCollectsOnlyTheLogicalClipIdsOfSavedEntities() throws Exception {
        var studio = new FileHandle(Files.createTempDirectory("clip-ids").toFile());
        var output = new FileHandle(Files.createTempDirectory("clip-export").toFile());
        var cfg = new ProjectConfig();
        cfg.projectTitle = cfg.projectFileName = "Clips";
        cfg.projectDirectoryPath = studio.path();
        cfg.exportRootPathDir = output.path();
        cfg.createSceneMeta("Main");
        var db = new AssetMetaDatabase();
        var walk = (AnimationAssetMeta) db.registerIfAbsent(AssetType.ANIMATION, "animations/walk",
                "orig/animations/walk", AssetMeta.AssetScope.USER);
        walk.frameCount = 1;
        walk.fps = 10f;
        walk.currentClip = "default";
        walk.clips.put("default", new AnimationClipMeta(0, 0));
        db.save(studio.child(StudioFs.FILE_ASSETS_JSON));
        publishWorld(studio.file().toPath(), walk);
        var scene = studio.child("scenes/scene1.json");
        var animations = output.child(RuntimeExport.RUNTIME_DIR_NAME).child("animations.json");
        String graph = """
                {"entities":{"1":{"components":{"AnimationComponent":{"animationAssetIds":%s}}}}}
                """;
        scene.writeString(graph.formatted("{items:[" + walk.id() + "],size:0}"), false);
        RuntimeExport.exportRuntime(cfg, studio, output);
        assertEquals(0, new JsonReader().parse(animations).get("animations").size);
        for (String ids : new String[]{"[" + walk.id() + "]", "{items:[0," + walk.id() + ",999],size:2}"}) {
            scene.writeString(graph.formatted(ids), false);
            RuntimeExport.exportRuntime(cfg, studio, output);
            var exported = new JsonReader().parse(animations).get("animations");
            assertEquals(ids, 1, exported.size);
            assertEquals(walk.id(), exported.get(0).getInt("assetId"));
        }
        scene.writeString(graph.formatted("{items:[1],size:2}"), false);
        var invalid = assertThrows(IllegalArgumentException.class, () -> RuntimeExport.exportRuntime(cfg, studio, output));
        assertTrue(invalid.getMessage(), invalid.getMessage().contains("Main"));
        assertTrue(invalid.getMessage(), invalid.getMessage().contains("animationAssetIds"));
        assertEquals(1, new JsonReader().parse(animations).get("animations").size);
    }

    @Test(expected = IllegalArgumentException.class)
    public void exportRuntimeRejectsAnimationWithoutAuthoredClips() throws Exception {
        Path studioDir = Files.createTempDirectory("pixscape-studio-export-animation-default-studio");
        Path userDir = Files.createTempDirectory("pixscape-studio-export-animation-default-user");

        ProjectConfig cfg = new ProjectConfig();
        cfg.projectTitle = "Animation Default Export";
        cfg.projectFileName = "animation-default-export";
        cfg.exportRootPathDir = userDir.toString();
        cfg.createSceneMeta("Main");

        Files.createDirectories(studioDir.resolve(StudioFs.DIR_SCENES));
        Files.writeString(studioDir.resolve(StudioFs.DIR_SCENES).resolve("scene1.json"), "{}", StandardCharsets.UTF_8);

        AssetMetaDatabase db = new AssetMetaDatabase();
        AnimationAssetMeta animation = (AnimationAssetMeta) db.registerIfAbsent(
                AssetType.ANIMATION,
                "animations/slime",
                "orig/animations/slime",
                AssetMeta.AssetScope.USER
        );
        animation.frameCount = 3;
        db.save(new FileHandle(studioDir.resolve(StudioFs.FILE_ASSETS_JSON).toFile()));
        cfg.getCurrentSceneMeta().runtimeAvailability.animationAssetIds.add(animation.id());

        RuntimeExport.exportRuntime(cfg, new FileHandle(studioDir.toFile()), new FileHandle(userDir.toFile()));
    }

    @Test
    public void exportRuntimeWritesExpandedRuntimeAvailability() throws Exception {
        Path studioDir = Files.createTempDirectory("pixscape-studio-export-availability-studio");
        Path userDir = Files.createTempDirectory("pixscape-studio-export-availability-user");

        ProjectConfig cfg = new ProjectConfig();
        cfg.projectTitle = "Runtime Availability Export";
        cfg.projectFileName = "runtime-availability-export";
        cfg.exportRootPathDir = userDir.toString();
        cfg.createSceneMeta("Main");
        SceneMeta scene = cfg.getCurrentSceneMeta();
        scene.runtimeAvailability.particleEffectPaths.add("impact.p");
        scene.runtimeAvailability.gameObjectIds.add("gameobjects/enemy.gameobject");
        var gameObject = new games.pixscape.runtime.gameobject.GameObjectAsset();
        gameObject.rootSourceEntityId = 1;
        var root = new games.pixscape.runtime.gameobject.GameObjectAsset.GameObjectEntityData();
        root.sourceEntityId = 1;
        root.gameObject = new games.pixscape.runtime.gameobject.GameObjectAsset.GameObjectData();
        root.transform = new games.pixscape.runtime.gameobject.GameObjectAsset.TransformData();
        root.transform.scaleX = root.transform.scaleY = 1;
        gameObject.entities.add(root);
        var definition = new FileHandle(studioDir.resolve("gameobjects/enemy.gameobject").toFile());
        definition.parent().mkdirs();
        definition.writeString(new games.pixscape.runtime.gameobject.GameObjectAssetLoader().toJson(gameObject), false, "UTF-8");
        scene.runtimeAvailability.tiledAnimationIds.add(13);
        scene.ambientColorR = 0f;
        scene.ambientColorG = 0f;
        scene.ambientColorB = 0f;
        scene.ambientIntensity = 1f;

        Files.createDirectories(studioDir.resolve(StudioFs.DIR_SCENES));
        Files.writeString(studioDir.resolve(StudioFs.DIR_SCENES).resolve("scene1.json"), "{}", StandardCharsets.UTF_8);
        AssetMetaDatabase db = new AssetMetaDatabase();
        TilesetAssetMeta tileset = (TilesetAssetMeta) db.registerIfAbsent(
                AssetType.TILESET,
                "tiles/terrain",
                "orig/tiles/terrain.png",
                AssetMeta.AssetScope.USER
        );
        tileset.tileWidth = 32;
        tileset.tileHeight = 32;
        TileAssetMeta tile = (TileAssetMeta) db.registerIfAbsent(
                AssetType.TILE,
                "tiles/terrain/grass",
                "orig/tiles/terrain.png",
                AssetMeta.AssetScope.USER
        );
        tile.tilesetId = tileset.id();
        var image = db.registerIfAbsent(AssetType.IMAGE, "hero", "orig/hero.png", AssetMeta.AssetScope.USER);
        var walk = (AnimationAssetMeta) db.registerIfAbsent(AssetType.ANIMATION, "walk", "orig/walk", AssetMeta.AssetScope.USER);
        walk.frameCount = 2;
        walk.fps = 10f;
        walk.currentClip = "walk";
        walk.clips.put("walk", new AnimationClipMeta(0, 1));
        db.updateSourceRelPath(tile.id(), "orig/tiles/terrain__a" + tile.id() + ".png");
        db.updateSourceRelPath(image.id(), "orig/images/test__a" + image.id() + ".png");
        db.save(new FileHandle(studioDir.resolve(StudioFs.FILE_ASSETS_JSON).toFile()));
        scene.runtimeAvailability.spriteAssetIds.add(image.id());
        scene.runtimeAvailability.animationAssetIds.add(walk.id());
        scene.runtimeAvailability.tiledTileAssetIds.add(tile.id());
        var definitions = TileAnimationsIO.createEmpty();
        var declared = new TileAnimationProjectDefData();
        declared.id = 13;
        declared.name = "Grass";
        declared.frameAssetIds = new int[]{tile.id()};
        declared.frameDurationsMs = new int[]{250};
        definitions.animations.add(declared);
        TileAnimationsIO.save(definitions, new FileHandle(studioDir.resolve(RuntimeFs.FILE_TILE_ANIMATIONS_JSON).toFile()));
        publishWorld(studioDir, image, walk, tile);
        String spark = "test__a" + image.id() + ".png";
        RuntimeExportParticleLightingTest.effect(studioDir, "impact.p", spark);

        RuntimeExport.exportRuntime(cfg, new FileHandle(studioDir.toFile()), new FileHandle(userDir.toFile()));

        FileHandle out = new FileHandle(userDir.resolve(RuntimeExport.RUNTIME_DIR_NAME).resolve(RuntimeExport.PROJECT_JSON).toFile());
        JsonValue exportedScene = new JsonReader().parse(out)
                .get("scenes")
                .get("Main");
        JsonValue availability = exportedScene.get("runtimeAvailability");

        assertEquals(image.id(), availability.get("sprites").get(0).asInt());
        assertEquals(walk.id(), availability.get("animations").get(0).asInt());
        assertEquals("impact.p", availability.get("particles").get(0).asString());
        assertEquals("gameobjects/enemy.gameobject",
                availability.get("gameObjects").get(0).asString());
        assertFalse(availability.has("prefabs"));
        assertFalse(availability.has("prefabIds"));
        assertFalse(availability.has("runtimePrefabIds"));
        assertEquals(tile.id(), availability.get("tiledTiles").get(0).asInt());
        assertEquals(13, availability.get("tiledAnimations").get(0).asInt());
        assertFalse(exportedScene.has("mainCameraOffscreen"));
        assertEquals(0f, exportedScene.getFloat("ambientMulR"), 0.0001f);
        assertEquals(0f, exportedScene.getFloat("ambientMulG"), 0.0001f);
        assertEquals(0f, exportedScene.getFloat("ambientMulB"), 0.0001f);
        var valid = out.readBytes();
        scene.runtimeAvailability.animationAssetIds.add(999);
        var failure = assertThrows(RuntimeException.class, () -> RuntimeExport.exportRuntime(cfg,
                new FileHandle(studioDir.toFile()), new FileHandle(userDir.toFile())));
        assertTrue(failure.getMessage(), failure.getMessage().contains("Main") && failure.getMessage().contains("999"));
        assertArrayEquals(valid, out.readBytes());
    }

    @Test
    public void exportRuntimePreservesTiledSpatialFlagAndDefaults() throws Exception {
        Path studioDir = Files.createTempDirectory("pixscape-studio-export-tiled-spatial-studio");
        Path userDir = Files.createTempDirectory("pixscape-studio-export-tiled-spatial-user");

        ProjectConfig cfg = new ProjectConfig();
        cfg.projectTitle = "Tiled Spatial Export";
        cfg.projectFileName = "tiled-spatial-export";
        cfg.exportRootPathDir = userDir.toString();
        cfg.createSceneMeta("Main");

        Files.createDirectories(studioDir.resolve(StudioFs.DIR_SCENES));
        Files.writeString(studioDir.resolve(StudioFs.DIR_SCENES).resolve("scene1.json"), """
                {
                  "entities": {
                    "0": {
                      "components": {
                        "LayerComponent": {
                          "layerIndex": 0
                        },
                        "TiledLayerComponent": {
                          "mapWidthCells": 4,
                          "mapHeightCells": 4,
                          "spatialEnabled": true,
                          "defaultTileAltitude": 2.5,
                          "defaultTileHeight": 16
                        }
                      }
                    }
                  }
                }
                """, StandardCharsets.UTF_8);
        new AssetMetaDatabase().save(new FileHandle(studioDir.resolve(StudioFs.FILE_ASSETS_JSON).toFile()));

        RuntimeExport.exportRuntime(cfg, new FileHandle(studioDir.toFile()), new FileHandle(userDir.toFile()));

        FileHandle out = new FileHandle(userDir.resolve(RuntimeExport.RUNTIME_DIR_NAME)
                .resolve("scenes")
                .resolve("scene1.json")
                .toFile());
        JsonValue components = new JsonReader().parse(out)
                .get("entities")
                .get("0")
                .get("components");
        JsonValue layer = components.get("LayerComponent");
        JsonValue tiled = components.get("TiledLayerComponent");

        assertFalse(layer.has("spatialEnabled"));
        assertFalse(layer.has("type"));
        assertTrue(tiled.getBoolean("spatialEnabled", false));
        assertEquals(2.5f, tiled.getFloat("defaultTileAltitude", 0f), 0.0001f);
        assertEquals(16f, tiled.getFloat("defaultTileHeight", 0f), 0.0001f);
    }

    @Test
    public void exportRuntimePreservesSpatialBlocksComponentOnTiledLayers() throws Exception {
        Path studioDir = Files.createTempDirectory("pixscape-studio-export-spatial-blocks-studio");
        Path userDir = Files.createTempDirectory("pixscape-studio-export-spatial-blocks-user");

        ProjectConfig cfg = new ProjectConfig();
        cfg.projectTitle = "Spatial Blocks Export";
        cfg.projectFileName = "spatial-blocks-export";
        cfg.exportRootPathDir = userDir.toString();
        cfg.createSceneMeta("Main");

        Files.createDirectories(studioDir.resolve(StudioFs.DIR_SCENES));
        Files.writeString(studioDir.resolve(StudioFs.DIR_SCENES).resolve("scene1.json"), """
                {
                  "entities": {
                    "0": {
                      "components": {
                        "LayerComponent": {
                          "layerIndex": 0
                        },
                        "TiledLayerComponent": {
                          "mapWidthCells": 4,
                          "mapHeightCells": 4,
                          "spatialEnabled": true,
                          "defaultTileAltitude": 2,
                          "defaultTileHeight": 16
                        },
                        "SpatialBlocksComponent": {
                          "blocks": [
                            {
                              "id": 5,
                              "name": "North wall",
                              "enabled": true,
                              "x": 1,
                              "y": 2,
                              "width": 3,
                              "depth": 1,
                              "altitude": 4,
                              "height": 24,
                              "orientation": "TILE_CELL",
                              "actorOccluder": true,
                              "lightOccluder": false,
                              "shadowCaster": false,
                              "particleOccluder": false,
                              "linkedTileRefsAuthored": true,
                              "linkedTileRefs": [
                                { "gx": 1, "gy": 2, "tileAssetId": 101 },
                                { "gx": 2, "gy": 2, "tileAssetId": 102 }
                              ]
                            }
                          ]
                        }
                      }
                    }
                  }
                }
                """, StandardCharsets.UTF_8);
        new AssetMetaDatabase().save(new FileHandle(studioDir.resolve(StudioFs.FILE_ASSETS_JSON).toFile()));

        RuntimeExport.exportRuntime(cfg, new FileHandle(studioDir.toFile()), new FileHandle(userDir.toFile()));

        FileHandle out = new FileHandle(userDir.resolve(RuntimeExport.RUNTIME_DIR_NAME)
                .resolve("scenes")
                .resolve("scene1.json")
                .toFile());
        JsonValue block = new JsonReader().parse(out)
                .get("entities")
                .get("0")
                .get("components")
                .get("SpatialBlocksComponent")
                .get("blocks")
                .get(0);

        assertEquals(5, block.getInt("id"));
        assertEquals("North wall", block.getString("name"));
        assertEquals(1f, block.getFloat("x"), 0.0001f);
        assertEquals(2f, block.getFloat("y"), 0.0001f);
        assertNull(block.get(legacyAnchorField("Gx")));
        assertNull(block.get(legacyAnchorField("Gy")));
        assertEquals(3f, block.getFloat("width"), 0.0001f);
        assertEquals(1f, block.getFloat("depth"), 0.0001f);
        assertEquals(4f, block.getFloat("altitude"), 0.0001f);
        assertEquals(24f, block.getFloat("height"), 0.0001f);
        assertEquals("TILE_CELL", block.getString("orientation"));
        assertTrue(block.getBoolean("actorOccluder"));
        assertNull(block.get("physics" + "Collision"));
        assertTrue(block.getBoolean("linkedTileRefsAuthored"));
        assertEquals(2, block.get("linkedTileRefs").size);
        assertEquals(1, block.get("linkedTileRefs").get(0).getInt("gx"));
        assertEquals(2, block.get("linkedTileRefs").get(0).getInt("gy"));
        assertEquals(101, block.get("linkedTileRefs").get(0).getInt("tileAssetId"));
    }

    @Test
    public void exportRuntimeCopiesCoreRuntimeShaders() throws Exception {
        Path studioDir = Files.createTempDirectory("pixscape-studio-export-shaders-studio");
        Path userDir = Files.createTempDirectory("pixscape-studio-export-shaders-user");

        ProjectConfig cfg = new ProjectConfig();
        cfg.projectTitle = "Shader Export";
        cfg.projectFileName = "shader-export";
        cfg.exportRootPathDir = userDir.toString();
        cfg.createSceneMeta("Main");

        Files.createDirectories(studioDir.resolve(StudioFs.DIR_SCENES));
        Files.writeString(studioDir.resolve(StudioFs.DIR_SCENES).resolve("scene1.json"), "{}", StandardCharsets.UTF_8);
        new AssetMetaDatabase().save(new FileHandle(studioDir.resolve(StudioFs.FILE_ASSETS_JSON).toFile()));

        RuntimeExport.exportRuntime(cfg, new FileHandle(studioDir.toFile()), new FileHandle(userDir.toFile()));

        Path shaders = userDir.resolve(RuntimeExport.RUNTIME_DIR_NAME).resolve("shaders");
        assertTrue(Files.isRegularFile(shaders.resolve("core/es3-webgl2/texture-array.vert")));
        assertTrue(Files.isRegularFile(shaders.resolve("core/es3-webgl2/texture-array.frag")));
        assertTrue(Files.isRegularFile(shaders.resolve("includes/pixscape_common.glsl")));
    }

    @Test
    public void exportRuntimeDoesNotCopyAtlasInputWhitePixelSource() throws Exception {
        Path studioDir = Files.createTempDirectory("pixscape-studio-export-white-pixel-studio");
        Path userDir = Files.createTempDirectory("pixscape-studio-export-white-pixel-user");

        ProjectConfig cfg = new ProjectConfig();
        cfg.projectTitle = "White Pixel Export";
        cfg.projectFileName = "white-pixel-export";
        cfg.exportRootPathDir = userDir.toString();
        cfg.createSceneMeta("Main");

        Files.createDirectories(studioDir.resolve(StudioFs.DIR_SCENES));
        Files.writeString(studioDir.resolve(StudioFs.DIR_SCENES).resolve("scene1.json"), "{}", StandardCharsets.UTF_8);
        new AssetMetaDatabase().save(new FileHandle(studioDir.resolve(StudioFs.FILE_ASSETS_JSON).toFile()));

        Path inputWhitePixel = studioDir
                .resolve(StudioFs.DIR_ATLASES)
                .resolve("input")
                .resolve("scene1")
                .resolve("__pixscape_internal__")
                .resolve(InternalAssets.WHITE_PIXEL_FILE);
        Files.createDirectories(inputWhitePixel.getParent());
        Files.write(inputWhitePixel, new byte[]{1, 2, 3});
        Files.writeString(studioDir.resolve(StudioFs.DIR_ATLASES).resolve("scene1.atlas"), "", StandardCharsets.UTF_8);

        RuntimeExport.exportRuntime(cfg, new FileHandle(studioDir.toFile()), new FileHandle(userDir.toFile()));

        Path runtimeAtlasDir = userDir.resolve(RuntimeExport.RUNTIME_DIR_NAME).resolve("atlases");
        assertFalse(Files.exists(runtimeAtlasDir.resolve("input")));
        assertFalse(Files.exists(runtimeAtlasDir.resolve("input")
                .resolve("scene1")
                .resolve("__pixscape_internal__")
                .resolve(InternalAssets.WHITE_PIXEL_FILE)));
        assertTrue(Files.isRegularFile(runtimeAtlasDir.resolve("scene1.atlas")));
    }

    @Test
    public void exportRuntimeStripsStudioOnlyAndCompiledComponentsFromScenes() throws Exception {
        Path studioDir = Files.createTempDirectory("pixscape-studio-export-tiled-object-metadata-studio");
        Path userDir = Files.createTempDirectory("pixscape-studio-export-tiled-object-metadata-user");
        ProjectConfig cfg = new ProjectConfig();
        cfg.projectTitle = "Tiled Object Metadata Export";
        cfg.projectFileName = "tiled-object-metadata-export";
        cfg.exportRootPathDir = userDir.toString();
        cfg.createSceneMeta("Main");

        Files.createDirectories(studioDir.resolve(StudioFs.DIR_SCENES));
        String scene = "{" +
                "\"componentIdentifiers\":{" +
                "\"games.pixscape.studio.component.EntityMetaComponent\":\"EntityMetaComponent\"," +
                "\"games.pixscape.runtime.component.TransformComponent\":\"TransformComponent\"," +
                "\"games.pixscape.runtime.component.PolygonComponent\":\"PolygonComponent\"," +
                "\"games.pixscape.runtime.component.PolylineComponent\":\"PolylineComponent\"," +
                "\"games.pixscape.runtime.component.physics.PhysicsRuntimeBodyComponent\":\"PhysicsRuntimeBodyComponent\"," +
                "\"games.pixscape.runtime.component.physics.PhysicsRuntimeJointComponent\":\"PhysicsRuntimeJointComponent\"," +
                "\"games.pixscape.runtime.component.physics.PhysicsCompiledFixturesComponent\":\"PhysicsCompiledFixturesComponent\"," +
                "\"games.pixscape.runtime.component.spatial.SpatialFootprintComponent\":\"SpatialFootprintComponent\"}," +
                "\"entities\":{\"0\":{\"archetype\":1,\"components\":{" +
                "\"EntityMetaComponent\":{\"kind\":\"SPRITE\"}," +
                "\"TransformComponent\":{\"x\":10,\"y\":20}," +
                "\"PolygonComponent\":{\"vertices\":[0,0,1,0,0,1]}," +
                "\"PolylineComponent\":{\"vertices\":[0,0,1,1]}," +
                "\"PhysicsRuntimeBodyComponent\":{}," +
                "\"PhysicsRuntimeJointComponent\":{}," +
                "\"PhysicsCompiledFixturesComponent\":{}," +
                "\"SpatialFootprintComponent\":{}}}}," +
                "\"archetypes\":{\"1\":[\"EntityMetaComponent\",\"TransformComponent\",\"PolygonComponent\",\"PolylineComponent\",\"PhysicsRuntimeBodyComponent\",\"PhysicsRuntimeJointComponent\",\"PhysicsCompiledFixturesComponent\",\"SpatialFootprintComponent\"]}}";
        Files.writeString(studioDir.resolve(StudioFs.DIR_SCENES).resolve("scene1.json"), scene,
                StandardCharsets.UTF_8);
        new AssetMetaDatabase().save(new FileHandle(studioDir.resolve(StudioFs.FILE_ASSETS_JSON).toFile()));

        RuntimeExport.exportRuntime(cfg, new FileHandle(studioDir.toFile()), new FileHandle(userDir.toFile()));

        String exported = Files.readString(userDir.resolve(RuntimeExport.RUNTIME_DIR_NAME)
                .resolve(StudioFs.DIR_SCENES).resolve("scene1.json"), StandardCharsets.UTF_8);
        assertFalse(exported.contains("EntityMetaComponent"));
        assertTrue(exported.contains("TransformComponent"));
        assertTrue(exported.contains("PolygonComponent"));
        assertTrue(exported.contains("PolylineComponent"));
        assertFalse(exported.contains("PhysicsRuntimeBodyComponent"));
        assertFalse(exported.contains("PhysicsRuntimeJointComponent"));
        assertFalse(exported.contains("PhysicsCompiledFixturesComponent"));
        assertTrue(exported.contains("SpatialFootprintComponent"));
    }

    private static String legacyAnchorField(String axis) {
        return "anchor" + axis;
    }
}
