package games.pixscape.studio.service;

import com.artemis.Aspect;
import com.artemis.World;
import com.artemis.WorldConfiguration;
import com.artemis.managers.WorldSerializationManager;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.Json;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.TiledAnimationComponent;
import games.pixscape.runtime.helper.RuntimeFs;
import games.pixscape.runtime.loading.SceneLoader;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.TileAnimationProjectDefData;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.RuntimeExport;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.history.commands.DeleteEntitiesCommandFactory;
import games.pixscape.studio.importer.tmx.TmxSceneImportRequest;
import games.pixscape.studio.importer.tmx.TmxSceneImportService;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.io.TileAnimationsIO;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.asset.AssetUsageScanner;
import games.pixscape.studio.service.atlas.SceneAtlasInputService;
import games.pixscape.studio.service.atlas.SceneAtlasLoaderService;
import games.pixscape.studio.service.runtimeavailability.RuntimeAvailabilityService;
import games.pixscape.studio.ui.main.StudioApplicationAdapter;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.List;

import static org.junit.Assert.*;

public final class TileObjectProject {
    final FileHandle dir;
    final FileHandle output;
    final FileHandle runtime;
    final FileHandle definitions;
    final RuntimeAvailabilityService availability = new RuntimeAvailabilityService();
    ProjectConfig cfg = new ProjectConfig();
    AssetMetaDatabase assets = new AssetMetaDatabase();

    TileObjectProject(File root) throws IOException {
        this(root, true);
    }

    private TileObjectProject(File root, boolean includeAnimations) throws IOException {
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
            if (includeAnimations && (i == 3 || i == 6)) {
                tsx.append("""
                        <animation><frame tileid="%d" duration="250"/><frame tileid="%d" duration="250"/></animation>
                        """.formatted(i + 1, i + 2));
            }
            tsx.append("</tile>");
        }
        dir.child("Audit.tsx").writeString(tsx.append("</tileset>").toString(), false);
    }

    public static void verifyObjectRemoval(File root, StudioApplicationAdapter app, boolean animated) throws Exception {
        // A static object must be the sole reason to retain its tileset.
        var p = new TileObjectProject(root, animated);
        p.importMap("Objects", "0,0,0", "", animated ? 4 : 2);
        p.clearDeclarations();
        var project = StudioFs.requireStudioProjectFile(p.cfg);
        ProjectConfig.ProjectIO.saveProject(p.cfg, project);
        var service = app.getSceneService();
        service.tryOpenProject(project, "objects").ifPresent(error -> { throw new AssertionError(error.cause()); });
        var documents = app.getEditorDocumentManager();
        var tile = p.tile(animated ? 3 : 1);
        var source = p.dir.child(tile.sourceRelPath());
        var catalog = p.dir.child(StudioFs.FILE_ASSETS_JSON);
        var image = source.readBytes();
        var assets = catalog.readBytes();
        var saved = project.readBytes();
        var definitions = TileAnimationsIO.load(p.definitions);
        assertEquals(animated ? 2 : 0, definitions.animations.size);
        int animation = animated ? p.animation(3).id : -1;
        String dependency = animated ? p.animation(3).name : "Audit";
        Runnable remove = animated ? () -> service.deleteTileAnimation(animation)
                : () -> service.deleteTilesetDirectory("Audit");

        documents.closeNow(documents.activeDocument().key());
        assertNull(app.getMostRecentSceneEditorContext());
        var failure = assertThrows(IllegalStateException.class, remove::run);
        assertTrue(failure.getMessage(), failure.getMessage().contains("Objects"));
        assertTrue(failure.getMessage(), failure.getMessage().contains(dependency));
        assertArrayEquals(image, source.readBytes());
        assertArrayEquals(assets, catalog.readBytes());
        assertArrayEquals(saved, project.readBytes());
        assertNotNull(AssetMetaDatabase.load(catalog).findById(tile.id()));
        assertEquals(definitions.animations.size, TileAnimationsIO.load(p.definitions).animations.size);
        if (animated) {
            assertEquals(animation, p.animation(3).id);
        }
        var reopened = ProjectConfig.ProjectIO.loadProject(project).getSceneMeta("Objects");
        assertTrue(reopened.runtimeAvailability.tiledAnimationIds.isEmpty());
        assertTrue(reopened.runtimeAvailability.tiledTileAssetIds.isEmpty());

        // Save the deletion, then undo it so only the inactive tab retains the object.
        service.tryOpenProject(project, "objects").ifPresent(error -> { throw new AssertionError(error.cause()); });
        verifyRestoredUsage(app, tile, animation, dependency, remove);
    }

    public static void verifyRestoredUsage(StudioApplicationAdapter app, AssetMeta asset, int animation,
                                           String dependency, Runnable remove) {
        var service = app.getSceneService();
        var documents = app.getEditorDocumentManager();
        var first = documents.activeDocument().key();
        var owner = app.getCanvas().getAttachedSceneContext();
        var world = owner.world();
        var cfg = ProjectConfig.getInstance();
        var root = StudioFs.requireStudioProjectDir(cfg);
        var source = root.child(asset.sourceRelPath());
        var catalog = root.child(StudioFs.FILE_ASSETS_JSON);
        var definitions = root.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON);
        var refs = world.getAspectSubscriptionManager().get(Aspect.all(AssetRefComponent.class));
        var watched = animation > 0
                ? world.getAspectSubscriptionManager().get(Aspect.all(TiledAnimationComponent.class)) : refs;
        assertEquals(1, watched.getEntities().size());
        assertEquals(1, refs.getEntities().size());
        int object = refs.getEntities().get(0);
        int stable = owner.identityRegistry().getStableId(object);
        assertEquals(object, owner.identityRegistry().findByStableId(stable));
        service.createNewScene("Other");
        var second = documents.activeDocument().key();
        var other = app.getCanvas().getAttachedSceneContext();
        assertTrue(documents.activate(first));
        var history = owner.historyManager();
        history.execute(DeleteEntitiesCommandFactory.create(world, history.historyIds(),
                IntArray.with(object), null));
        world.process();
        assertEquals(0, refs.getEntities().size());
        assertEquals(0, watched.getEntities().size());
        service.saveProjectAndCurrentScene();

        var assets = service.getAssetMetaDatabase();
        var scanner = new AssetUsageScanner(other.world(), cfg, assets);
        java.util.function.Function<List<SceneEditorContext>, AssetUsageScanner.AssetUsageReport> usage =
                scenes -> animation > 0 ? AssetUsageScanner.scanTileAnimation(cfg, animation, scenes)
                        : asset instanceof TileAssetMeta tile
                        ? AssetUsageScanner.scanTileset(cfg, assets, tile.tilesetId, scenes)
                        : scanner.scanAssets(List.of(asset), scenes).get(asset);
        assertFalse(usage.apply(List.of(other)).used());
        var image = source.readBytes();
        var catalogBytes = catalog.readBytes();
        var project = service.getStudioProjectFile();
        var saved = project.readBytes();
        var scene = root.child("scenes").child(owner.sceneMeta().getFile());
        var graph = scene.readBytes();
        var before = definitions.exists() ? definitions.readBytes() : null;
        long frames = owner.processedFrameCount();
        assertTrue(app.undoActiveDocument());
        assertTrue(documents.activate(second));
        assertFalse(owner.isActive());
        assertTrue(owner.isDirty());
        assertSame(other, app.getCanvas().getAttachedSceneContext());
        assertEquals(frames, owner.processedFrameCount());
        int restored = owner.identityRegistry().findByStableId(stable);
        assertTrue(restored >= 0);
        assertEquals(asset.id(), world.getMapper(AssetRefComponent.class).get(restored).assetId);
        if (animation > 0) {
            assertEquals(animation, world.getMapper(TiledAnimationComponent.class).get(restored).animationId);
        }
        assertFalse(watched.getActiveEntityIds().get(restored));
        var revision = history.getMutationRevision();
        for (boolean published : new boolean[]{false, true}) {
            if (published) {
                assertTrue(documents.activate(first));
                world.process();
                assertEquals(1, refs.getEntities().size());
                assertTrue(watched.getActiveEntityIds().get(restored));
                assertTrue(documents.activate(second));
            }
            var refusal = assertThrows(IllegalStateException.class, remove::run);
            assertTrue(refusal.getMessage(), refusal.getMessage().contains(owner.sceneMeta().getName()));
            assertTrue(refusal.getMessage(), refusal.getMessage().contains(dependency));
            if (!(asset instanceof TileAssetMeta)) {
                assertTrue(refusal instanceof AssetUsageScanner.AssetDeletionRejectedException);
            }
            if (!published) {
                assertEquals(frames, owner.processedFrameCount());
                assertFalse(watched.getActiveEntityIds().get(restored));
            }
            assertEquals(1, usage.apply(List.of(other, owner)).occurrenceCount());
            assertArrayEquals(image, source.readBytes());
            assertArrayEquals(catalogBytes, catalog.readBytes());
            assertArrayEquals(saved, project.readBytes());
            assertArrayEquals(graph, scene.readBytes());
            if (before != null) {
                assertArrayEquals(before, definitions.readBytes());
            } else {
                assertFalse(definitions.exists());
            }
            assertTrue(owner.isDirty());
            assertTrue(history.canRedo());
            assertEquals(revision, history.getMutationRevision());
        }
        assertTrue(documents.activate(first));
        int returned = owner.identityRegistry().findByStableId(stable);
        assertEquals(asset.id(), world.getMapper(AssetRefComponent.class).get(returned).assetId);
        assertTrue(app.redoActiveDocument());
        world.process();
        assertEquals(-1, owner.identityRegistry().findByStableId(stable));
        assertEquals(0, watched.getEntities().size());
        service.saveProjectAndCurrentScene();
        assertTrue(documents.activate(second));
        remove.run();
        if (animation > 0) {
            assertNull(service.findTileAnimationProjectDef(animation));
            assertEquals(1, TileAnimationsIO.load(definitions).animations.size);
            assertArrayEquals(image, source.readBytes());
        } else {
            assertFalse(source.exists());
            assertNull(AssetMetaDatabase.load(catalog).findById(asset.id()));
        }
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
