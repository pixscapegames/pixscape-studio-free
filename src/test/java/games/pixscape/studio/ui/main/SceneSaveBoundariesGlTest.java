package games.pixscape.studio.ui.main;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.Net;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.hud.document.HudChild;
import games.pixscape.runtime.hud.document.HudDocumentV1;
import games.pixscape.runtime.hud.document.HudFreePlacement;
import games.pixscape.runtime.hud.document.HudNode;
import games.pixscape.runtime.hud.document.HudNodeKind;
import games.pixscape.studio.ui.hud.HudInspectorView;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.service.atlas.AsyncAtlasRepackCoordinator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import games.pixscape.studio.history.commands.ReplaceSpriteTextureCommand;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.Group;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.ui.Button;
import com.badlogic.gdx.scenes.scene2d.ui.Label;
import com.badlogic.gdx.scenes.scene2d.ui.Window;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.badlogic.gdx.utils.JsonReader;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.RuntimeDelivery;
import games.pixscape.studio.document.ActiveDocumentCommandRouter;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.commands.EditTransformCommand;
import games.pixscape.studio.history.commands.TransformOp;
import games.pixscape.studio.service.hud.SceneHudAssociationService;
import games.pixscape.studio.ui.asset.AssetNode;
import games.pixscape.studio.ui.preview.HtmlPreviewLauncher;
import games.pixscape.studio.ui.preview.PreviewTarget;
import games.pixscape.studio.ui.widget.SimpleFloatField;
import games.pixscape.studio.ui.widget.SimpleTextField;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

public class SceneSaveBoundariesGlTest {
    @Test
    public void saveAsRejectsTheOriginalAndThePersonalDeliveryAndChecksTheCopyBeforeSwitching() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var active = (SceneEditorDocument) studio.getEditorDocumentManager().activeDocument();
            var service = studio.getSceneService();
            translate(active, 279);
            var cfg = ProjectConfig.getInstance();
            var personal = root.child("personal");
            cfg.exportRootPathDir = personal.path();
            var original = contents(file.parent());
            assertThrows(RuntimeException.class, () -> service.saveProjectAs(file.sibling("other.json")));
            assertThrows(RuntimeException.class, () -> service.saveProjectAs(
                personal.child("pixscape-project/new/other.json")));
            assertFalse(personal.exists());
            assertEquals(original, contents(file.parent()));
            var missing = file.parent().child("scenes/scene1.json");
            assertTrue(missing.delete());
            var incomplete = contents(file.parent());
            assertThrows(RuntimeException.class, () -> service.saveProjectAs(root.child("broken/other.json")));
            assertEquals(incomplete, contents(file.parent()));
            assertSame(cfg, ProjectConfig.getInstance());
            assertSame(active, studio.getEditorDocumentManager().activeDocument());
            assertTrue(active.isDirty());
            assertTrue(active.context().historyManager().canUndo());
            active.context().historyManager().undo();
            assertEquals(202, transform(active).x, 0);
        });
    }

    @Test
    public void projectDecisionsDoNotCommitAnotherOpenScenesMetadata() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var service = studio.getSceneService();
            var docs = studio.getEditorDocumentManager();
            var b = (SceneEditorDocument) docs.activeDocument();
            var meta = b.context().sceneMeta();
            meta.description = "abandoned";
            meta.nextEntityStableId += 50;
            b.context().markExplicitSaveRequired();
            service.createNewScene("C");
            var saved = ProjectConfig.ProjectIO.loadProject(file);
            assertEquals("second", saved.getSceneMeta("B").description);
            assertEquals(meta.nextEntityStableId, saved.getSceneMeta("B").nextEntityStableId);
            assertNotNull(saved.getSceneMeta("C"));
            service.deleteScene("A");
            assertEquals("second", ProjectConfig.ProjectIO.loadProject(file).getSceneMeta("B").description);
            var settings = new games.pixscape.studio.ui.config.ProjectSettingsWindow(studio);
            studio.getUiStage().addActor(settings);
            ((com.kotcrab.vis.ui.widget.VisTextField) field(settings, "tfProjectName")).setText("Changed");
            var apply = settings.getClass().getDeclaredMethod("applyAndClose");
            apply.setAccessible(true);
            apply.invoke(settings);
            saved = ProjectConfig.ProjectIO.loadProject(file);
            assertEquals("Changed", saved.projectTitle);
            assertNull(saved.getSceneMeta("A"));
            assertEquals("second", saved.getSceneMeta("B").description);
            assertEquals("abandoned", meta.description);
            assertTrue(b.isDirty());
            assertFalse(docs.requestClose(b.key()));
            choose(studio, "Unsaved Scene", "No");
            service.saveProjectAndCurrentScene();
            service.changeSceneNow("B");
            assertScene(studio, "B", "scene2.json", "second", 202);
        });
    }

    @Test
    public void saveAsOpensAnIndependentCopyWithInactiveDrafts() throws Exception {
        checkSaveAs(false, false);
    }

    @Test
    public void failedSaveAsKeepsTheEntireSessionAndBothHistories() throws Exception {
        checkSaveAs(true, false);
    }

    @Test
    public void missingCopyPagePreservesAllDraftsAndUndoRedo() throws Exception {
        checkSaveAs(false, true);
    }

    private static void checkSaveAs(boolean blocked, boolean missingPage) throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var service = studio.getSceneService();
            var docs = studio.getEditorDocumentManager();
            var b = (SceneEditorDocument) docs.activeDocument();
            var cfg = ProjectConfig.getInstance();
            var personal = root.child("personal");
            cfg.exportRootPathDir = personal.path();
            personal.child("keep.txt").writeString("unchanged", false);
            var delivery = contents(personal);
            translate(b, 271);
            translate(b, 280);
            b.context().historyManager().undo();
            b.context().sceneMeta().description = "copied";
            var hud = studio.openHudScreen("hud/Screen");
            hud.editSession().edit("Resize", candidate -> {
                candidate.root.actor.width = 413;
                return candidate;
            });
            assertTrue(docs.activate(b.key()));
            var loader = new games.pixscape.runtime.gameobject.GameObjectAssetLoader();
            var asset = file.parent().child("gameobjects/car.gameobject");
            loader.save(asset, GameObjectDocumentGlSmokeTest.asset());
            var car = studio.openGameObject(asset.path());
            GameObjectDocumentGlSmokeTest.rename(car, "edited");
            assertTrue(docs.activate(b.key()));
            if (missingPage) {
                var atlasFile = file.parent().child("atlases/" + b.context().sceneIdentity() + ".atlas");
                atlasFile.writeString("missing.png\nsize: 16,16\nfilter: Nearest,Nearest\npixel\nbounds: 0,0,1,1\n", false);
            }
            var original = contents(file.parent());
            var atlas = studio.getCanvas().getAtlasService();
            long generation = atlas.currentPackGeneration();
            var target = root.child("duplicate/other.json");
            if (blocked || missingPage) {
                if (blocked) {
                    target.parent().child("occupied").writeString("keep", false);
                }
                var occupied = blocked ? contents(target.parent()) : null;
                var failure = assertThrows(RuntimeException.class, () -> service.saveProjectAs(target));
                if (blocked) {
                    assertEquals(occupied, contents(target.parent()));
                } else {
                    assertTrue(failure.getMessage(), failure.getMessage().contains("missing.png"));
                }
                assertSame(cfg, ProjectConfig.getInstance());
                assertSame(b, docs.activeDocument());
                assertTrue(b.isDirty());
                assertTrue(b.context().historyManager().canUndo());
                assertTrue(b.context().historyManager().canRedo());
                assertEquals(271, transform(b).x, 0);
                assertSame(hud, docs.find(hud.key()));
                assertTrue(hud.isDirty());
                assertTrue(hud.editSession().canUndo());
                assertTrue(car.isDirty());
                assertTrue(car.context().historyManager().canUndo());
            } else {
                service.saveProjectAs(target);
                assertEquals(target.path(), service.getStudioProjectFile().path());
                assertNotSame(cfg, ProjectConfig.getInstance());
                assertTrue(b.context().isDisposed());
                assertFalse(studio.getSceneEditorContext().historyManager().canUndo());
                assertScene(studio, "B", "scene2.json", "copied", 271);
                assertEquals(271, savedX(target.parent().child("scenes/scene2.json")), 0);
                assertEquals("copied", ProjectConfig.ProjectIO.loadProject(target).getSceneMeta("B").description);
                assertEquals(413, studio.openHudScreen("hud/Screen").document().root.actor.width, 0);
                assertTrue(car.context().isDisposed());
                var duplicate = target.parent().child("gameobjects/car.gameobject");
                assertEquals("edited", loader.load(duplicate).entities.get(0).identity.name);
                var reopened = studio.openGameObject(duplicate.path());
                assertNotSame(car, reopened);
                assertEquals(duplicate.path(), reopened.assetFile().path());
            }
            assertEquals(generation, atlas.currentPackGeneration());
            assertEquals(delivery, contents(personal));
            assertEquals(original, contents(file.parent()));
        });
    }

    @Test
    public void deletingGameObjectsRequiresClosingEverySelectedDocumentFirst() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("models"));
            var model = file.parent().child("gameobjects/car.gameobject");
            var other = model.sibling("truck.gameobject");
            var loader = new games.pixscape.runtime.gameobject.GameObjectAssetLoader();
            loader.save(model, GameObjectDocumentGlSmokeTest.asset());
            loader.save(other, GameObjectDocumentGlSmokeTest.asset());
            var original = model.readBytes();
            open(studio, file);
            var docs = studio.getEditorDocumentManager();
            var scene = docs.activeKey();
            var car = studio.openGameObject(model.path());
            assertFalse(car.isDirty());
            assertTrue(docs.activate(scene));
            var thumbs = field(studio.getAssetsPanel(), "thumbsView");
            var delete = thumbs.getClass().getDeclaredMethod("showDeleteGameObjectDialog", com.badlogic.gdx.utils.Array.class);
            delete.setAccessible(true);
            var carNode = new AssetNode(AssetNode.Kind.GAME_OBJECT, AssetNode.Root.GAME_OBJECTS, model.path(), "car", null);
            var truck = new AssetNode(AssetNode.Kind.GAME_OBJECT, AssetNode.Root.GAME_OBJECTS, other.path(), "truck", null);
            delete.invoke(thumbs, com.badlogic.gdx.utils.Array.with(carNode));
            choose(studio, "Delete Game Object", "Delete");
            assertArrayEquals(original, model.readBytes());
            assertTrue(labels(dialog(studio, "Game Object open")).contains("car"));
            choose(studio, "Game Object open", "OK");
            for (int i = 0; i < 10; i++) {
                studio.getUiStage().act(.05f);
            }

            assertTrue(docs.activate(car.key()));
            GameObjectDocumentGlSmokeTest.rename(car, "edited");
            assertTrue(docs.activate(scene));
            var both = com.badlogic.gdx.utils.Array.with(truck, carNode);
            delete.invoke(thumbs, both);
            choose(studio, "Delete Game Object", "Delete");
            assertTrue(other.exists());
            assertArrayEquals(original, model.readBytes());
            assertTrue(labels(dialog(studio, "Game Object open")).contains("car"));
            choose(studio, "Game Object open", "OK");
            for (int i = 0; i < 10; i++) {
                studio.getUiStage().act(.05f);
            }
            assertTrue(car.isDirty());
            assertTrue(car.context().historyManager().canUndo());
            studio.saveAllDirtyDocuments();
            assertEquals("edited", loader.load(model).entities.get(0).identity.name);
            assertTrue(docs.requestClose(car.key()));
            delete.invoke(thumbs, both);
            choose(studio, "Delete Game Object", "Delete");
            assertFalse(other.exists());
            assertFalse(model.exists());

            var replacement = GameObjectDocumentGlSmokeTest.asset();
            replacement.entities.get(0).identity.name = "replacement";
            loader.save(model, replacement);
            studio.saveAllDirtyDocuments();
            assertEquals("replacement", loader.load(model).entities.get(0).identity.name);
        });
    }

    @Test
    public void failedGameObjectWritePreservesOriginalDraftAndHistoryUntilRetry() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("prototype"));
            var asset = file.parent().child("gameobjects/car.gameobject");
            var loader = new games.pixscape.runtime.gameobject.GameObjectAssetLoader();
            loader.save(asset, GameObjectDocumentGlSmokeTest.asset());
            open(studio, file);
            var cfg = ProjectConfig.getInstance();
            var car = studio.openGameObject(asset.path());
            GameObjectDocumentGlSmokeTest.rename(car, "edited");
            var baseline = asset.readBytes();
            var blocked = asset.sibling(".car.gameobject.tmp");
            blocked.child("occupied").writeString("keep", false);
            var successes = new AtomicInteger();
            var errors = new ArrayList<Throwable>();
            var router = (ActiveDocumentCommandRouter) field(studio, "editorCommandRouter");
            router.save(successes::incrementAndGet, errors::add);
            assertEquals(0, successes.get());
            assertEquals(1, errors.size());
            assertTrue(errors.getFirst().getMessage().contains("car.gameobject"));
            assertArrayEquals(baseline, asset.readBytes());
            assertTrue(car.isDirty());
            var failed = assertThrows(IllegalStateException.class, studio::saveAllDirtyDocuments);
            assertTrue(failed.getMessage(), failed.getMessage().contains("car.gameobject"));
            assertArrayEquals(baseline, asset.readBytes());
            assertTrue(car.isDirty());
            var copy = root.child("duplicate/other.json");
            var refused = assertThrows(RuntimeException.class, () -> studio.getSceneService().saveProjectAs(copy));
            assertTrue(refused.getMessage(), refused.getMessage().contains("car.gameobject"));
            assertArrayEquals(baseline, copy.parent().child("gameobjects/car.gameobject").readBytes());
            assertArrayEquals(baseline, asset.readBytes());
            assertSame(cfg, ProjectConfig.getInstance());
            assertSame(car, studio.getEditorDocumentManager().activeDocument());
            assertTrue(car.isDirty());
            assertTrue(car.context().historyManager().canUndo());
            assertEquals("edited", loader.fromJson(studio.captureGameObject(car)).entities.get(0).identity.name);

            assertTrue(blocked.deleteDirectory());
            router.save(successes::incrementAndGet, errors::add);
            assertEquals(1, successes.get());
            assertEquals(1, errors.size());
            assertFalse(car.isDirty());
            assertArrayEquals(baseline, asset.sibling("car.gameobject.bak").readBytes());
            assertEquals("edited", loader.load(asset).entities.get(0).identity.name);
            GameObjectDocumentGlSmokeTest.rename(car, "second edit");
            studio.saveAllDirtyDocuments();
            assertFalse(car.isDirty());
            assertEquals("second edit", loader.load(asset).entities.get(0).identity.name);
            assertEquals("edited", loader.fromJson(asset.sibling("car.gameobject.bak").readString("UTF-8"))
                .entities.get(0).identity.name);
            GameObjectDocumentGlSmokeTest.rename(car, "duplicate edit");
            var retry = root.child("retry/other.json");
            studio.getSceneService().saveProjectAs(retry);
            assertEquals(retry.path(), studio.getSceneService().getStudioProjectFile().path());
            assertEquals("duplicate edit", loader.load(retry.parent().child("gameobjects/car.gameobject"))
                .entities.get(0).identity.name);
            assertEquals("second edit", loader.load(asset).entities.get(0).identity.name);
        });
    }

    @Test
    public void activationAloneIsAcquiredBeforeTheSceneAndNamesTheDurableChange() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var service = studio.getSceneService();
            var ctx = studio.getSceneEditorContext();
            var scene = file.parent().child("scenes/scene2.json");
            var before = scene.readBytes();
            var old = ProjectConfig.ProjectIO.loadProject(file).getSceneMeta("B");
            enablePhysics(studio);
            var projectBlock = file.sibling(".project.json.tmp");
            projectBlock.child("occupied").writeString("block", false);
            assertThrows(RuntimeException.class, service::saveProjectAndCurrentScene);
            assertTrue(projectBlock.deleteDirectory());
            assertFalse(ProjectConfig.ProjectIO.loadProject(file).getSceneMeta("B").physicsEnabled);
            assertArrayEquals(before, scene.readBytes());

            ctx.historyManager().undo();
            assertFalse(ctx.sceneMeta().physicsEnabled);
            assertFalse(ctx.isDirty());
            ctx.historyManager().redo();
            assertTrue(ctx.sceneMeta().physicsEnabled);
            ctx.sceneMeta().description = "draft";
            var sceneBlock = scene.sibling(".scene2.json.tmp");
            sceneBlock.child("occupied").writeString("block", false);
            var messages = new ArrayList<String>();
            var app = Gdx.app;
            Gdx.app = (Application) Proxy.newProxyInstance(Application.class.getClassLoader(),
                new Class<?>[]{Application.class}, (proxy, method, args) -> {
                    if (method.getName().equals("log")) {
                        messages.add(args[1].toString());
                    }
                    return method.invoke(app, args);
                });
            try {
                assertThrows(RuntimeException.class, service::saveProjectAndCurrentScene);
            } finally {
                Gdx.app = app;
            }
            assertTrue(sceneBlock.deleteDirectory());
            var saved = ProjectConfig.ProjectIO.loadProject(file).getSceneMeta("B");
            assertTrue(saved.physicsEnabled);
            assertEquals(old.nextPhysicsShapeId, saved.nextPhysicsShapeId);
            assertEquals(old.nextEntityStableId, saved.nextEntityStableId);
            assertEquals(old.description, saved.description);
            assertArrayEquals(before, scene.readBytes());
            assertTrue(messages.toString(), messages.stream().anyMatch(s -> s.contains("Physics") && s.contains("'B'")));
            assertTrue(studio.getEditorDocumentManager().activeDocument().isDirty());
            assertTrue(ctx.historyManager().canUndo());
            ctx.sceneMeta().description = old.description;
            ctx.historyManager().undo();
            assertFalse(ctx.sceneMeta().physicsEnabled);
            assertTrue("An acquired activation differs from the restored history cursor", ctx.isDirty());
            studio.saveAllDirtyDocuments();
            assertFalse(ProjectConfig.ProjectIO.loadProject(file).getSceneMeta("B").physicsEnabled);
            assertFalse(ctx.isDirty());
        });
    }

    @Test
    public void failedAnimationsThenDiscardKeepsTheNewBodyReadableAndPlayable() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var service = studio.getSceneService();
            var docs = studio.getEditorDocumentManager();
            var b = (SceneEditorDocument) docs.activeDocument();
            addBody(studio);
            b.context().sceneMeta().description = "draft B";
            var a = ProjectConfig.getInstance().getSceneMeta("A");
            a.physicsEnabled = true;
            a.description = "draft A";
            failAnimations(studio, file);
            var saved = ProjectConfig.ProjectIO.loadProject(file);
            assertTrue(saved.getSceneMeta("B").physicsEnabled);
            assertEquals(2, saved.getSceneMeta("B").nextPhysicsShapeId);
            assertEquals("second", saved.getSceneMeta("B").description);
            assertFalse(saved.getSceneMeta("A").physicsEnabled);
            assertEquals("first", saved.getSceneMeta("A").description);
            assertTrue(b.isDirty());
            assertFalse(docs.requestClose(b.key()));
            choose(studio, "Unsaved Scene", "No");
            var output = root.child("export");
            ProjectConfig.getInstance().exportRootPathDir = output.path();
            service.saveAndExportWithProgress(null, () -> {}, error -> {
                throw new AssertionError(error);
            });
            var game = output.child("pixscape-project");
            var config = games.pixscape.runtime.loading.RuntimeProjectIO.loadProject(game);
            var world = new com.artemis.World(new com.artemis.WorldConfiguration()
                .setSystem(new com.artemis.managers.WorldSerializationManager()));
            try {
                var meta = config.scenes.get("B");
                games.pixscape.runtime.loading.SceneLoader.loadScene(world, config.scenesRoot(game).child(meta.file), false, meta);
                assertTrue(meta.physicsEnabled);
            } finally {
                world.dispose();
            }
            service.unloadProjectToEmptyEditor();
            open(studio, file);
            service.changeSceneNow("B");
            var ctx = studio.getSceneEditorContext();
            assertTrue(ctx.sceneMeta().physicsEnabled);
            assertTrue(ctx.world().getMapper(PhysicsBodyComponent.class)
                .has(SceneClipboardGlTest.only(ctx.world(), TransformComponent.class)));
        });
    }

    @Test
    public void removingTheLastBodyNeverDisablesPhysicsAheadOfTheScene() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var service = studio.getSceneService();
            var ctx = studio.getSceneEditorContext();
            var scene = file.parent().child("scenes/scene2.json");
            int actor = addBody(studio);
            service.saveProjectAndCurrentScene();
            assertFalse(ctx.isDirty());
            var old = scene.readBytes();
            ctx.historyManager().undo();
            assertFalse(ctx.world().getMapper(PhysicsBodyComponent.class).has(actor));
            ctx.historyManager().undo();
            assertFalse(ctx.sceneMeta().physicsEnabled);
            var block = scene.sibling(".scene2.json.tmp");
            block.child("occupied").writeString("block", false);
            assertThrows(RuntimeException.class, service::saveProjectAndCurrentScene);
            assertTrue(block.deleteDirectory());
            assertArrayEquals(old, scene.readBytes());
            assertTrue(ProjectConfig.ProjectIO.loadProject(file).getSceneMeta("B").physicsEnabled);
            failAnimations(studio, file);
            assertFalse(scene.readString().contains("PhysicsBodyComponent"));
            assertTrue(ProjectConfig.ProjectIO.loadProject(file).getSceneMeta("B").physicsEnabled);
            service.saveProjectAndCurrentScene();
            assertFalse(ProjectConfig.ProjectIO.loadProject(file).getSceneMeta("B").physicsEnabled);
            service.unloadProjectToEmptyEditor();
            open(studio, file);
            service.changeSceneNow("B");
            assertFalse(studio.getSceneEditorContext().sceneMeta().physicsEnabled);
        });
    }

    private static void enablePhysics(StudioApplicationAdapter studio) {
        var ctx = studio.getSceneEditorContext();
        assertFalse(ctx.sceneMeta().physicsEnabled);
        assertTrue(ctx.scenePhysics().editInspector(
            new games.pixscape.studio.service.physics.ScenePhysicsSettingsService.Request(true, null, null, null)));
    }

    private static int addBody(StudioApplicationAdapter studio) {
        enablePhysics(studio);
        var ctx = studio.getSceneEditorContext();
        var history = ctx.historyManager();
        int actor = SceneClipboardGlTest.only(ctx.world(), TransformComponent.class);
        var command = new games.pixscape.studio.history.commands.AddPhysicsBodyCommand(ctx.world(),
            history.historyIds(), studio.getCanvas().getPhysicsService(), actor, PhysicsBodyComponent.DYNAMIC, true);
        history.execute(command);
        assertNull(command.refusal());
        assertTrue(ctx.world().getMapper(PhysicsBodyComponent.class).has(actor));
        return actor;
    }

    private static void failAnimations(StudioApplicationAdapter studio, FileHandle file) {
        var block = file.sibling("." + games.pixscape.runtime.helper.RuntimeFs.FILE_TILE_ANIMATIONS_JSON + ".tmp");
        block.child("occupied").writeString("block", false);
        var failure = assertThrows(RuntimeException.class, studio.getSceneService()::saveProjectAndCurrentScene);
        assertTrue(failure.getMessage(), failure.getMessage().contains("Tile animation save failed"));
        assertTrue(block.deleteDirectory());
    }

    @Test
    public void closedSceneWithDisabledPhysicsCannotReplaceAValidDelivery() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            addBody(studio);
            var service = studio.getSceneService();
            service.saveProjectAndCurrentScene();
            var output = root.child("delivery");
            var config = ProjectConfig.ProjectIO.loadProject(file);
            var mode = games.pixscape.studio.configuration.RuntimeExport.Documents.SAVED;
            var valid = RuntimeDelivery.inspect(config, file.parent(), output, mode)
                .publish(config, file.parent(), output, mode, null, () -> {});
            var before = contents(output);
            closeWithIncompatibleMetadata(studio, file);
            var invalid = ProjectConfig.ProjectIO.loadProject(file);
            var error = assertThrows(IllegalArgumentException.class, () ->
                RuntimeDelivery.inspect(invalid, file.parent(), output, mode)
                    .publish(invalid, file.parent(), output, mode, valid, () -> {}));
            assertTrue(error.getMessage(), error.getMessage().contains("physicsEnabled=false"));
            assertEquals(before, contents(output));
            ProjectConfig.getInstance().exportRootPathDir = root.child("fresh").path();
            var errors = new ArrayList<Throwable>();
            service.saveAndExportWithProgress(null, () -> fail("Published an invalid scene"), errors::add);
            assertEquals(1, errors.size());
            assertTrue(errors.getFirst().getMessage().contains("physicsEnabled=false"));
            assertFalse(root.child("fresh/pixscape-project").exists());
        });
    }

    @Test
    public void closedSceneWithDisabledPhysicsCannotLaunchThePreviousPreview() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            addBody(studio);
            studio.getSceneService().saveProjectAndCurrentScene();
            try (var player = new HtmlPlayer(studio)) {
                player.launch();
                assertTrue(player.read("scenes/scene2.json").contains("PhysicsBodyComponent"));
                closeWithIncompatibleMetadata(studio, file);
                var before = contents(file.parent());
                player.refuse(() -> {}, "physicsEnabled=false");
                assertEquals(before, contents(file.parent()));
            }
        });
    }

    @Test
    public void saveAsRejectsAClosedInvalidSceneBeforeReleasingTheHudDraft() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var service = studio.getSceneService();
            var docs = studio.getEditorDocumentManager();
            var b = docs.activeDocument();
            var cfg = ProjectConfig.getInstance();
            addBody(studio);
            service.saveProjectAndCurrentScene();
            for (var doc : java.util.List.copyOf(docs.documents())) {
                if (doc instanceof SceneEditorDocument && doc != b) {
                    assertTrue(docs.requestClose(doc.key()));
                }
            }
            var hud = studio.openHudScreen("hud/Screen");
            hud.editSession().edit("Resize", candidate -> {
                candidate.root.actor.width = 413;
                return candidate;
            });
            assertTrue(docs.activate(b.key()));
            closeWithIncompatibleMetadata(studio, file);
            assertEquals("B", cfg.getCurrentSceneName());
            var before = contents(file.parent());
            var error = assertThrows(IllegalArgumentException.class,
                () -> service.saveProjectAs(root.child("copy/other.json")));
            assertTrue(error.getMessage(), error.getMessage().contains("physicsEnabled=false"));
            assertSame(cfg, ProjectConfig.getInstance());
            assertSame(hud, docs.find(hud.key()));
            assertTrue(hud.isDirty());
            assertTrue(hud.editSession().canUndo());
            assertEquals(413, hud.document().root.actor.width, 0);
            assertEquals(before, contents(file.parent()));
        });
    }

    private static void closeWithIncompatibleMetadata(StudioApplicationAdapter studio, FileHandle file) {
        var docs = studio.getEditorDocumentManager();
        assertTrue(docs.requestClose(docs.activeKey()));
        var stored = ProjectConfig.ProjectIO.loadProject(file);
        assertTrue(stored.getSceneMeta("B").physicsEnabled);
        stored.getSceneMeta("B").physicsEnabled = false;
        ProjectConfig.ProjectIO.saveProject(stored, file);
    }

    private enum SaveFailure { RESERVATION, SCENE, ANIMATIONS, PROJECT }

    @Test
    public void reservationFailureLeavesTheSceneUntouched() throws Exception {
        checkCounterRecovery(SaveFailure.RESERVATION);
    }

    @Test
    public void aFailedSceneCanConsumeReservedIdentifiers() throws Exception {
        checkCounterRecovery(SaveFailure.SCENE);
    }

    @Test
    public void aFailedAnimationWriteLeavesTheNewSceneReadable() throws Exception {
        checkCounterRecovery(SaveFailure.ANIMATIONS);
    }

    @Test
    public void aFailedProjectWriteLeavesTheNewSceneReadable() throws Exception {
        checkCounterRecovery(SaveFailure.PROJECT);
    }

    private static void checkCounterRecovery(SaveFailure failure) throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var service = studio.getSceneService();
            var docs = studio.getEditorDocumentManager();
            var second = (SceneEditorDocument) docs.activeDocument();
            var scene = file.parent().child("scenes/scene2.json");
            var previous = scene.readBytes();
            var before = ProjectConfig.ProjectIO.loadProject(file);
            var durable = before.getSceneMeta("B");
            var live = second.context().sceneMeta();
            studio.getCanvas().getEditorOps().createGameObject(390, 201);
            assertEquals(durable.nextEntityStableId + 1, live.nextEntityStableId);
            live.nextPhysicsShapeId++;
            live.description = "draft B";
            var other = ProjectConfig.getInstance().getSceneMeta("A");
            other.description = "draft A";
            other.nextEntityStableId++;
            var block = switch (failure) {
                case SCENE -> scene.sibling(".scene2.json.tmp");
                case ANIMATIONS -> file.sibling("." + games.pixscape.runtime.helper.RuntimeFs.FILE_TILE_ANIMATIONS_JSON + ".tmp");
                default -> file.sibling(".project.json.tmp");
            };
            Application original = Gdx.app;
            if (failure == SaveFailure.PROJECT) {
                // Let the reservation commit. Obstruct only the final project write.
                Gdx.app = (Application) Proxy.newProxyInstance(Application.class.getClassLoader(),
                    new Class<?>[]{Application.class}, (proxy, method, args) -> {
                        if (method.getName().equals("log") && args[1].toString().startsWith("Saved scene 'B'")) {
                            block.child("occupied").writeString("block", false);
                        }
                        return method.invoke(original, args);
                    });
            } else {
                block.child("occupied").writeString("block", false);
            }
            try {
                assertThrows(RuntimeException.class, service::saveProjectAndCurrentScene);
            } finally {
                Gdx.app = original;
            }
            assertTrue(block.deleteDirectory());
            assertTrue(second.isDirty());
            var stored = ProjectConfig.ProjectIO.loadProject(file);
            var reserved = stored.getSceneMeta("B");
            boolean advanced = failure != SaveFailure.RESERVATION;
            assertEquals(advanced ? live.nextEntityStableId : durable.nextEntityStableId, reserved.nextEntityStableId);
            assertEquals(advanced ? live.nextPhysicsShapeId : durable.nextPhysicsShapeId, reserved.nextPhysicsShapeId);
            assertEquals("second", reserved.description);
            assertEquals("first", stored.getSceneMeta("A").description);
            assertEquals(before.getSceneMeta("A").nextEntityStableId, stored.getSceneMeta("A").nextEntityStableId);
            boolean written = failure == SaveFailure.ANIMATIONS || failure == SaveFailure.PROJECT;
            assertEquals(written, !java.util.Arrays.equals(previous, scene.readBytes()));
            if (written) {
                second.context().historyManager().undo();
                assertTrue(second.isDirty());
            }
            assertFalse(docs.requestClose(second.key()));
            choose(studio, "Unsaved Scene", "No");
            service.unloadProjectToEmptyEditor();
            open(studio, file);
            service.changeSceneNow("B");
            var reopened = studio.getSceneEditorContext().sceneMeta();
            assertEquals(reserved.nextEntityStableId, reopened.nextEntityStableId);
            assertEquals(reserved.nextPhysicsShapeId, reopened.nextPhysicsShapeId);
            studio.getCanvas().getEditorOps().createGameObject(510, 264);
            assertEquals(reserved.nextEntityStableId + 1, reopened.nextEntityStableId);
            service.saveProjectAndCurrentScene();
            service.unloadProjectToEmptyEditor();
            open(studio, file);
            service.changeSceneNow("B");
            assertEquals(reopened.nextEntityStableId, studio.getSceneEditorContext().sceneMeta().nextEntityStableId);
        });
    }

    @Test
    public void singleSceneReservesShapesWithoutRegressingStoredEntityIds() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("one"));
            open(studio, file);
            var live = studio.getSceneEditorContext().sceneMeta();
            var saved = ProjectConfig.ProjectIO.loadProject(file);
            int next = saved.getCurrentSceneMeta().nextEntityStableId += 7;
            ProjectConfig.ProjectIO.saveProject(saved, file);
            live.nextPhysicsShapeId++;
            studio.getSceneService().saveProjectAndCurrentScene();
            var backup = ProjectConfig.ProjectIO.loadProject(file.sibling("project.json.bak")).getCurrentSceneMeta();
            assertEquals(next, backup.nextEntityStableId);
            assertEquals(live.nextPhysicsShapeId, backup.nextPhysicsShapeId);
            assertEquals(next, ProjectConfig.ProjectIO.loadProject(file).getCurrentSceneMeta().nextEntityStableId);
        });
    }

    @Test
    public void noAfterAnIncompleteSaveReopensTheAcquiredFile() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var docs = studio.getEditorDocumentManager();
            var second = (SceneEditorDocument) docs.activeDocument();
            translate(second, 218);
            second.context().sceneMeta().description = "unsaved";
            var projectBlock = file.sibling(".project.json.tmp");
            projectBlock.child("occupied").writeString("block", false);
            var service = studio.getSceneService();
            assertThrows(IllegalStateException.class, service::saveProjectAndCurrentScene);
            second.context().historyManager().undo();
            assertTrue(second.isDirty());
            assertTrue(projectBlock.deleteDirectory());
            assertFalse(docs.requestClose(second.key()));
            choose(studio, "Unsaved Scene", "No");
            service.changeSceneNow("B");
            assertScene(studio, "B", "scene2.json", "second", 218);
        });
    }

    @Test
    public void renamingTheOtherSceneKeepsItsStoredMetadata() throws Exception {
        checkRename(false);
    }

    @Test
    public void exchangingNamesKeepsBothSceneFilesReachable() throws Exception {
        checkRename(true);
    }

    private static FileHandle twoScenes(StudioApplicationAdapter studio, FileHandle root) {
        FileHandle file = project(studio, root.child("two-scenes"));
        var initial = ProjectConfig.ProjectIO.loadProject(file);
        initial.renameScene("Scene", "A");
        ProjectConfig.ProjectIO.saveProject(initial, file);
        open(studio, file);
        studio.getCanvas().getEditorOps().createGameObject(101, 111);
        studio.getSceneEditorContext().sceneMeta().description = "first";
        studio.getSceneService().saveProjectAndCurrentScene();
        studio.getSceneService().createNewScene("B");
        studio.getCanvas().getEditorOps().createGameObject(202, 222);
        studio.getSceneEditorContext().sceneMeta().description = "second";
        studio.getSceneService().saveProjectAndCurrentScene();
        return file;
    }

    private static void checkRename(boolean swap) throws Exception {
        withStudio(800, (studio, root) -> {
            FileHandle file = twoScenes(studio, root);
            var docs = studio.getEditorDocumentManager();
            var second = (SceneEditorDocument) docs.activeDocument();
            var cfg = ProjectConfig.getInstance();
            studio.getSceneService().changeSceneNow("A");
            var first = studio.getSceneEditorContext();
            var firstFile = file.parent().child("scenes/scene1.json");
            var original = firstFile.readBytes();
            studio.getCanvas().getEditorOps().createGameObject(702, 716);
            first.sceneMeta().description = "draft";
            cfg.renameScene("A", swap ? "Temp" : "C");
            first.markExplicitSaveRequired();
            assertTrue(docs.activate(second.key()));
            if (swap) {
                cfg.renameScene("B", "A");
                cfg.renameScene("Temp", "B");
            }
            second.context().sceneMeta().description = "second saved";
            translate(second, 210);
            cfg.projectTitle = "Project settings";
            studio.getSceneService().saveSceneDocument(second);
            assertTrue(first.isDirty());
            assertEquals("draft", first.sceneMeta().description);
            assertFalse(second.isDirty());
            assertArrayEquals(original, firstFile.readBytes());
            studio.getSceneService().unloadProjectToEmptyEditor();
            open(studio, file);
            assertEquals("Project settings", ProjectConfig.getInstance().projectTitle);
            assertEquals(2, ProjectConfig.getInstance().getScenesMap().size);
            assertScene(studio, swap ? "A" : "B", "scene2.json", "second saved", 210);
            studio.getSceneService().changeSceneNow(swap ? "B" : "C");
            assertScene(studio, swap ? "B" : "C", "scene1.json", "first", 101);
        });
    }

    private static void assertScene(StudioApplicationAdapter studio, String name, String file, String description, int x) {
        var current = studio.getSceneEditorContext();
        assertEquals(name, ProjectConfig.getInstance().getCurrentSceneName());
        assertEquals(name, current.sceneMeta().getName());
        assertEquals(file, current.sceneMeta().getFile());
        assertEquals(description, current.sceneMeta().description);
        var world = current.world();
        assertEquals(x, world.getMapper(TransformComponent.class)
                .get(SceneClipboardGlTest.only(world, TransformComponent.class)).x, 0);
    }

    @Test
    public void occupiedNameDoesNotDisplaceTheOtherDirtyScene() throws Exception {
        checkOccupiedName(false);
    }

    @Test
    public void occupiedNameStillBelongsToTheClosedScene() throws Exception {
        checkOccupiedName(true);
    }

    private static void checkOccupiedName(boolean closeSecond) throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var docs = studio.getEditorDocumentManager();
            var second = (SceneEditorDocument) docs.activeDocument();
            var secondMeta = second.context().sceneMeta();
            if (!closeSecond) {
                translate(second, 215);
            }
            studio.getSceneService().changeSceneNow("A");
            var first = (SceneEditorDocument) docs.activeDocument();
            if (closeSecond) {
                assertTrue(docs.requestClose(second.key()));
            }
            var cfg = ProjectConfig.getInstance();
            EventFlow.i().flush();
            studio.render();
            var properties = field(field(studio, "propertiesPanel"), "sceneProperties");
            var name = (SimpleTextField) field(properties, "nameField");
            assertEquals("A", name.getText());
            var before = contents(file.parent());
            name.setText("B");
            var enter = new InputEvent();
            enter.setType(InputEvent.Type.keyDown);
            enter.setKeyCode(Input.Keys.ENTER);
            name.fire(enter);
            EventFlow.i().flush();
            assertEquals(before, contents(file.parent()));
            assertEquals("A", name.getText());
            assertEquals("A", first.title());
            assertSame(first.context().sceneMeta(), cfg.getSceneMeta("A"));
            assertSame(secondMeta, cfg.getSceneMeta("B"));
            cfg.renameScene("A", "B");
            assertSame(first.context().sceneMeta(), cfg.getSceneMeta("A"));
            assertSame(secondMeta, cfg.getSceneMeta("B"));
            assertEquals(before, contents(file.parent()));
            studio.getSceneService().saveSceneDocument(first);
            var saved = ProjectConfig.ProjectIO.loadProject(file);
            assertEquals("scene1.json", saved.getSceneMeta("A").getFile());
            assertEquals("scene2.json", saved.getSceneMeta("B").getFile());
            assertEquals(202, savedX(file.parent().child("scenes/scene2.json")), 0);
            if (!closeSecond) {
                assertTrue(second.isDirty());
                assertEquals("B", second.title());
                assertEquals(215, transform(second).x, 0);
                studio.getSceneService().saveSceneDocument(second);
                assertEquals(215, savedX(file.parent().child("scenes/scene2.json")), 0);
            }
        });
    }

    @Test
    public void ambiguousFileRefusesBeforeAnyAuthorOrBackupWrite() throws Exception {
        withStudio(800, (studio, root) -> {
            FileHandle file = twoScenes(studio, root);
            var second = (SceneEditorDocument) studio.getEditorDocumentManager().activeDocument();
            translate(second, 214);
            var cfg = ProjectConfig.getInstance();
            var first = cfg.getSceneMeta("A");
            first.description = "draft";
            first.file = second.context().sceneMeta().file;
            var before = contents(file.parent());
            assertThrows(IllegalStateException.class, studio.getSceneService()::saveProjectAndCurrentScene);
            assertEquals(before, contents(file.parent()));
            assertSame(second, studio.getEditorDocumentManager().activeDocument());
            assertTrue(second.isDirty());
            assertEquals("draft", first.description);
            assertEquals(214, transform(second).x, 0);
            first.file = "scene1.json";
        });
    }

    @Test
    public void closingWithoutSavingDoesNotLeakMetadataThroughTheNextSave() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var docs = studio.getEditorDocumentManager();
            var second = docs.activeKey();
            studio.getSceneService().changeSceneNow("A");
            var first = studio.getSceneEditorContext();
            boolean oldLighting = first.sceneMeta().lightingEnabled;
            first.sceneMeta().description = "abandoned";
            first.sceneMeta().lightingEnabled = !oldLighting;
            first.markExplicitSaveRequired();
            assertFalse(docs.requestClose(docs.activeKey()));
            choose(studio, "Unsaved Scene", "No");
            assertEquals(second, docs.activeKey());
            assertTrue(first.isDisposed());
            studio.getSceneService().saveProjectAndCurrentScene();
            var durable = ProjectConfig.ProjectIO.loadProject(file).getSceneMeta("A");
            assertEquals("first", durable.description);
            assertEquals(oldLighting, durable.lightingEnabled);
            studio.getSceneService().changeSceneNow("A");
            assertScene(studio, "A", "scene1.json", "first", 101);
            assertEquals(oldLighting, studio.getSceneEditorContext().sceneMeta().lightingEnabled);
        });
    }

    @Test
    public void savingInactiveScenesDoesNotReattachEitherWorld() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var docs = studio.getEditorDocumentManager();
            var active = (SceneEditorDocument) docs.activeDocument();
            var other = (SceneEditorDocument) docs.documents().stream()
                .filter(document -> document != active).findFirst().orElseThrow();
            int a = translate(other, 119);
            int b = translate(active, 208);
            int countA = other.context().attachCount();
            int countB = active.context().attachCount();
            var saved = new AtomicInteger();
            studio.getSceneService().saveAllDirtyScenesWithProgress(null, saved::incrementAndGet, error -> {
                throw new AssertionError(error);
            });
            assertEquals(1, saved.get());
            assertSame(active, docs.activeDocument());
            assertEquals(countA, other.context().attachCount());
            assertEquals(countB, active.context().attachCount());
            assertEquals(a, other.context().selectionService().getValidFirstSelectedEntityId());
            assertEquals(b, active.context().selectionService().getValidFirstSelectedEntityId());
            assertFalse(active.isDirty());
            assertFalse(other.isDirty());
            assertEquals(119, savedX(file.parent().child("scenes/scene1.json")), 0);
            assertEquals(208, savedX(file.parent().child("scenes/scene2.json")), 0);
            other.context().historyManager().undo();
            assertTrue(other.isDirty());
            assertEquals(101, transform(other).x, 0);
        });
    }

    @Test
    public void hudSaveDoesNotTouchTheRuntimeDestination() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("hud-only"));
            open(studio, file);
            var export = root.child("forbidden");
            ProjectConfig.getInstance().exportRootPathDir = export.path();
            var hud = studio.openHudScreen("hud/Screen");
            hud.editSession().edit("Resize", candidate -> {
                candidate.root.actor.width = 413;
                return candidate;
            });
            var saved = new AtomicInteger();
            var router = (ActiveDocumentCommandRouter) field(studio, "editorCommandRouter");
            router.save(saved::incrementAndGet, failure -> {
                throw new AssertionError(failure);
            });
            assertEquals(1, saved.get());
            assertFalse(hud.isDirty());
            assertFalse(export.exists());
            assertTrue(file.parent().child(hud.asset().documentId).readString().contains("413"));
        });
    }

    @Test
    public void failedDeliveryKeepsTheHudAndInactiveSceneSavedAndLeavesOldGameAlone() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var service = studio.getSceneService();
            var export = root.child("target");
            ProjectConfig.getInstance().exportRootPathDir = export.path();
            var scene = (SceneEditorDocument) studio.getEditorDocumentManager().activeDocument();
            translate(scene, 235);
            service.saveAndExportWithProgress(null, () -> {}, failure -> {
                throw new AssertionError(failure);
            });
            var prior = contents(export);
            var hud = studio.openHudScreen("hud/Screen");
            hud.editSession().edit("Resize", candidate -> {
                candidate.root.actor.width = 426;
                return candidate;
            });
            translate(scene, 286);
            var errors = new ArrayList<Throwable>();
            service.saveAndExportWithProgress(null, () -> fail("Replaced without consent"), errors::add);
            assertEquals(1, errors.size());
            assertTrue(errors.getFirst().getMessage().contains("Documents saved"));
            assertEquals(prior, contents(export));
            assertFalse(hud.isDirty());
            assertFalse(scene.isDirty());
            assertTrue(file.parent().child(hud.asset().documentId).readString().contains("426"));
            assertEquals(286, savedX(file.parent().child("scenes/scene2.json")), 0);
            assertSame(hud, studio.getEditorDocumentManager().activeDocument());
        });
    }

    @Test
    public void collisionBetweenHudFilesStopsBeforeTheFirstSceneOrBackup() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var docs = studio.getEditorDocumentManager();
            var active = (SceneEditorDocument) docs.activeDocument();
            translate(active, 220);
            var hud = studio.openHudScreen("hud/Screen");
            docs.openHudScreen(new games.pixscape.studio.document.HudScreenEditorDocument(
                "hud/Other", "Other", hud.asset(), hud.document()));
            hud.editSession().edit("Resize", candidate -> {
                candidate.root.actor.width = 219;
                return candidate;
            });
            var before = contents(file.parent());
            var failure = assertThrows(IllegalStateException.class, studio::saveAllDirtyDocuments);
            assertTrue(failure.getMessage(), failure.getMessage().contains("also used"));
            assertEquals(before, contents(file.parent()));
            assertFalse(docs.requestClose(hud.key()));
            choose(studio, "Unsaved HUD", "Yes");
            assertEquals(before, contents(file.parent()));
            assertSame(hud, docs.find(hud.key()));
            assertTrue(hud.isDirty());
            assertTrue(active.isDirty());
        });
    }

    @Test
    public void menuAndShiftShortcutSaveBothDocumentsOnceWithoutSwitching() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var docs = studio.getEditorDocumentManager();
            var scene = (SceneEditorDocument) docs.activeDocument();
            var hud = studio.openHudScreen("hud/Screen");
            var menu = (TopMenuBar) field(studio, "topMenuBar");
            menu.beginProject();
            var item = (Button) field(menu, "saveAll");
            assertFalse(item.isDisabled());
            var pending = new ConcurrentLinkedQueue<Runnable>();
            Input input = Gdx.input;
            Application app = Gdx.app;
            try {
                Gdx.app = (Application) Proxy.newProxyInstance(Application.class.getClassLoader(),
                    new Class<?>[]{Application.class}, (proxy, method, args) -> {
                        if (method.getName().equals("postRunnable")) {
                            pending.add((Runnable) args[0]);
                            return null;
                        }
                        return method.invoke(app, args);
                    });
                Gdx.input = (Input) Proxy.newProxyInstance(Input.class.getClassLoader(),
                    new Class<?>[]{Input.class}, (proxy, method, args) -> {
                        if (method.getName().equals("isKeyPressed")) {
                            return (int) args[0] == Input.Keys.SHIFT_LEFT || (int) args[0] == Input.Keys.CONTROL_LEFT;
                        }
                        return method.invoke(input, args);
                    });
                for (int i = 0; i < 2; i++) {
                    int x = 225 + i;
                    translate(scene, x);
                    hud.editSession().edit("Resize", candidate -> {
                        candidate.root.actor.width = x;
                        return candidate;
                    });
                    if (i == 0) {
                        studio.getUiStage().setKeyboardFocus(null);
                        assertTrue(studio.getUiStage().keyDown(Input.Keys.S));
                    } else {
                        item.fire(new ChangeListener.ChangeEvent());
                    }
                    for (int frame = 0; frame < 20; frame++) {
                        for (int count = pending.size(); count > 0; count--) {
                            pending.remove().run();
                        }
                        studio.getUiStage().act(.1f);
                    }
                    assertSame(hud, docs.activeDocument());
                    assertFalse(hud.isDirty());
                    assertFalse(scene.isDirty());
                    var json = file.parent().child("scenes/scene2.json");
                    assertEquals(x, savedX(json), 0);
                    assertEquals(i == 0 ? 202 : 225, savedX(json.sibling("scene2.json.bak")), 0);
                    assertTrue(file.parent().child(hud.asset().documentId).readString().contains("" + x));
                }
            } finally {
                Gdx.input = input;
                Gdx.app = app;
            }
        });
    }

    private static void color(FileHandle file, int rgba) {
        Pixmap p = new Pixmap(16, 16, Pixmap.Format.RGBA8888);
        p.setColor(rgba);
        p.fill();
        PixmapIO.writePNG(file, p);
        p.dispose();
    }

    private static int sprite(FileHandle scene) {
        for (var entry : new JsonReader().parse(scene).get("entities")) {
            var ref = entry.get("components").get("AssetRefComponent");
            if (ref != null && ref.has("assetId")) {
                return ref.getInt("assetId");
            }
        }
        throw new AssertionError(scene.readString().substring(0, 320));
    }

    @Test
    public void exportSavesTheInactiveDraftAndPacksItsActualPixels() throws Exception {
        checkDelivery(false, false);
    }

    @Test
    public void discardingAnAlreadyPackedDraftRestoresTheSavedPixels() throws Exception {
        checkDelivery(true, false);
    }

    @Test
    public void saveDuringPackingThenDiscardAnotherDraftKeepsTheMiddleRevision() throws Exception {
        checkDelivery(true, true);
    }

    @Test
    public void discardWhileZIsStillInFlightRejectsItsLatePublication() throws Exception {
        checkDelivery(true, true, true);
    }

    private static void checkDelivery(boolean discard, boolean saveDuringPack) throws Exception {
        checkDelivery(discard, saveDuringPack, false);
    }

    @Test
    public void previewUsesTheDraftBehindADotRelativeScenePath() throws Exception {
        checkDelivery(true, false, false, "./scene1.json");
    }

    @Test
    public void aNestedSceneKeepsItsOwnSourceEvenWithAnOldRootFile() throws Exception {
        checkDelivery(true, false, false, "chapter/scene1.json");
    }

    private static void checkDelivery(boolean discard, boolean saveDuringPack, boolean late) throws Exception {
        checkDelivery(discard, saveDuringPack, late, "scene1.json");
    }

    private static void checkDelivery(boolean discard, boolean saveDuringPack, boolean late, String source) throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("private"));
            var project = file.parent();
            var json = project.child("scenes/" + source);
            if (!source.equals("scene1.json")) {
                var original = project.child("scenes/scene1.json");
                if (!json.exists()) {
                    original.copyTo(json);
                }
                var cfg = ProjectConfig.ProjectIO.loadProject(file);
                cfg.getCurrentSceneMeta().file = source;
                ProjectConfig.ProjectIO.saveProject(cfg, file);
            }
            var xName = "X__a" + AssetMetaDatabase.load(project.child("assets.json")).nextId();
            int x = addImage(project, xName, 16, 16);
            var yName = "Y__a" + AssetMetaDatabase.load(project.child("assets.json")).nextId();
            int y = addImage(project, yName, 16, 16);
            color(project.child("orig/images/" + xName + ".png"), 0xff0000ff);
            color(project.child("orig/images/" + yName + ".png"), 0x0000ffff);
            var zName = "Z__a" + AssetMetaDatabase.load(project.child("assets.json")).nextId();
            int z = addImage(project, zName, 16, 16);
            color(project.child("orig/images/" + zName + ".png"), 0x00ff00ff);
            open(studio, file);
            var service = studio.getSceneService();
            var docs = studio.getEditorDocumentManager();
            var aKey = docs.activeKey();
            var a = studio.getSceneEditorContext();
            var canvas = studio.getCanvas();
            var tag = a.sceneIdentity();
            int id = canvas.getEditorOps().createStandaloneSprite(xName + ".png", 30, 50);
            studio.render();
            SceneClipboardGlTest.awaitAtlas(studio);
            var refs = a.world().getMapper(AssetRefComponent.class);
            assertEquals(x, refs.get(id).assetId);
            service.saveProjectAndCurrentScene();
            var descriptor = project.child("atlases/" + tag + ".atlas");
            assertEquals(x, sprite(json));
            assertTrue(descriptor.readString().contains(xName));
            service.createNewScene("B");
            var bKey = docs.activeKey();
            assertTrue(docs.activate(aKey));
            var h = a.historyManager();
            var atlas = canvas.getAtlasService();
            java.util.function.IntConsumer replace = asset -> {
                h.execute(new ReplaceSpriteTextureCommand(a.world(), h.historyIds(), id, asset,
                    canvas.getAssetVisualResolver(), service::getAssetMeta, entity -> {
                        var snapshot = canvas.getGpuSnapshotManager();
                        if (snapshot != null) {
                            snapshot.markDirty(tag, "sprite-texture-replacement");
                        }
                        service.refreshSceneTextureAtlas(a.world(), a.sceneMeta(), tag);
                    }));
                if (!late || asset != z) {
                    studio.render();
                }
            };
            long prior = atlas.publicationRevision(tag);
            replace.accept(y);
            if (saveDuringPack) {
                service.saveProjectAndCurrentScene();
                assertEquals(y, sprite(json));
                replace.accept(z);
            }
            if (late) {
                var ready = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var coordinator = (AsyncAtlasRepackCoordinator<?>) field(atlas, "repackCoordinator");
                var executions = new AtomicInteger();
                SceneAtlasSaveGlTest.intercept(coordinator, ready, release, executions, SceneAtlasSaveGlTest.Arrival.ACTIVE);
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
                long generation = atlas.currentPackGeneration();
                try {
                    do {
                        atlas.updateAsyncPack();
                        assertTrue("Z preparation timed out", System.nanoTime() < deadline);
                    } while (!ready.await(5, TimeUnit.MILLISECONDS));
                    assertTrue(atlas.ownsPendingPack(a, generation));
                    assertTrue(docs.activate(bKey));
                    assertFalse(docs.requestClose(aKey));
                    choose(studio, "Unsaved Scene", "No");
                    assertTrue(a.isDisposed());
                } finally {
                    release.countDown();
                }
                while (atlas.isPackInProgress()) {
                    assertTrue("Z did not finish", System.nanoTime() < deadline);
                    Thread.sleep(5);
                }
                atlas.applyIfPackReady();
                assertEquals(1, executions.get());
                assertEquals(prior, atlas.publicationRevision(tag));
                assertFalse(descriptor.readString().contains(zName));
                assertEquals(y, sprite(json));
                var output = root.child("recovery");
                ProjectConfig.getInstance().exportRootPathDir = output.path();
                var success = new AtomicInteger();
                service.saveAndExportWithProgress(null, success::incrementAndGet, error -> {
                    throw new AssertionError(error);
                });
                assertEquals(1, success.get());
                assertPixels(output.child("pixscape-project"), tag, yName, 0x0000ffff);
                return;
            }
            SceneClipboardGlTest.awaitAtlas(studio);
            assertTrue(a.isDirty());
            assertEquals(saveDuringPack ? z : y, refs.get(id).assetId);
            assertEquals(saveDuringPack ? y : x, sprite(json));
            assertTrue(atlas.publicationRevision(tag) > prior);
            assertTrue(descriptor.readString(), descriptor.readString().contains(saveDuringPack ? zName : yName));
            assertFalse(descriptor.readString().contains(xName));
            assertTrue(docs.activate(bKey));
            service.saveProjectAndCurrentScene();
            assertTrue(a.isDirty());
            assertEquals(saveDuringPack ? y : x, sprite(json));
            if (discard) {
                try (var player = new HtmlPlayer(studio)) {
                    var before = contents(project);
                    player.launch();
                    var workspace = field(studio.getBottomBar(), "workspace");
                    var game = ((FileHandle) field(workspace, "root")).child("pixscape-project");
                    assertEquals(saveDuringPack ? z : y, sprite(game.child("scenes/" + tag + ".json")));
                    assertPixels(game, tag, saveDuringPack ? zName : yName, saveDuringPack ? 0x00ff00ff : 0x0000ffff);
                    assertTrue(player.read("atlases/" + tag + ".atlas").contains(saveDuringPack ? zName : yName));
                    assertEquals(before, contents(project));
                    assertTrue(a.isDirty());
                    assertFalse(docs.requestClose(aKey));
                    choose(studio, "Unsaved Scene", "No");
                    player.launch();
                    assertEquals(saveDuringPack ? y : x, sprite(game.child("scenes/" + tag + ".json")));
                    assertPixels(game, tag, saveDuringPack ? yName : xName, saveDuringPack ? 0x0000ffff : 0xff0000ff);
                    assertTrue(player.read("atlases/" + tag + ".atlas").contains(saveDuringPack ? yName : xName));
                    assertEquals("B", new JsonReader().parse(player.read("project.json")).getString("currentSceneName"));
                }
            }
            var output = root.child("dedicated");
            ProjectConfig.getInstance().exportRootPathDir = output.path();
            var success = new AtomicInteger();
            java.util.function.Consumer<Throwable> fail = failure -> {
                throw new AssertionError(failure);
            };
            service.saveAndExportWithProgress(null, success::incrementAndGet, fail);
            assertEquals(1, success.get());
            boolean useX = discard && !saveDuringPack;
            int expected = useX ? x : y;
            String name = useX ? xName : yName;
            assertEquals(expected, sprite(json));
            var runtime = output.child("pixscape-project");
            assertFalse(runtime.child(".tmp").exists());
            assertEquals(expected, sprite(runtime.child("scenes/" + tag + ".json")));
            assertPixels(runtime, tag, name, useX ? 0xff0000ff : 0x0000ffff);
            var projectFile = runtime.child("project.json");
            var time = projectFile.lastModified();
            service.saveAndExportWithProgress(null, success::incrementAndGet, fail);
            assertEquals(2, success.get());
            assertEquals(time, projectFile.lastModified());
            var image = project.child("orig/images/" + name + ".png");
            long oldTime = image.lastModified();
            color(image, 0xffff00ff);
            assertTrue(image.file().setLastModified(oldTime));
            var before = contents(runtime);
            var refusal = new AtomicInteger();
            service.saveAndExportWithProgress(null, success::incrementAndGet, error -> {
                assertTrue(error.toString(), error.getMessage().contains("Confirm"));
                refusal.incrementAndGet();
            });
            assertEquals(1, refusal.get());
            assertEquals(before, contents(runtime));
            ProjectConfig.getInstance().exportRootPathDir = root.child("other").path();
            service.saveAndExportWithProgress(null, success::incrementAndGet, fail);
            assertEquals(3, success.get());
            assertPixels(root.child("other/pixscape-project"), tag, name, 0xffff00ff);
        });
    }

    private static void assertPixels(FileHandle runtime, String tag, String name, int rgba) {
        FileHandle atlas = runtime.child("atlases/" + tag + ".atlas");
        var data = new TextureAtlasData(atlas, atlas.parent(), false);
        for (var region : data.getRegions()) {
            if (name.equals(region.name)) {
                Pixmap pixels = new Pixmap(region.page.textureFile);
                try {
                    assertEquals(rgba, pixels.getPixel(region.left + 2, region.top + 2));
                } finally {
                    pixels.dispose();
                }
                return;
            }
        }
        fail("Missing region " + name + " in " + atlas.readString());
    }

    private static TransformComponent transform(SceneEditorDocument document) {
        var world = document.context().world();
        return world.getMapper(TransformComponent.class)
                .get(SceneClipboardGlTest.only(world, TransformComponent.class));
    }

    private static int translate(SceneEditorDocument document, int x) {
        var context = document.context();
        var history = context.historyManager();
        int id = SceneClipboardGlTest.only(context.world(), TransformComponent.class);
        context.selectionService().selectOnly(id);
        var before = EditTransformCommand.Snapshot.capture(transform(document));
        history.execute(new EditTransformCommand(context.world(), history.historyIds(),
                id, TransformOp.MOVE, before, before.withX(x)));
        assertEquals(x, transform(document).x, 0);
        return id;
    }

    private static float savedX(FileHandle scene) {
        for (var entry : new JsonReader().parse(scene).get("entities")) {
            var transform = entry.get("components").get("TransformComponent");
            if (transform != null) {
                return transform.getFloat("x");
            }
        }
        throw new AssertionError("Missing saved transform");
    }

    @Test
    public void undoAfterPartialSaveStillNeedsARealSave() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var docs = studio.getEditorDocumentManager();
            var second = (SceneEditorDocument) docs.activeDocument();
            var first = docs.documents().stream().filter(doc -> doc != second).findFirst().orElseThrow();
            var history = second.context().historyManager();
            var scene = file.parent().child("scenes/scene2.json");
            var before = file.readBytes();
            var service = studio.getSceneService();
            assertFalse(second.isDirty());
            assertFalse(first.isDirty());
            assertEquals(202, savedX(scene), 0);
            translate(second, 203);
            var sceneBlock = scene.sibling(".scene2.json.tmp");
            sceneBlock.child("occupied").writeString("block", false);
            assertThrows(RuntimeException.class, service::saveProjectAndCurrentScene);
            assertEquals(202, savedX(scene), 0);
            history.undo();
            assertFalse(second.isDirty());
            assertTrue(sceneBlock.deleteDirectory());
            int id = translate(second, 218);

            var projectBlock = file.sibling(".project.json.tmp");
            projectBlock.child("occupied").writeString("block", false);
            var partial = assertThrows(IllegalStateException.class, service::saveProjectAndCurrentScene);
            assertTrue(partial.getMessage(), partial.getMessage().contains("Scene file written"));
            assertNotNull(partial.getCause());
            assertArrayEquals(before, file.readBytes());
            assertEquals(218, savedX(scene), 0);
            history.undo();
            assertEquals(202, transform(second).x, 0);
            assertEquals(218, savedX(scene), 0);
            assertTrue("Undo must not validate the stale save cursor", second.isDirty());
            assertFalse(first.isDirty());
            assertEquals(id, second.context().selectionService().getValidFirstSelectedEntityId());
            assertTrue(history.canRedo());
            assertFalse(docs.requestClose(second.key()));
            choose(studio, "Unsaved Scene", "Cancel");
            assertSame(second, docs.activeDocument());
            assertTrue(history.canRedo());
            assertTrue(service.requiresSaveBeforeLeavingCurrentScene());
            assertFalse(studio.isPreviewActive());
            assertFalse(file.parent().child("export/pixscape-project").exists());
            assertTrue(second.isDirty());
            assertFalse(first.isDirty());
            assertTrue(projectBlock.deleteDirectory());
            service.saveProjectAndCurrentScene();
            assertFalse(second.isDirty());
            assertTrue(history.canRedo());
            assertEquals(202, savedX(scene), 0);
            service.unloadProjectToEmptyEditor();
            open(studio, file);
            assertScene(studio, "B", "scene2.json", "second", 202);
        });
    }

    @Test
    public void htmlUsesTheLinkedHudDraftAndRejectsAnOldUrlWithoutSaving() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("hud"));
            open(studio, file);
            var cfg = ProjectConfig.getInstance();
            cfg.previewTarget = PreviewTarget.HTML;
            cfg.exportRootPathDir = null;
            var docs = studio.getEditorDocumentManager();
            var scene = (SceneEditorDocument) docs.activeDocument();
            var associations = (SceneHudAssociationService) field(studio, "sceneHudAssociationService");
            assertTrue(associations.associate(scene, "hud/Screen"));
            var hud = studio.openHudScreen("hud/Screen");
            // Finish the independent association pack before probing Preview and tearing down this project.
            var worker = (games.pixscape.studio.service.runtimeavailability.SceneHudRuntimePreparationService)
                    field(studio, "sceneHudRuntimePreparationService");
            String tag = scene.context().sceneIdentity();
            worker.ensureSceneRequested(tag);
            long deadline = System.nanoTime() + 30000000000L;
            while (worker.publishedGeneration(tag) == 0 && System.nanoTime() < deadline) {
                worker.update();
                Thread.sleep(5);
            }
            assertTrue(worker.publishedGeneration(tag) > 0);
            var width = new SimpleFloatField().bind(() -> hud.document().root.actor.width,
                    value -> hud.editSession().edit("Resize root", candidate -> {
                        candidate.root.actor.width = value;
                        return candidate;
                    }));
            studio.getUiStage().addActor(width);
            studio.getUiStage().setKeyboardFocus(width);
            width.setText("413");
            try (var player = new HtmlPlayer(studio)) {
                player.run(() -> {}, null);
                assertNotNull(player.url);
                assertTrue(player.read("hud/Screen.json").contains("413"));
                assertTrue(hud.editSession().undo());
                assertTrue(hud.editSession().redo());
            }
            width.remove();
            int history = hud.editSession().historySize();
            assertTrue(docs.activate(scene.key()));
            var original = file.readBytes();
            var originalHud = file.parent().child(hud.asset().documentId).readBytes();
            try (var player = new HtmlPlayer(studio)) {
                URI first = player.launch();
                assertFalse(player.get(first.resolve("assets/assets.txt")).body().contains("/.tmp"));
                assertTrue(player.read("hud/Screen.json").contains("413"));
                var manifest = player.read("project.json");
                assertTrue(manifest.contains(cfg.getCurrentSceneName()));
                cfg.exportRootPathDir = file.path();
                URI next = player.launch();
                assertNotEquals(first.getPath(), next.getPath());
                assertEquals(404, player.get(next.resolve(first.getPath() + "assets/assets.txt")).statusCode());
                assertTrue(player.read("hud/Screen.json").contains("413"));
            }
            assertArrayEquals(original, file.readBytes());
            assertArrayEquals(originalHud, file.parent().child(hud.asset().documentId).readBytes());
            assertTrue(scene.isDirty());
            assertTrue(hud.isDirty());
            assertEquals(history, hud.editSession().historySize());
            assertEquals(413, hud.document().root.actor.width, 0);
            assertSame(scene, docs.activeDocument());
        });
    }

    @Test
    public void previewIncludesPendingCreationAndRemovalBeforeTheNextEditorFrame() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = twoScenes(studio, root);
            var scene = (SceneEditorDocument) studio.getEditorDocumentManager().activeDocument();
            var context = scene.context();
            var saved = file.parent().child("scenes/scene2.json").readBytes();
            studio.getCanvas().getEditorOps().createGameObject(314, 772);
            long frames = context.processedFrameCount();
            try (var player = new HtmlPlayer(studio)) {
                player.launch();
                assertTrue(player.read("scenes/scene2.json").contains("772"));
                assertTrue(scene.isDirty());
                context.historyManager().undo();
                player.launch();
                assertFalse(player.read("scenes/scene2.json").contains("772"));
                assertFalse(scene.isDirty());
                context.historyManager().redo();
                studio.getSceneService().changeSceneNow("A");
                int attachments = context.attachCount();
                player.launch();
                assertTrue(player.read("scenes/scene2.json").contains("772"));
                assertTrue(scene.isDirty());
                assertEquals(attachments, context.attachCount());
            }
            assertEquals(frames, context.processedFrameCount());
            assertArrayEquals(saved, file.parent().child("scenes/scene2.json").readBytes());
        });
    }

    @Test
    public void previewPreservesUnchangedRoundedInputAndRedoInHudInspector() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("free"));
            open(studio, file);
            var hud = studio.openHudScreen("hud/Screen");
            hud.editSession().edit("Add child", candidate -> {
                var placement = new HudFreePlacement();
                placement.offsetX = 1.25f;
                candidate = new HudDocumentV1(new HudNode("root", HudNodeKind.GROUP));
                candidate.root.children.add(HudChild.free(new HudNode("child", HudNodeKind.GROUP), placement));
                return candidate;
            });
            hud.editSession().edit("Move", candidate -> {
                candidate.root.children.get(0).free.offsetX = 9;
                return candidate;
            });
            assertTrue(hud.editSession().undo());
            studio.getHudEditorSession().selectNode("child");
            var view = new HudInspectorView(studio.getHudEditorSession());
            studio.getUiStage().addActor(view);
            SimpleFloatField number = view.findActor("hudOffsetXField");
            assertEquals("1", number.getText());
            studio.getUiStage().setKeyboardFocus(number);
            ProjectConfig.getInstance().previewTarget = PreviewTarget.HTML;
            try (var player = new HtmlPlayer(studio)) {
                player.run(() -> {}, null);
                assertNotNull(player.url);
            }
            assertEquals(1.25f, hud.document().root.children.get(0).free.offsetX, 0);
            assertTrue(hud.editSession().redo());
            view.remove();
        });
    }

    @Test
    public void previewRejectsReimportedPixelsWithIdenticalCatalogAndOnlyHudOpen() throws Exception {
        checkReimport(false);
    }

    @Test
    public void previewCannotReusePixelsCapturedBetweenTwoReimports() throws Exception {
        checkReimport(true);
    }

    private static void checkReimport(boolean roundTrip) throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("tiles"));
            open(studio, file);
            var service = studio.getSceneService();
            var docs = studio.getEditorDocumentManager();
            var key = docs.activeKey();
            var cfg = ProjectConfig.getInstance();
            var tag = cfg.canonicalSceneTagCurrent();
            var source = root.child("source/water");
            var png = source.child("a.png");
            source.mkdirs();
            color(png, 0xff0000ff);
            var first = service.applyTilesetImportPlan(service.prepareTilesetDirectoryImport(source, null, -1));
            int id = first.localTileAssetIds().get(0);
            var db = service.activeAssetMetaDatabase();
            var tile = file.parent().child(db.findById(id).sourceRelPath());
            var name = tile.nameWithoutExtension();
            var availability = new games.pixscape.studio.service.runtimeavailability.RuntimeAvailabilityService();
            assertTrue(availability.addTiledTile(cfg.getCurrentSceneMeta(), id));
            studio.render();
            SceneClipboardGlTest.awaitAtlas(studio);
            service.saveProjectAndCurrentScene();
            var hud = studio.openHudScreen("hud/Screen");
            assertTrue(docs.requestClose(key));
            assertEquals(java.util.List.of(hud), docs.documents());
            assertSame(hud, docs.activeDocument());
            var registry = file.sibling("assets.json");
            var before = registry.readBytes();
            if (roundTrip) {
                var ui = Thread.currentThread();
                var armed = new java.util.concurrent.atomic.AtomicBoolean(true);
                java.util.function.IntConsumer importOnUi = rgba -> {
                    var done = new java.util.concurrent.CompletableFuture<Void>();
                    Gdx.app.postRunnable(() -> {
                        try {
                            color(png, rgba);
                            var plan = service.prepareTilesetDirectoryImport(source, null, first.tilesetAssetId());
                            assertEquals(id, service.applyTilesetImportPlan(plan).localTileAssetIds().get(0).intValue());
                            assertArrayEquals(before, registry.readBytes());
                            assertSame(db, service.activeAssetMetaDatabase());
                            assertArrayEquals(png.readBytes(), tile.readBytes());
                            done.complete(null);
                        } catch (Throwable error) {
                            done.completeExceptionally(error);
                        }
                    });
                    done.orTimeout(15, TimeUnit.SECONDS).join();
                };
                var files = Gdx.files;
                try (var player = new HtmlPlayer(studio)) {
                    cfg.previewTarget = PreviewTarget.HTML;
                    studio.getUiStage().setKeyboardFocus(null);
                    // Let the real export copy blue between two inspections of the same red tile.
                    Gdx.files = (com.badlogic.gdx.Files) Proxy.newProxyInstance(com.badlogic.gdx.Files.class.getClassLoader(),
                            new Class<?>[]{com.badlogic.gdx.Files.class}, (proxy, method, args) -> {
                                var value = method.invoke(files, args);
                                if (!method.getName().equals("absolute") || !(value instanceof FileHandle dir)
                                        || !dir.file().equals(file.parent().file())) {
                                    return value;
                                }
                                return new FileHandle(dir.file()) {
                                    @Override
                                    public FileHandle child(String n) {
                                        var actual = super.child(n);
                                        if (!actual.file().equals(tile.file())) {
                                            return actual;
                                        }
                                        return new FileHandle(actual.file()) {
                                            @Override
                                            public void copyTo(FileHandle dest) {
                                                if (Thread.currentThread() == ui || !armed.compareAndSet(true, false)) {
                                                    super.copyTo(dest);
                                                    return;
                                                }
                                                importOnUi.accept(0x0000ffff);
                                                super.copyTo(dest);
                                                importOnUi.accept(0xff0000ff);
                                            }
                                        };
                                    }
                                };
                            });
                    try {
                        player.refuse(() -> {}, "changed");
                    } finally {
                        Gdx.files = files;
                    }
                    assertFalse(armed.get());
                    var workspace = field(studio.getBottomBar(), "workspace");
                    var game = ((FileHandle) field(workspace, "root")).child("pixscape-project");
                    assertPixels(game, tag, name, 0x0000ffff);
                    assertArrayEquals(png.readBytes(), tile.readBytes());
                    player.launch();
                    assertPixels(game, tag, name, 0xff0000ff);
                    studio.getBottomBar().closePreviewProject();
                    assertFalse(game.parent().exists());
                }
                return;
            }
            color(png, 0x0000ffff);
            var plan = service.prepareTilesetDirectoryImport(source, null, first.tilesetAssetId());
            try (var player = new HtmlPlayer(studio)) {
                player.launch();
                var workspace = field(studio.getBottomBar(), "workspace");
                var game = ((FileHandle) field(workspace, "root")).child("pixscape-project");
                assertPixels(game, tag, name, 0xff0000ff);
                var pending = workspace.getClass().getDeclaredField("pending");
                pending.setAccessible(true);
                player.refuse(() -> {
                    try {
                        ((java.util.concurrent.CompletableFuture<?>) pending.get(workspace)).join();
                    } catch (IllegalAccessException error) {
                        throw new AssertionError(error);
                    }
                    var result = service.applyTilesetImportPlan(plan);
                    assertEquals(id, result.localTileAssetIds().get(0).intValue());
                    assertSame(db, service.activeAssetMetaDatabase());
                    assertArrayEquals(before, registry.readBytes());
                    assertArrayEquals(png.readBytes(), tile.readBytes());
                    assertEquals(java.util.List.of(hud), docs.documents());
                }, "changed");
                assertPixels(game, tag, name, 0xff0000ff);
                player.launch();
                assertPixels(game, tag, name, 0x0000ffff);
            }
        });
    }

    @Test
    public void previewRefusesAnImportAtClickOrBeforeLaunchAndCanRetry() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("busy"));
            open(studio, file);
            var service = studio.getSceneService();
            var busy = service.getClass().getDeclaredField("tilesetImportInProgress");
            busy.setAccessible(true);
            try (var player = new HtmlPlayer(studio)) {
                player.launch();
                try {
                    busy.setBoolean(service, true);
                    player.refuse(() -> {}, "tileset import");
                    busy.setBoolean(service, false);
                    player.refuse(() -> {
                        try {
                            busy.setBoolean(service, true);
                        } catch (IllegalAccessException error) {
                            throw new AssertionError(error);
                        }
                    }, "changed");
                } finally {
                    busy.setBoolean(service, false);
                }
                player.launch();
            }
        });
    }

    @Test
    public void previewRefusesPropertyChangeBeforeTheLaunchCallback() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("tile-revision"));
            var tiles = tileFixtures(file.parent());
            open(studio, file);
            var service = studio.getSceneService();
            int id = service.createEmptyTileAnimation("Pending");
            service.insertTileAnimationFrames(id, 0, tiles);
            var db = service.getAssetMetaDatabase();
            var tile = (games.pixscape.studio.asset.TileAssetMeta) db.findById(tiles[0]);
            var changed = tile.properties.copy();
            changed.putInt("cost", 7);
            var edit = new games.pixscape.studio.history.commands.EditTilePropertiesCommand(db, tiles[0], changed,
                () -> file.parent().child("assets.json"), studio.getCanvas()::publishAssetMetaDatabase);
            try (var player = new HtmlPlayer(studio)) {
                player.launch();
                var workspace = field(studio.getBottomBar(), "workspace");
                var pending = workspace.getClass().getDeclaredField("pending");
                pending.setAccessible(true);
                player.refuse(() -> {
                    try {
                        ((java.util.concurrent.CompletableFuture<?>) pending.get(workspace)).join();
                    } catch (IllegalAccessException error) {
                        throw new AssertionError(error);
                    }
                    edit.redo();
                }, "changed");
                assertSame(db, service.getAssetMetaDatabase());
                player.launch();
            }
        });
    }

    @Test
    public void previewRefusesATileCatalogChangeBeforeTheLaunchCallback() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("tile-revision"));
            var tiles = tileFixtures(file.parent());
            open(studio, file);
            var service = studio.getSceneService();
            int id = service.createEmptyTileAnimation("Pending");
            service.insertTileAnimationFrames(id, 0, tiles);
            long revision = service.tileAnimationHistory().getMutationRevision();
            try (var player = new HtmlPlayer(studio)) {
                player.launch();
                var workspace = field(studio.getBottomBar(), "workspace");
                var pending = workspace.getClass().getDeclaredField("pending");
                pending.setAccessible(true);
                player.refuse(() -> {
                    try {
                        ((java.util.concurrent.CompletableFuture<?>) pending.get(workspace)).join();
                    } catch (IllegalAccessException error) {
                        throw new AssertionError(error);
                    }
                    service.updateTileAnimationFrameDuration(id, 0, 371);
                }, "changed");
                assertTrue(service.tileAnimationHistory().getMutationRevision() > revision);
                player.launch();
            }
        });
    }

    @Test
    public void previewReportsAnIncompatibleSkinOnceAndKeepsThePreviousOutput() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("hud"));
            open(studio, file);
            try (var player = new HtmlPlayer(studio)) {
                player.launch();
                var workspace = field(studio.getBottomBar(), "workspace");
                var output = ((FileHandle) field(workspace, "root")).child("pixscape-project");
                var before = contents(output);
                var hud = studio.openHudScreen("hud/Screen");
                hud.editSession().edit("Resize", doc -> {
                    doc.root.actor.width = 426;
                    return doc;
                });
                var asset = new games.pixscape.runtime.hud.HudScreenAsset();
                asset.documentId = "hud/menu.json";
                asset.skinId = "orig/skins/2/theme.json";
                var label = new HudNode("label", HudNodeKind.LABEL);
                label.label = new games.pixscape.runtime.hud.document.HudLabelData();
                label.label.text = "Score";
                label.label.styleName = "default";
                var group = new HudNode("root", HudNodeKind.GROUP);
                group.children.add(HudChild.free(label, new HudFreePlacement()));
                var menu = new games.pixscape.studio.document.HudScreenEditorDocument(
                    "hud/menu", "menu", asset, new HudDocumentV1(group));
                new games.pixscape.studio.service.hud.HudDocumentPersistenceService().save(file.parent(), menu);
                var skin = file.parent().child("orig/skins/2");
                color(skin.child("source.png"), 0xffffffff);
                skin.child("theme.atlas").writeString("source.png\nsize: 16, 16\nformat: RGBA8888\n"
                    + "filter: Linear, Linear\nrepeat: none\npma: true\npanel\n  bounds: 0, 0, 4, 4\n  index: -1\n", false);
                var author = contents(file.parent());
                player.refuse(() -> {}, "straight-alpha");
                assertTrue(hud.isDirty());
                assertEquals(before, contents(output));
                assertEquals(author, contents(file.parent()));
                assertEquals(0, output.sibling(".tmp").list().length);
            }
        });
    }

    @Test
    public void previewPreservesInvalidTextAndRejectsLateRevisionsAndPrivateWriteFailures() throws Exception {
        withStudio(800, (studio, root) -> {
            twoScenes(studio, root);
            var active = (SceneEditorDocument) studio.getEditorDocumentManager().activeDocument();
            var stage = studio.getUiStage();
            var number = new SimpleFloatField().bind(() -> 1f, n -> fail("invalid input accepted"));
            stage.addActor(number);
            stage.setKeyboardFocus(number);
            number.setText("-");
            preview(studio);
            assertSame(number, stage.getKeyboardFocus());
            assertEquals("-", number.getText());
            var workspace = field(studio.getBottomBar(), "workspace");
            assertNull(field(workspace, "root"));
            number.setText("1");
            stage.setKeyboardFocus(null);
            number.bind(() -> 1.23456f, n -> fail("Preview rounded a focused value"));
            assertTrue(number.acceptForPreview(true));
            number.remove();

            var position = new games.pixscape.studio.ui.widget.FloatField(
                active.context().world(), id -> 1.23456f, id -> true).setDisplayDecimals(2);
            position.setApplier((id, value) -> fail("Focus loss rounded a position"));
            position.setEntityId(studio.getCanvas().getLayerService().getLayerEntity(0));
            stage.addActor(position);
            stage.setKeyboardFocus(position);
            try (var player = new HtmlPlayer(studio)) {
                ProjectConfig.getInstance().previewTarget = PreviewTarget.HTML;
                player.run(() -> {}, null);
                assertNotNull(player.url);
                assertNull(stage.getKeyboardFocus());
                position.remove();
                translate(active, 288);
                player.refuse(() -> translate(active, 290), "changed");
                var block = ((FileHandle) field(workspace, "root")).child(".tmp");
                assertFalse(block.exists());
                block.writeString("do not replace", false);
                player.refuse(() -> {}, ".tmp");
                assertEquals("do not replace", block.readString());
                assertTrue(block.delete());
                player.launch();
                assertEquals(290, transform(active).x, .001f);
                assertTrue(active.isDirty());
            }
        });
    }

    /** Shared with the animation drop GL check. The real button serves an unsaved revision. */
    public static String previewAnimations(StudioApplicationAdapter studio) throws Exception {
        var config = ProjectConfig.getInstance();
        var previous = config.previewTarget;
        try (var player = new HtmlPlayer(studio)) {
            player.launch();
            return player.read("animations.json");
        } finally {
            config.previewTarget = previous;
        }
    }

    private static final class HtmlPlayer implements AutoCloseable {
        private final StudioApplicationAdapter studio;
        private final Net network = Gdx.net;
        private final Application app = Gdx.app;
        private final HttpClient client = HttpClient.newHttpClient();
        private final ConcurrentLinkedQueue<Runnable> calls = new ConcurrentLinkedQueue<>();
        private URI url;

        HtmlPlayer(StudioApplicationAdapter studio) {
            this.studio = studio;
            Gdx.net = (Net) Proxy.newProxyInstance(Net.class.getClassLoader(), new Class<?>[]{Net.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("openURI")) {
                        url = URI.create((String) args[0]);
                        return true;
                    }
                    return method.invoke(network, args);
                });
            Gdx.app = (Application) Proxy.newProxyInstance(Application.class.getClassLoader(),
                new Class<?>[]{Application.class}, (proxy, method, args) -> {
                    if (method.getName().equals("postRunnable")) {
                        calls.add((Runnable) args[0]);
                        return null;
                    }
                    return method.invoke(app, args);
                });
        }

        URI launch() throws Exception {
            url = null;
            ProjectConfig.getInstance().previewTarget = PreviewTarget.HTML;
            studio.getUiStage().setKeyboardFocus(null);
            run(() -> {}, null);
            assertNotNull(url);
            return url;
        }

        void refuse(Runnable afterClick, String reason) throws Exception {
            url = null;
            run(afterClick, reason);
            assertNull(url);
            var warning = dialog(studio, "Preview failed");
            assertTrue(labels(warning), labels(warning).contains(reason));
            choose(studio, "Preview failed", "OK");
            for (int i = 0; i < 30 && warning.getStage() != null; i++) {
                studio.getUiStage().act(.05f);
            }
            assertNull(warning.getStage());
        }

        void run(Runnable afterClick, String reason) throws Exception {
            preview(studio);
            afterClick.run();
            long deadline = System.nanoTime() + 45000000000L;
            while (url == null && System.nanoTime() < deadline) {
                for (int i = calls.size(); i > 0; i--) {
                    calls.remove().run();
                }
                studio.getUiStage().act(.016f);
                for (var actor : studio.getUiStage().getActors()) {
                    if (actor instanceof Window window && window.getTitleLabel().getText().toString().contains("failed")) {
                        if (reason != null) {
                            return;
                        }
                        fail(labels(window));
                    }
                }
                Thread.sleep(5);
            }
        }

        HttpResponse<String> get(URI uri) throws Exception {
            return client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        String read(String relative) throws Exception {
            var response = get(url.resolve("assets/pixscape-project/" + relative));
            assertEquals(relative, 200, response.statusCode());
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            return response.body();
        }

        @Override
        public void close() {
            HtmlPreviewLauncher.stop();
            Gdx.net = network;
            Gdx.app = app;
            client.close();
        }
    }

    @Test
    public void anInternalPreviewFailureStillEscapesWithItsOriginalCause() {
        var bug = new IllegalStateException("Save selected HUD screen 'hud/Screen' before exporting runtime.");
        var propagated = assertThrows(IllegalStateException.class, () -> PreviewLaunchSupport.reportFailure(
                bug, (message, cause) -> fail("Unexpected refusal"), message -> fail("Unexpected dialog")));
        assertSame(bug, propagated);
    }

    private static void preview(StudioApplicationAdapter studio) throws Exception {
        var button = (Button) field(studio.getBottomBar(), "btnPreview");
        assertFalse(button.isDisabled());
        button.fire(new ChangeListener.ChangeEvent());
    }

    private static Window dialog(StudioApplicationAdapter studio, String title) {
        var matches = new ArrayList<Window>();
        for (Actor actor : studio.getUiStage().getActors()) {
            if (actor instanceof Window window && window.getTitleLabel().getText().toString().equals(title)) {
                matches.add(window);
            }
        }
        assertEquals(title, 1, matches.size());
        return matches.getFirst();
    }

    private static String labels(Actor actor) {
        if (actor instanceof Label label) {
            return label.getText().toString();
        }
        var result = new StringBuilder();
        if (actor instanceof Group group) {
            for (var child : group.getChildren()) {
                result.append(labels(child));
            }
        }
        return result.toString();
    }

    private static void choose(StudioApplicationAdapter studio, String title, String option) {
        var window = dialog(studio, title);
        var pending = new ArrayList<Actor>();
        pending.add(window);
        while (!pending.isEmpty()) {
            var actor = pending.removeLast();
            if (actor instanceof Button button && option.equalsIgnoreCase(labels(button))) {
                button.fire(new ChangeListener.ChangeEvent());
                studio.getUiStage().act(1f);
                return;
            }
            if (actor instanceof Group group) {
                for (var child : group.getChildren()) {
                    pending.add(child);
                }
            }
        }
        fail("No " + option + " button for " + title);
    }

    private static Map<String, String> contents(FileHandle directory) throws Exception {
        var result = new HashMap<String, String>();
        try (var files = Files.walk(directory.file().toPath())) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                result.put(file.toString(), Base64.getEncoder().encodeToString(Files.readAllBytes(file)));
            }
        }
        return result;
    }
}
