package games.pixscape.studio.service;

import com.artemis.World;
import com.artemis.WorldConfiguration;
import com.artemis.managers.WorldSerializationManager;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.Json;
import games.pixscape.runtime.helper.RuntimeFs;
import games.pixscape.runtime.loading.SceneLoader;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.TileAnimationProjectDefData;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.RuntimeExport;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.importer.tmx.TmxSceneImportRequest;
import games.pixscape.studio.importer.tmx.TmxSceneImportService;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.io.TileAnimationsIO;
import games.pixscape.studio.service.atlas.SceneAtlasInputService;
import games.pixscape.studio.service.atlas.SceneAtlasLoaderService;
import games.pixscape.studio.service.runtimeavailability.RuntimeAvailabilityService;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.List;

import static org.junit.Assert.*;

final class TileObjectProject {
    final FileHandle dir;
    final FileHandle output;
    final FileHandle runtime;
    final FileHandle definitions;
    final RuntimeAvailabilityService availability = new RuntimeAvailabilityService();
    ProjectConfig cfg = new ProjectConfig();
    AssetMetaDatabase assets = new AssetMetaDatabase();

    TileObjectProject(File root) throws IOException {
        dir = new FileHandle(root).child("studio");
        output = new FileHandle(root).child("export");
        runtime = output.child(RuntimeExport.RUNTIME_DIR_NAME);
        definitions = dir.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON);
        dir.child("scenes").mkdirs();
        dir.child("orig/tiles").mkdirs();
        cfg.projectTitle = cfg.projectFileName = "Audit";
        cfg.projectDirectoryPath = dir.path();
        cfg.exportRootPathDir = output.path();
        ProjectConfig.setInstance(cfg);
        assets.save(dir.child(StudioFs.FILE_ASSETS_JSON));
        int[] colors = {0xf02020, 0x20f020, 0x2020f0, 0xffffff, 0xffff00, 0x00ffff, 0xaaaaaa, 0xfc7000, 0xff00ff};
        StringBuilder tsx = new StringBuilder("""
                <tileset name="Audit" tilewidth="32" tileheight="32" tilecount="9" columns="0">
                """);
        for (int i = 0; i < colors.length; i++) {
            image("t" + i + ".png", colors[i]);
            tsx.append("<tile id='%d'><image width='32' height='32' source='t%d.png'/>".formatted(i, i));
            if (i == 3 || i == 6) {
                tsx.append("""
                        <animation><frame tileid="%d" duration="250"/><frame tileid="%d" duration="250"/></animation>
                        """.formatted(i + 1, i + 2));
            }
            tsx.append("</tile>");
        }
        dir.child("Audit.tsx").writeString(tsx.append("</tileset>").toString(), false);
    }

    void image(String name, int... colors) throws IOException {
        BufferedImage image = new BufferedImage(32 * colors.length, 32, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < image.getWidth(); x++) {
            for (int y = 0; y < 32; y++) {
                image.setRGB(x, y, colors[x / 32]);
            }
        }
        ImageIO.write(image, "png", dir.child(name).file());
    }

    void importMap(String name, String cells, String extraLayers, int... gids) {
        StringBuilder objects = new StringBuilder();
        for (int i = 0; i < gids.length; i++) {
            objects.append("""
                    <object id="%d" name="object%d" gid="%d" x="%d" y="64" width="32" height="32"/>
                    """.formatted(i + 1, i, gids[i], i * 32));
        }
        FileHandle map = dir.child(name + ".tmx");
        map.writeString("""
                <map orientation="orthogonal" width="4" height="3" tilewidth="32" tileheight="32">
                  <tileset firstgid="1" source="Audit.tsx"/>
                  %s
                  <layer id="1" name="Ground" width="4" height="3">
                    <data encoding="csv">%s,0,0,0,0,0,0,0,0,0</data>
                  </layer>
                  <objectgroup id="2" name="Objects">%s</objectgroup>
                </map>
                """.formatted(extraLayers, cells, objects), false);
        var result = new TmxSceneImportService(cfg, dir, assets).importScene(new TmxSceneImportRequest(map, name, true));
        assertTrue(result.diagnostics() + " " + result.failure(), result.imported());
    }

    SceneMeta scene() {
        return cfg.getCurrentSceneMeta();
    }

    TileAssetMeta tile(int local) {
        return (TileAssetMeta) assets.findByLogicalPath("tiles/Audit/" + local);
    }

    TileAnimationProjectDefData animation(int local) {
        for (var def : TileAnimationsIO.load(definitions).animations) {
            if (def.baseTileAssetId == tile(local).id()) {
                return def;
            }
        }
        throw new AssertionError(local);
    }

    void clearDeclarations() {
        var scene = scene();
        List.copyOf(availability.listSpriteAssetIds(scene)).forEach(id -> availability.removeSprite(scene, id));
        List.copyOf(availability.listTiledTileAssetIds(scene)).forEach(id -> availability.removeTiledTile(scene, id));
        List.copyOf(availability.listTiledAnimationIds(scene)).forEach(id -> availability.removeTiledAnimation(scene, id));
        assertTrue(scene.runtimeAvailability.spriteAssetIds.isEmpty());
        assertTrue(scene.runtimeAvailability.tiledTileAssetIds.isEmpty());
        assertTrue(scene.runtimeAvailability.tiledAnimationIds.isEmpty());
    }

    FileHandle sceneFile() {
        return dir.child("scenes").child(scene().getFile());
    }

    World openWorld() {
        World world = new World(new WorldConfiguration().setSystem(new WorldSerializationManager()));
        SceneLoader.loadScene(world, sceneFile(), false, scene());
        world.process();
        ResolvedSceneActivationPipeline.resolveTiledLayersForActivation(world, null, null, cfg.projectTitle, scene().getName());
        return world;
    }

    void saveAndRepack() {
        String expected = new Json().toJson(scene().runtimeAvailability);
        FileHandle file = StudioFs.requireStudioProjectFile(cfg);
        ProjectConfig.ProjectIO.saveProject(cfg, file);
        cfg = ProjectConfig.ProjectIO.loadProject(file);
        ProjectConfig.setInstance(cfg);
        assets = AssetMetaDatabase.load(dir.child(StudioFs.FILE_ASSETS_JSON));
        assertEquals(expected, new Json().toJson(scene().runtimeAvailability));
        World world = openWorld();
        try {
            var inputs = new SceneAtlasInputService();
            inputs.selectScene(cfg, world, scene(), assets, TileAnimationsIO.load(definitions));
            SceneAtlasLoaderService.packSceneAtlas(cfg, cfg.canonicalSceneTagCurrent(), dir, inputs);
        } finally {
            world.dispose();
        }
        export();
        assertEquals(expected, new Json().toJson(scene().runtimeAvailability));
    }

    void export() {
        RuntimeExport.exportRuntime(cfg, dir, output);
    }
}
