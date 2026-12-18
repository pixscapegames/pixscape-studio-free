package games.pixscape.studio.ui.main;

import com.artemis.Aspect;
import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.kotcrab.vis.ui.widget.MenuItem;
import com.kotcrab.vis.ui.widget.file.StreamingFileChooserListener;
import games.pixscape.runtime.component.*;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.ui.importer.TmxImportUiSupport;
import games.pixscape.studio.ui.modal.StudioFileChooser;
import games.pixscape.studio.ui.widget.SimpleTextField;
import games.pixscape.studio.ui.importer.TmxImportDialog;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import static games.pixscape.studio.ui.main.SceneClipboardGlTest.*;
import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

public class TmxActiveLayerGlTest {
    @Test
    public void menuInsertsMapWithoutCreatingAScene() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("one"));
            open(studio, file);
            var service = studio.getSceneService();
            var docs = studio.getEditorDocumentManager();
            var a = studio.getSceneEditorContext();
            int original = studio.getCanvas().getEditorOps().createGameObject(50, 80);
            a.selectionService().selectOnly(original);
            studio.render();
            assertTrue(studio.getCanvas().getClipboardService().copySelection());
            service.createNewScene("B");
            var context = studio.getSceneEditorContext();
            var world = context.world();
            var key = docs.activeKey();
            var target = fixture(root, false);
            service.importTmxIntoLayer(service.captureTmxDestination(), TmxImportUiSupport.prepare(target).plan(), "First");
            awaitAtlas(studio);
            var prior = links(world);
            assertEquals(2, prior.size());
            var layer = context.layerService().addLayerTop("Destination");
            assertTrue(layer > 0);
            int host = context.layerService().getLayerEntity(layer);
            context.selectionService().setActivelayerId(host);
            int marker = studio.getCanvas().getEditorOps().createGameObject(10, 20);
            context.selectionService().selectOnly(marker);
            studio.render();
            int cursor = context.historyManager().getCursor();
            var map = fixture(root, true);
            var before = file.parent().child("scenes").list();
            var menu = (MenuItem) field(field(studio, "topMenuBar"), "importMenuItem");
            menu.getSubMenu().getChildren().peek().fire(new ChangeListener.ChangeEvent());
            var chooser = (StudioFileChooser) studio.getUiStage().getActors().peek();
            chooser.remove();
            ((StreamingFileChooserListener) field(chooser, "listener")).selected(map);
            var dialog = (TmxImportDialog) studio.getUiStage().getActors().peek();
            ((SimpleTextField) field(dialog, "mapNameField")).setText("Mixed");
            studio.getUiStage().act(1);
            studio.render();
            if (System.getProperty("tmx.capture") != null) {
                dialog.clearActions();
                dialog.getColor().a = 1;
                dialog.setVisible(true);
                studio.getUiStage().draw();
                var image = Pixmap.createFromFrameBuffer(0, 0, Gdx.graphics.getWidth(), Gdx.graphics.getHeight());
                PixmapIO.writePNG(new FileHandle(System.getProperty("tmx.capture")), image, -1, true);
                image.dispose();
            }
            var app = Gdx.app;
            var queue = new ConcurrentLinkedQueue<Runnable>();
            try {
                Gdx.app = (Application) Proxy.newProxyInstance(Application.class.getClassLoader(),
                        new Class<?>[]{Application.class}, (proxy, method, args) -> {
                            if (method.getName().equals("postRunnable")) {
                                queue.add((Runnable) args[0]);
                                return null;
                            }
                            return method.invoke(app, args);
                        });
                dialog.getButtonsTable().getChildren().first().fire(new ChangeListener.ChangeEvent());
                while (!queue.isEmpty()) {
                    queue.remove().run();
                }
            } finally {
                Gdx.app = app;
            }
            awaitAtlas(studio);
            assertEquals(2, ProjectConfig.getInstance().getSceneNames().size);
            assertEquals(2, docs.documents().size());
            assertEquals(before.length, file.parent().child("scenes").list().length);
            for (var scene : before) {
                assertTrue(scene.exists());
            }
            assertEquals(key, docs.activeKey());
            assertSame(context, studio.getSceneEditorContext());
            assertSame(world, context.world());
            assertTrue(context.isDirty());
            assertEquals(cursor + 1, context.historyManager().getCursor());
            assertEquals(host, context.selectionService().getActivelayerId());
            int imported = context.selectionService().getFirstSelectedEntityId();
            if (System.getProperty("tmx.capture") != null) {
                for (var actor : studio.getUiStage().getActors().toArray()) {
                    if (actor instanceof com.badlogic.gdx.scenes.scene2d.ui.Window) {
                        actor.remove();
                    }
                }
                studio.render();
                var image = Pixmap.createFromFrameBuffer(0, 0, Gdx.graphics.getWidth(), Gdx.graphics.getHeight());
                PixmapIO.writePNG(new FileHandle(System.getProperty("tmx.capture")).sibling("inserted.png"), image, -1, true);
                image.dispose();
            }
            assertEquals("Mixed", context.identityRegistry().getName(imported));
            assertEquals(layer, world.getMapper(EntityIndexComponent.class).get(imported).layerIndex);
            assertEquals(1, context.layerService().getTiledMapUIs(host).size);
            assertEquals(1, context.layerService().getTiledMapUIs(context.layerService().getLayerEntity(0)).size);
            var animation = world.getMapper(TiledAnimationComponent.class).get(only(world, TiledAnimationComponent.class));
            int def = animation.animationId;
            verifyMaps(world, prior, def, context.sceneIdentity());
            assertTrue(a.selectionService().isOnlySelected(original));
            assertTrue(studio.undoActiveDocument());
            studio.render();
            assertEquals(cursor, context.historyManager().getCursor());
            assertTrue(context.selectionService().isOnlySelected(marker));
            assertTrue(context.isDirty());
            assertEquals(prior, links(world));
            assertTrue(map.delete());
            assertTrue(studio.getCanvas().getClipboardService().paste());
            assertFalse(context.historyManager().canRedo());
            int copy = context.selectionService().getFirstSelectedEntityId();
            var transform = world.getMapper(TransformComponent.class).get(copy);
            assertEquals(50, transform.x, 0);
            assertEquals(80, transform.y, 0);
        });
    }

    @Test
    public void distinctMapsReuseExternalCollectionAndSlicedSheetAcrossFirstGids() throws Exception {
        withStudio(800, (studio, root) -> {
            for (boolean grid : new boolean[]{false, true}) {
                var dir = root.child(grid ? "grid" : "collection");
                dir.mkdirs();
                var file = project(studio, dir.child("project"));
                open(studio, file);
                var pixels = new Pixmap(32, 16, Pixmap.Format.RGBA8888);
                pixels.setColor(0x55ff55ff);
                pixels.fill();
                PixmapIO.writePNG(dir.child("tile.png"), pixels);
                PixmapIO.writePNG(dir.child("tile_n.png"), pixels);
                pixels.dispose();
                String animation = "<animation><frame tileid='0' duration='100'/><frame tileid='1' duration='200'/></animation>";
                String image = "<image source='tile.png' width='32' height='16'/>";
                String tileset = grid
                        ? "<tileset name='Shared' tilewidth='16' tileheight='16' tilecount='2' columns='2'>"
                            + image + "<tile id='0'>" + animation + "</tile></tileset>"
                        : "<tileset name='Shared' tilewidth='32' tileheight='16' tilecount='2' columns='0'>"
                            + "<tile id='0'>" + image + animation + "</tile><tile id='1'>" + image + "</tile></tileset>";
                var tsx = dir.child("shared.tsx");
                tsx.writeString(tileset, false);
                var first = map(dir, "one", 1, grid ? tileset : null);
                var second = map(dir, "two", 37, grid ? tileset : null);
                var service = studio.getSceneService();
                var context = studio.getSceneEditorContext();
                var data = context.sceneMeta().runtimeAvailability;
                var atlas = studio.getCanvas().getAtlasService();
                var tag = context.sceneIdentity();
                var db = service.getAssetMetaDatabase();
                long generation = atlas.currentPackGeneration();
                service.importTmxIntoLayer(service.captureTmxDestination(), TmxImportUiSupport.prepare(first).plan(), "One");
                awaitAtlas(studio);
                assertEquals(generation + 1, atlas.currentPackGeneration());
                var catalog = db.toSnapshotJson();
                var onDisk = fingerprints(file.parent());
                int revision = atlas.publicationRevision(tag);
                var colors = java.util.List.copyOf(data.tiledTileAssetIds);
                assertEquals(2, colors.size());
                assertEquals(1, data.tiledAnimationIds.size());
                assertTrue(data.spriteAssetIds.isEmpty());
                int def = data.tiledAnimationIds.getFirst();
                int original = context.selectionService().getFirstSelectedEntityId();
                var plan = TmxImportUiSupport.prepare(second).plan();
                service.importTmxIntoLayer(service.captureTmxDestination(), plan, "Two");
                awaitAtlas(studio);
                assertEquals(catalog, db.toSnapshotJson());
                assertEquals(colors, data.tiledTileAssetIds);
                assertEquals(java.util.List.of(def), data.tiledAnimationIds);
                assertEquals(generation + 1, atlas.currentPackGeneration());
                assertEquals(revision, atlas.publicationRevision(tag));
                assertEquals(onDisk, fingerprints(file.parent()));
                var world = context.world();
                var layers = world.getAspectSubscriptionManager().get(Aspect.all(TiledLayerComponent.class));
                assertEquals(2, layers.getEntities().size());
                for (int j = 0; j < layers.getEntities().size(); j++) {
                    var tiles = world.getMapper(TiledLayerComponent.class).get(layers.getEntities().get(j));
                    assertEquals(def, tiles.tileAssetIds.get(0));
                }
                studio.getCanvas().getEditorOps().deleteEntities(com.badlogic.gdx.utils.IntArray.with(original));
                studio.render();
                assertEquals(1, layers.getEntities().size());
                assertEquals(onDisk, fingerprints(file.parent()));
                assertEquals(colors, data.tiledTileAssetIds);
                assertEquals(java.util.List.of(def), data.tiledAnimationIds);
                assertEquals(catalog, db.toSnapshotJson());
                assertTrue(studio.undoActiveDocument());
                studio.render();
                assertEquals(2, layers.getEntities().size());
                assertTrue(second.delete());
                assertTrue(studio.undoActiveDocument());
                studio.render();
                assertEquals(onDisk, fingerprints(file.parent()));
                int restored = only(world, TiledMapComponent.class);
                assertTrue(context.selectionService().isOnlySelected(restored));
                assertEquals(colors, data.tiledTileAssetIds);
                assertEquals(java.util.List.of(def), data.tiledAnimationIds);
                assertEquals(catalog, db.toSnapshotJson());
                assertTrue(studio.getCanvas().getClipboardService().copySelection());
                assertTrue(studio.redoActiveDocument());
                awaitAtlas(studio);
                assertEquals(2, layers.getEntities().size());
                assertEquals(generation + 1, atlas.currentPackGeneration());
                assertEquals(revision, atlas.publicationRevision(tag));
                assertTrue(studio.undoActiveDocument());
                studio.render();
                assertTrue(studio.undoActiveDocument());
                studio.render();
                assertFalse(context.isDirty());
                assertTrue(data.tiledTileAssetIds.isEmpty());
                assertTrue(data.tiledAnimationIds.isEmpty());
                assertEquals(catalog, db.toSnapshotJson());
                assertTrue(studio.redoActiveDocument());
                awaitAtlas(studio);
                assertEquals(generation + 1, atlas.currentPackGeneration());
                assertEquals(revision, atlas.publicationRevision(tag));
                assertTrue(studio.undoActiveDocument());
                studio.render();
                data.tiledTileAssetIds.add(colors.getFirst());
                data.tiledAnimationIds.add(def);
                service.importTmxIntoLayer(service.captureTmxDestination(), plan, "Manual");
                awaitAtlas(studio);
                assertTrue(studio.undoActiveDocument());
                studio.render();
                assertEquals(java.util.List.of(colors.getFirst()), data.tiledTileAssetIds);
                assertEquals(java.util.List.of(def), data.tiledAnimationIds);
                service.unloadProjectToEmptyEditor();
            }
        });
    }

    @Test
    public void undoDuringPackInvalidatesTheGenerationAndRedoNeedsNoSource() throws Exception {
        withStudio(800, (studio, root) -> {
            open(studio, project(studio, root.child("one")));
            var service = studio.getSceneService();
            var owner = studio.getSceneEditorContext();
            var atlas = studio.getCanvas().getAtlasService();
            var file = fixture(root, true);
            var plan = TmxImportUiSupport.prepare(file).plan();
            service.importTmxIntoLayer(service.captureTmxDestination(), plan, "Source");
            studio.render();
            long pending = atlas.currentPackGeneration();
            assertTrue(atlas.ownsPendingPack(owner, pending));
            assertTrue(studio.undoActiveDocument());
            assertFalse(atlas.ownsPendingPack(owner, pending));
            assertTrue(file.delete());
            awaitAtlas(studio);
            var maps = owner.world().getAspectSubscriptionManager().get(Aspect.all(TiledMapComponent.class));
            assertEquals(0, maps.getEntities().size());
            assertTrue(owner.sceneMeta().runtimeAvailability.tiledTileAssetIds.isEmpty());
            assertTrue(studio.redoActiveDocument());
            awaitAtlas(studio);
            assertEquals(1, maps.getEntities().size());
            var original = owner.selectionService().getFirstSelectedEntityId();
            var links = links(owner.world());
            var catalog = service.getAssetMetaDatabase().toSnapshotJson();
            long generation = atlas.currentPackGeneration();
            service.importTmxIntoLayer(service.captureTmxDestination(), plan, "Source");
            awaitAtlas(studio);
            assertEquals(2, maps.getEntities().size());
            assertNotEquals(original, owner.selectionService().getFirstSelectedEntityId());
            assertEquals(generation, atlas.currentPackGeneration());
            assertTrue(studio.undoActiveDocument());
            studio.render();
            assertEquals(original, only(owner.world(), TiledMapComponent.class));
            assertEquals(links, links(owner.world()));
            service.createNewScene("Other");
            service.importTmxIntoLayer(service.captureTmxDestination(), plan, "Source");
            studio.render();
            assertEquals(catalog, service.getAssetMetaDatabase().toSnapshotJson());
            var other = studio.getSceneEditorContext();
            long otherPack = atlas.currentPackGeneration();
            assertTrue(atlas.ownsPendingPack(other, otherPack));
            service.unloadProjectToEmptyEditor();
            assertFalse(atlas.ownsPendingPack(other, otherPack));
        });
    }

    @Test
    public void lockedReplacedAndDetachedTargetsFailBeforeMutation() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("one"));
            open(studio, file);
            var service = studio.getSceneService();
            var docs = studio.getEditorDocumentManager();
            var first = docs.activeKey();
            var context = studio.getSceneEditorContext();
            var layer = context.layerService().addLayerTop("Top");
            int entity = context.layerService().getLayerEntity(layer);
            context.selectionService().setActivelayerId(entity);
            studio.render();
            var target = service.captureTmxDestination();
            var preparation = TmxImportUiSupport.prepare(fixture(root, true));
            var plan = preparation.plan();
            var before = fingerprints(file.parent());
            var invalid = map(root, "TMX1_TSX_absent", 1, null);
            assertNull(TmxImportUiSupport.prepare(invalid).plan());
            var cancel = new TmxImportDialog(preparation, "Test", "Top", name -> fail("Cancelled import"));
            cancel.show(studio.getUiStage());
            cancel.getButtonsTable().getChildren().peek().fire(new ChangeListener.ChangeEvent());
            for (int frame = 0; frame < 60 && cancel.getStage() != null; frame++) {
                studio.getUiStage().act(1f / 30f);
            }
            assertNull(cancel.getStage());
            assertEquals(before, fingerprints(file.parent()));
            var db = service.getAssetMetaDatabase();
            String catalog = db.toSnapshotJson();
            int cursor = context.historyManager().getCursor();
            context.selectionService().setActivelayerId(context.layerService().getLayerEntity(0));
            context.selectionService().setActivelayerId(entity);
            assertThrows(IllegalStateException.class, () -> service.importTmxIntoLayer(target, plan, "Changed"));
            var currentLayer = service.captureTmxDestination();
            context.layerService().setLayerLocked(entity, true);
            assertThrows(IllegalStateException.class, () -> service.importTmxIntoLayer(currentLayer, plan, "Locked"));
            context.layerService().setLayerLocked(entity, false);
            context.layerService().removeLayerCascade(layer);
            studio.render();
            int replacement = context.layerService().addLayerTop("Top");
            context.selectionService().setActivelayerId(context.layerService().getLayerEntity(replacement));
            studio.render();
            assertEquals(layer, replacement);
            assertThrows(IllegalStateException.class, () -> service.importTmxIntoLayer(currentLayer, plan, "Stale"));
            assertEquals(before, fingerprints(file.parent()));
            var stale = service.captureTmxDestination();
            service.createNewScene("B");
            assertThrows(IllegalStateException.class, () -> service.importTmxIntoLayer(stale, plan, "Other"));
            assertTrue(docs.activate(first));
            assertThrows(IllegalStateException.class, () -> service.importTmxIntoLayer(stale, plan, "Reattached"));
            assertEquals(cursor, context.historyManager().getCursor());
            assertEquals(catalog, db.toSnapshotJson());
            assertTrue(context.sceneMeta().runtimeAvailability.tiledTileAssetIds.isEmpty());
            assertTrue(file.parent().child("scenes/scene1.json").exists());
            var current = service.captureTmxDestination();
            service.unloadProjectToEmptyEditor();
            assertThrows(IllegalStateException.class, () -> service.importTmxIntoLayer(current, plan, "Closed"));
        });
    }

    private static Map<String, String> fingerprints(FileHandle project) throws Exception {
        var result = new TreeMap<String, String>();
        var root = project.file().toPath();
        var digest = MessageDigest.getInstance("SHA-256");
        try (var files = Files.walk(root)) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                result.put(root.relativize(file).toString(), HexFormat.of().formatHex(digest.digest(Files.readAllBytes(file))));
            }
        }
        return result;
    }

    private static FileHandle map(FileHandle dir, String name, int gid, String grid) {
        FileHandle map = dir.child(name + ".tmx");
        String tileset = grid == null ? "<tileset firstgid='" + gid + "' source='shared.tsx'/>"
                : grid.replace("<tileset ", "<tileset firstgid='" + gid + "' ");
        map.writeString("""
                <map orientation="orthogonal" width="1" height="1" tilewidth="16" tileheight="16">
                  %s
                  <layer name="Ground" width="1" height="1"><data encoding="csv">%d</data></layer>
                </map>
                """.formatted(tileset, gid), false);
        return map;
    }
}
