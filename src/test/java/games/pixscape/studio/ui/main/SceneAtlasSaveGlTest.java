package games.pixscape.studio.ui.main;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.studio.configuration.EditorSettings;
import games.pixscape.studio.service.atlas.AsyncAtlasRepackCoordinator;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

/** Real save steps, worker and GL publication, with the application runnable queue driven one frame at a time. */
public class SceneAtlasSaveGlTest {
    enum Arrival {
        QUEUED, ACTIVE, READY, PUBLISHED_DURING_SAVE, DISABLED, FAILED
    }

    @Test
    public void explicitExportIsIndependentOfEveryEditorPackStageIncludingFailure() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("atlas-save"));
            var db = games.pixscape.studio.asset.AssetMetaDatabase.load(file.parent().child("assets.json"));
            String region = "leaf__a" + db.nextId();
            addImage(file.parent(), region, 20, 20);
            open(studio, file);
            var canvas = studio.getCanvas();
            int sprite = canvas.getEditorOps().createStandaloneSprite(region + ".png", 30, 50);
            SceneClipboardGlTest.awaitAtlas(studio);
            studio.getSceneEditorContext().selectionService().selectOnly(sprite);
            assertTrue(canvas.getClipboardService().copySelection());
            studio.getSceneService().createNewScene("Destination");
            var context = studio.getSceneEditorContext();
            int object = studio.getCanvas().getEditorOps().createGameObject(50, 80);
            studio.getSceneService().saveProjectAndCurrentScene();
            for (Arrival arrival : Arrival.values()) {
                ProjectConfig.getInstance().exportRootPathDir = root.child("output-" + arrival).path();
                var atlas = studio.getCanvas().getAtlasService();
                String tag = context.sceneIdentity();
                long revision = atlas.publicationRevision(tag);
                long before = atlas.currentPackGeneration();
                if (arrival == Arrival.ACTIVE) {
                    assertTrue(canvas.getClipboardService().paste());
                    studio.render(); // Clipboard visuals are published after ECS subscriptions settle.
                } else if (arrival != Arrival.DISABLED) {
                    atlas.requestAsyncPack(tag, AsyncAtlasRepackCoordinator.RepackReason.DROP);
                }
                long generation = atlas.currentPackGeneration();
                boolean disabled = arrival == Arrival.DISABLED;
                assertEquals(disabled ? before : before + 1, generation);
                var coordinator = (AsyncAtlasRepackCoordinator<?>) field(atlas, "repackCoordinator");
                var release = new CountDownLatch(arrival == Arrival.ACTIVE ? 1 : 0);
                var prepared = new CountDownLatch(1);
                var executions = new AtomicInteger();
                if (!disabled) {
                    intercept(coordinator, prepared, release, executions, arrival);
                }
                var position = context.world().getMapper(TransformComponent.class).get(object);
                position.x = 12345 + arrival.ordinal();
                var calls = new ConcurrentLinkedQueue<Runnable>();
                Application app = Gdx.app;
                boolean autoRepack = EditorSettings.get().autoRepackAtlases;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
                try {
                    EditorSettings.get().autoRepackAtlases = !disabled;
                    Gdx.app = (Application) Proxy.newProxyInstance(Application.class.getClassLoader(),
                            new Class<?>[]{Application.class}, (proxy, method, args) -> {
                                if (method.getName().equals("postRunnable")) {
                                    calls.add((Runnable) args[0]);
                                    return null;
                                }
                                return method.invoke(app, args);
                            });
                    if (arrival == Arrival.READY || arrival == Arrival.ACTIVE || arrival == Arrival.PUBLISHED_DURING_SAVE) {
                        do {
                            atlas.updateAsyncPack();
                            studio.getUiStage().act(.016f);
                            assertTrue("Preparation timed out", System.nanoTime() < deadline);
                        } while (prepared.getCount() != 0 || (arrival != Arrival.ACTIVE && atlas.isPackInProgress()));
                    }
                    var success = new AtomicInteger();
                    var failure = new AtomicReference<Throwable>();
                    if (arrival == Arrival.ACTIVE) {
                        var selection = context.selectionService().getValidFirstSelectedEntityId();
                        var cursor = context.historyManager().getCursor();
                        studio.getSceneService().saveProjectAndCurrentScene();
                        assertTrue(atlas.isPackInProgress());
                        assertEquals(generation, atlas.currentPackGeneration());
                        assertEquals(1, release.getCount());
                        assertEquals(1, executions.get());
                        assertEquals(revision, atlas.publicationRevision(tag));
                        assertFalse(context.isDirty());
                        assertEquals(selection, context.selectionService().getValidFirstSelectedEntityId());
                        assertEquals(cursor, context.historyManager().getCursor());
                        assertTrue(file.parent().child("scenes/" + tag + ".json").readString().contains(
                                Integer.toString((int) position.x)));
                    }
                    context.markExplicitSaveRequired();
                    studio.getSceneService().saveAndExportWithProgress(studio.getUiStage(),
                            success::incrementAndGet, error -> assertTrue(failure.compareAndSet(null, error)));
                    if (arrival == Arrival.PUBLISHED_DURING_SAVE) {
                        atlas.applyIfPackReady();
                        assertEquals(revision + 1, atlas.publicationRevision(tag));
                    }
                    do {
                        for (int count = calls.size(); count > 0; count--) {
                            calls.remove().run();
                        }
                        studio.getUiStage().act(.016f);
                        assertTrue("Save timed out at " + arrival, System.nanoTime() < deadline);
                    } while (success.get() == 0 && failure.get() == null);
                    assertNull(failure.get());
                    assertEquals(1, success.get());
                    assertFalse(context.isDirty());
                    assertEquals(generation, atlas.currentPackGeneration());
                    assertTrue(root.child("output-" + arrival + "/pixscape-project/scenes/" + tag + ".json")
                        .readString().contains(Integer.toString((int) position.x)));
                    if (arrival == Arrival.ACTIVE) {
                        assertEquals(1, release.getCount());
                        assertEquals(revision, atlas.publicationRevision(tag));
                        release.countDown();
                    }
                    if (!disabled) {
                        do {
                            atlas.updateAsyncPack();
                            atlas.applyIfPackReady();
                            assertTrue("Timeout " + arrival, System.nanoTime() < deadline);
                        } while (atlas.lastPackCompletion() == null
                            || atlas.lastPackCompletion().generation() != generation);
                        assertEquals(arrival == Arrival.FAILED, atlas.lastPackCompletion().failure() != null);
                        assertEquals(1, executions.get());
                    }
                } finally {
                    release.countDown();
                    EditorSettings.get().autoRepackAtlases = autoRepack;
                    Gdx.app = app;
                }
            }
        });
    }

    @Test
    public void inactiveSavePersistsOnlyTheRequestedSceneAndReopensWithoutAnExportRoot() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("two-scenes"));
            open(studio, file);
            var service = studio.getSceneService();
            var docs = studio.getEditorDocumentManager();
            var a = studio.getSceneEditorContext();
            var keyA = docs.activeKey();
            service.createNewScene("B");
            var documentB = (SceneEditorDocument) docs.activeDocument();
            var b = documentB.context();
            studio.getCanvas().getEditorOps().createGameObject(314, 815);
            b.markExplicitSaveRequired();
            assertTrue(docs.activate(keyA));
            var original = ProjectConfig.ProjectIO.loadProject(file);
            var sceneA = file.parent().child("scenes/" + a.sceneMeta().file);
            var baseline = sceneA.readBytes();
            studio.getCanvas().getEditorOps().createGameObject(721, 816);
            var oldLighting = original.getSceneMeta("Scene").lightingEnabled;
            a.sceneMeta().lightingEnabled = !oldLighting;
            a.markExplicitSaveRequired();
            ProjectConfig.getInstance().exportRootPathDir = null;
            service.saveSceneDocument(documentB);
            assertSame(a, studio.getSceneEditorContext());
            assertEquals(keyA, docs.activeKey());
            assertTrue(a.isDirty());
            assertFalse(b.isDirty());
            assertTrue(a.historyManager().canUndo());
            assertEquals(!oldLighting, a.sceneMeta().lightingEnabled);
            assertArrayEquals(baseline, sceneA.readBytes());
            assertEquals(oldLighting, ProjectConfig.ProjectIO.loadProject(file).getSceneMeta("Scene").lightingEnabled);
            assertTrue(docs.requestClose(documentB.key()));
            service.unloadProjectToEmptyEditor();
            open(studio, file);
            assertEquals("Scene", ProjectConfig.getInstance().getCurrentSceneName());
            service.changeSceneNow("B");
            var world = studio.getSceneEditorContext().world();
            var pose = world.getMapper(TransformComponent.class).get(SceneClipboardGlTest.only(world, TransformComponent.class));
            assertEquals(314, pose.x, 0);
            assertEquals(815, pose.y, 0);
        });
    }

    @Test
    public void exportRefusalKeepsSaveAndWriteErrorKeepsTheDirtyTab() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("failures"));
            open(studio, file);
            var service = studio.getSceneService();
            var doc = (SceneEditorDocument) studio.getEditorDocumentManager().activeDocument();
            studio.getCanvas().getEditorOps().createGameObject(315, 816);
            doc.context().markExplicitSaveRequired();
            ProjectConfig.getInstance().exportRootPathDir = " ";
            var failure = new AtomicReference<Throwable>();
            service.saveAndExportWithProgress(null, () -> fail("No export destination"), failure::set);
            assertFalse(doc.isDirty());
            assertNotNull(failure.get());
            assertTrue(failure.get().getMessage().contains("Documents saved. Export failed"));
            assertNotNull(failure.get().getCause());
            var scene = file.parent().child("scenes/" + doc.context().sceneMeta().file);
            var before = scene.readBytes();
            assertTrue(scene.readString().contains("315"));
            failure.set(null);
            service.saveAndExportWithProgress(null, () -> fail("Stale Preview"), failure::set);
            assertNotNull(failure.get());
            assertArrayEquals(before, scene.readBytes());
            assertFalse(scene.sibling(scene.name() + ".bak").readString().contains("315"));
            file.sibling(".project.json.tmp").child("block").writeString("occupied", false);
            ProjectConfig.getInstance().exportRootPathDir = root.child("never-created").path();
            studio.getCanvas().getEditorOps().createGameObject(416, 716);
            doc.context().markExplicitSaveRequired();
            failure.set(null);
            service.saveAndExportWithProgress(null, () -> fail("Reservation failed"), failure::set);
            assertNotNull(failure.get());
            assertTrue(doc.isDirty());
            assertSame(doc, studio.getEditorDocumentManager().activeDocument());
            assertArrayEquals(before, scene.readBytes());
            assertFalse(root.child("never-created").exists());

            // Acquire the IDs on retry, then stop at the scene write.
            var projectBlock = file.sibling(".project.json.tmp");
            assertTrue(projectBlock.deleteDirectory());
            var sceneBlock = scene.sibling("." + scene.name() + ".tmp");
            sceneBlock.child("block").writeString("occupied", false);
            failure.set(null);
            service.saveAndExportWithProgress(null, () -> fail("Scene write failed"), failure::set);
            assertNotNull(failure.get());
            assertTrue(doc.isDirty());
            assertArrayEquals(before, scene.readBytes());
            assertEquals(doc.context().sceneMeta().nextEntityStableId,
                ProjectConfig.ProjectIO.loadProject(file).getCurrentSceneMeta().nextEntityStableId);
            assertFalse(root.child("never-created").exists());
            assertTrue(sceneBlock.deleteDirectory());

            // The counters are now durable. The next project failure must follow the scene.
            projectBlock.child("block").writeString("occupied", false);
            failure.set(null);
            service.saveAndExportWithProgress(null, () -> fail("Partial write"), failure::set);
            assertTrue(doc.isDirty());
            assertSame(doc, studio.getEditorDocumentManager().activeDocument());
            assertTrue(failure.get().getMessage().contains("Scene file written"));
            assertTrue(scene.readString().contains("416"));
            assertFalse(root.child("never-created").exists());
        });
    }

    // Wrap the actual captured runner in the test only. The worker can pause after its last
    // progress update, before the coordinator makes the artifact available to GL.
    @SuppressWarnings("unchecked")
    static <T extends AutoCloseable> void intercept(AsyncAtlasRepackCoordinator<T> coordinator,
                                                          CountDownLatch prepared, CountDownLatch release,
                                                          AtomicInteger executions, Arrival arrival) throws Exception {
        var runner = (AsyncAtlasRepackCoordinator.PackRunner<T>) field(coordinator, "requestedRunner");
        var slot = coordinator.getClass().getDeclaredField("requestedRunner");
        slot.setAccessible(true);
        slot.set(coordinator, (AsyncAtlasRepackCoordinator.PackRunner<T>) (tag, generation, reason) -> {
            executions.incrementAndGet();
            if (arrival == Arrival.FAILED) {
                throw new IllegalStateException("Controlled packing failure");
            }
            T artifact = runner.pack(tag, generation, reason);
            prepared.countDown();
            if (!release.await(30, TimeUnit.SECONDS)) {
                artifact.close();
                throw new IllegalStateException("Save failed to observe progress");
            }
            return artifact;
        });
    }
}
